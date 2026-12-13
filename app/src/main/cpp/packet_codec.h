#pragma once
#include "reed_solomon.h"
#include <algorithm>
#include <array>
#include <cstdint>
#include <cstring>
#include <limits>
#include <stdexcept>
#include <string>
#include <vector>

namespace bin2vid {
constexpr int kPacketCells = 160 * 90;
constexpr int kPacketHeaderBytes = 113;
constexpr int kPacketBitsPerSymbol = 6;
constexpr int kPacketHeaderSymbols = kPacketHeaderBytes * 8;
constexpr int kPacketHeaderCopies = 3;
constexpr int kPacketPilotCells = 64;
constexpr int kPacketDataStart = kPacketPilotCells + kPacketHeaderSymbols * kPacketHeaderCopies;
constexpr int kPacketDataBytesPerWord = 79;
constexpr int kPacketParityBytes = 176;
constexpr int kPacketCodewordBytes = 255;
constexpr int kPacketWordsPerFrame = 34;
constexpr int kPacketErasureBytesPerWord = 61;
constexpr int kPacketCodewordSymbols = kPacketCodewordBytes * 8 / kPacketBitsPerSymbol;
constexpr int kPacketPayloadBytes = kPacketDataBytesPerWord * kPacketWordsPerFrame;
constexpr int kPacketMaxQuoteBytes = 72;
static_assert(kPacketDataStart + kPacketWordsPerFrame * kPacketCodewordSymbols <= kPacketCells,
              "packet layout exceeds carrier grid");

struct PacketHeader {
    int32_t sequence = 0, total_frames = 0, original_length = 0, packed_length = 0;
    bool compressed = false;
    uint32_t file_crc = 0, chunk_crc = 0;
    uint16_t payload_length = 0;
    uint32_t visual_seed = 0;
    std::string quote;
};

struct DecodedPacket {
    PacketHeader header;
    std::vector<uint8_t> payload;
};

inline uint32_t packet_crc32(const uint8_t* data, size_t size, uint32_t crc = 0) {
    crc = ~crc;
    for (size_t i = 0; i < size; ++i) {
        crc ^= data[i];
        for (int bit = 0; bit < 8; ++bit)
            crc = (crc >> 1) ^ (0xEDB88320u & (0u - (crc & 1u)));
    }
    return ~crc;
}
inline uint32_t packet_header_crc(const std::array<uint8_t, kPacketHeaderBytes>& h) {
    uint32_t crc = packet_crc32(h.data(), 30);
    return packet_crc32(h.data() + 34, h.size() - 34, crc);
}
inline void packet_put_u32(uint8_t* p, uint32_t v) {
    p[0] = static_cast<uint8_t>(v >> 24); p[1] = static_cast<uint8_t>(v >> 16);
    p[2] = static_cast<uint8_t>(v >> 8); p[3] = static_cast<uint8_t>(v);
}
inline uint32_t packet_get_u32(const uint8_t* p) {
    return (uint32_t(p[0]) << 24) | (uint32_t(p[1]) << 16) | (uint32_t(p[2]) << 8) | p[3];
}
inline uint32_t packet_pilot_symbol(uint32_t index) {
    return ((index * 1103515245u + 12345u) >> 26) & 63u;
}

// One fixed, cross-language Fisher-Yates permutation spreads header and
// codeword cells uniformly over the complete artwork.  The decoder can
// rebuild it without knowing the frame sequence or visual seed.
inline const std::array<int, kPacketCells>& packet_cell_order() {
    static const auto order = [] {
        std::array<int, kPacketCells> result{};
        for (int i = 0; i < kPacketCells; ++i) result[i] = i;
        uint32_t state = 0x7F4A7C15u;
        for (int i = kPacketCells - 1; i > 0; --i) {
            state ^= state << 13;
            state ^= state >> 17;
            state ^= state << 5;
            const int j = static_cast<int>(state % static_cast<uint32_t>(i + 1));
            std::swap(result[i], result[j]);
        }
        return result;
    }();
    return order;
}
inline int packet_cell_position(int logical_index) {
    if (logical_index < 0 || logical_index >= kPacketCells)
        throw std::out_of_range("packet logical cell index out of range");
    return packet_cell_order()[static_cast<size_t>(logical_index)];
}
inline std::array<uint8_t, kPacketHeaderBytes> packet_make_header(
        const PacketHeader& m, const uint8_t* payload, size_t length) {
    if (m.sequence < 0 || m.total_frames < 1 || m.sequence >= m.total_frames
            || m.original_length < 0 || m.packed_length < 0
            || length > kPacketPayloadBytes || length > 65535)
        throw std::invalid_argument("invalid packet metadata");
    if (m.quote.size() > kPacketMaxQuoteBytes)
        throw std::invalid_argument("quote exceeds 72 UTF-8 bytes");
    std::array<uint8_t, kPacketHeaderBytes> h{};
    h[0]='B'; h[1]='2'; h[2]='V'; h[3]='2'; h[4]=10; h[5]=m.compressed ? 1 : 0;
    packet_put_u32(h.data()+6, static_cast<uint32_t>(m.sequence));
    packet_put_u32(h.data()+10, static_cast<uint32_t>(m.total_frames));
    packet_put_u32(h.data()+14, static_cast<uint32_t>(m.original_length));
    packet_put_u32(h.data()+18, static_cast<uint32_t>(m.packed_length));
    packet_put_u32(h.data()+22, m.file_crc);
    packet_put_u32(h.data()+26, packet_crc32(payload, length));
    h[34]=static_cast<uint8_t>(length >> 8); h[35]=static_cast<uint8_t>(length);
    packet_put_u32(h.data()+36, m.visual_seed);
    h[40]=static_cast<uint8_t>(m.quote.size());
    std::copy(m.quote.begin(), m.quote.end(), h.begin()+41);
    packet_put_u32(h.data()+30, packet_header_crc(h));
    return h;
}
inline std::array<int32_t, kPacketCells> encode_packet_frame(
        const PacketHeader& metadata, const std::vector<uint8_t>& packed,
        size_t payload_offset, size_t payload_length) {
    if (payload_offset > packed.size() || payload_length > packed.size()-payload_offset
            || payload_length > kPacketPayloadBytes)
        throw std::invalid_argument("payload range outside packed data");
    const uint8_t* chunk = packed.data()+payload_offset;
    const auto header = packet_make_header(metadata, chunk, payload_length);
    std::array<int32_t, kPacketCells> symbols{};
    for (int i=0;i<kPacketCells;++i)
        symbols[i]=static_cast<int32_t>(packet_pilot_symbol(
                static_cast<uint32_t>(i) + static_cast<uint32_t>(metadata.sequence)*17u));
    for (int copy=0;copy<kPacketHeaderCopies;++copy) {
        for (int bit_index=0;bit_index<kPacketHeaderSymbols;++bit_index) {
            const int bit = (header[bit_index / 8] >> (7 - bit_index % 8)) & 1;
            symbols[packet_cell_position(kPacketPilotCells
                    + copy * kPacketHeaderSymbols + bit_index)] = bit
                    ? ((1u << kPacketBitsPerSymbol) - 1u) : 0;
        }
    }
    for (int word=0;word<kPacketWordsPerFrame;++word) {
        std::vector<uint8_t> data(kPacketDataBytesPerWord,0);
        const size_t start=static_cast<size_t>(word)*kPacketDataBytesPerWord;
        for (size_t i=0;i<data.size() && start+i<payload_length;++i)
            data[i]=chunk[start+i];
        const auto code=ReedSolomon256::encode(data,kPacketParityBytes);
        for (int symbol = 0; symbol < kPacketCodewordSymbols; ++symbol)
            symbols[packet_cell_position(
                    kPacketDataStart + symbol * kPacketWordsPerFrame + word)] = 0;
        for (int bit_index = 0; bit_index < kPacketCodewordBytes * 8; ++bit_index) {
            const int symbol = bit_index % kPacketCodewordSymbols;
            const int channel = bit_index / kPacketCodewordSymbols;
            const int cell = packet_cell_position(
                    kPacketDataStart + symbol * kPacketWordsPerFrame + word);
            if ((code[bit_index / 8] >> (7 - bit_index % 8)) & 1)
                symbols[cell] |= 1 << (kPacketBitsPerSymbol - 1 - channel);
        }
    }
    return symbols;
}
inline PacketHeader decode_packet_header(const std::array<int32_t,kPacketCells>& symbols) {
    std::array<uint8_t,kPacketHeaderBytes> h{};
    for (int bit_index=0;bit_index<kPacketHeaderBytes*8;++bit_index) {
        int ones = 0;
        for (int copy=0;copy<kPacketHeaderCopies;++copy) {
            const uint32_t value = static_cast<uint32_t>(symbols[packet_cell_position(
                    kPacketPilotCells + copy * kPacketHeaderSymbols + bit_index)]);
            for (int channel=0;channel<kPacketBitsPerSymbol;++channel)
                ones += (value >> channel) & 1u;
        }
        if (ones >= (kPacketHeaderCopies * kPacketBitsPerSymbol) / 2 + 1)
            h[bit_index / 8] |= static_cast<uint8_t>(1u << (7 - bit_index % 8));
    }
    if (h[0]!='B'||h[1]!='2'||h[2]!='V'||h[3]!='2'||h[4]!=10)
        throw std::runtime_error("unsupported packet header");
    const uint32_t stored=packet_get_u32(h.data()+30);
    if (stored!=packet_header_crc(h)) throw std::runtime_error("packet header CRC mismatch");
    const uint32_t seq=packet_get_u32(h.data()+6), total=packet_get_u32(h.data()+10);
    const uint32_t original=packet_get_u32(h.data()+14), packed=packet_get_u32(h.data()+18);
    const uint16_t length=static_cast<uint16_t>((uint16_t(h[34])<<8)|h[35]);
    const uint8_t quote_length=h[40];
    if (seq>INT32_MAX||total==0||total>INT32_MAX||seq>=total||original>INT32_MAX
            ||packed>INT32_MAX||length>kPacketPayloadBytes||quote_length>kPacketMaxQuoteBytes)
        throw std::runtime_error("invalid packet header metadata");
    PacketHeader m;
    m.sequence=static_cast<int32_t>(seq); m.total_frames=static_cast<int32_t>(total);
    m.original_length=static_cast<int32_t>(original); m.packed_length=static_cast<int32_t>(packed);
    m.compressed=(h[5]&1)!=0; m.file_crc=packet_get_u32(h.data()+22);
    m.chunk_crc=packet_get_u32(h.data()+26); m.payload_length=length;
    m.visual_seed=packet_get_u32(h.data()+36);
    m.quote.assign(reinterpret_cast<const char*>(h.data()+41),quote_length);
    return m;
}
inline DecodedPacket decode_packet_frame(const std::array<int32_t,kPacketCells>& symbols,
                                         const float* confidence = nullptr) {
    DecodedPacket result;
    result.header=decode_packet_header(symbols);
    std::array<std::vector<uint8_t>, kPacketWordsPerFrame> received_words;
    for (int word=0; word<kPacketWordsPerFrame; ++word) {
        auto& code=received_words[static_cast<size_t>(word)];
        code.assign(kPacketCodewordBytes,0);
        for (int symbol=0; symbol<kPacketCodewordSymbols; ++symbol) {
            const uint16_t value=static_cast<uint16_t>(symbols[packet_cell_position(
                    kPacketDataStart+symbol*kPacketWordsPerFrame+word)])
                    & ((1u<<kPacketBitsPerSymbol)-1u);
            for (int channel=0; channel<kPacketBitsPerSymbol; ++channel) {
                const int bit_index=channel*kPacketCodewordSymbols+symbol;
                if (bit_index<kPacketCodewordBytes*8) {
                    const uint8_t bit=static_cast<uint8_t>(
                            (value>>(kPacketBitsPerSymbol-1-channel))&1u);
                    code[bit_index/8] |= static_cast<uint8_t>(bit<<(7-bit_index%8));
                }
            }
        }
    }

    std::array<float,kPacketBitsPerSymbol> confidence_scale{};
    if (confidence!=nullptr) {
        for (int channel=0; channel<kPacketBitsPerSymbol; ++channel) {
            std::vector<float> values;
            values.reserve(static_cast<size_t>(kPacketWordsPerFrame)*
                    kPacketCodewordSymbols);
            for (int word=0; word<kPacketWordsPerFrame; ++word) {
                for (int symbol=0; symbol<kPacketCodewordSymbols; ++symbol) {
                    const int cell=packet_cell_position(kPacketDataStart+
                            symbol*kPacketWordsPerFrame+word);
                    values.push_back(confidence[cell*kPacketBitsPerSymbol+channel]);
                }
            }
            auto middle=values.begin()+values.size()/2;
            std::nth_element(values.begin(),middle,values.end());
            confidence_scale[static_cast<size_t>(channel)]=
                    std::max(*middle,1.0e-6f);
        }
    }

    auto decode_gmd_word = [&](int word) {
        const auto& received=received_words[static_cast<size_t>(word)];
        std::vector<std::pair<float,int>> quality;
        quality.reserve(kPacketCodewordBytes);
        for (int byte=0; byte<kPacketCodewordBytes; ++byte) {
            float score=std::numeric_limits<float>::max();
            for (int bit=0; bit<8; ++bit) {
                const int bit_index=byte*8+bit;
                const int symbol_index=bit_index%kPacketCodewordSymbols;
                const int channel=kPacketBitsPerSymbol-1-
                        bit_index/kPacketCodewordSymbols;
                const int cell=packet_cell_position(kPacketDataStart+
                        symbol_index*kPacketWordsPerFrame+word);
                score=std::min(score,confidence[cell*kPacketBitsPerSymbol+channel]/confidence_scale[static_cast<size_t>(channel)]);
            }
            quality.emplace_back(score,byte);
        }
        std::sort(quality.begin(),quality.end(),
                [](const auto& a,const auto& b){return a.first<b.first;});
        std::vector<float> byte_quality(kPacketCodewordBytes);
        for (const auto& item:quality) byte_quality[item.second]=item.first;
        std::vector<uint8_t> best;
        double best_cost=std::numeric_limits<double>::infinity();
        for (int count=0; count<=kPacketParityBytes; ++count) {
            std::vector<uint8_t> candidate=received;
            try {
                if (count==0) ReedSolomon256::decode(candidate,kPacketParityBytes);
                else {
                    std::vector<int> erasures;
                    erasures.reserve(static_cast<size_t>(count));
                    for (int i=0;i<count;++i) erasures.push_back(quality[i].second);
                    ReedSolomon256::decode_with_erasures(
                            candidate,kPacketParityBytes,erasures);
                }
            } catch (const std::exception&) { continue; }
            double cost=0.0;
            for (int i=0;i<kPacketCodewordBytes;++i)
                if (candidate[i]!=received[i]) cost+=byte_quality[i];
            if (cost<best_cost) {best_cost=cost;best.swap(candidate);}
        }
        if (best.empty()) throw std::runtime_error("Reed-Solomon GMD decode failed");
        return best;
    };
    auto assemble_payload = [&](const std::array<std::vector<uint8_t>,
            kPacketWordsPerFrame>& words) {
        std::vector<uint8_t> full(kPacketPayloadBytes,0);
        for (int word=0; word<kPacketWordsPerFrame; ++word) {
            const auto& code=words[static_cast<size_t>(word)];
            std::copy_n(code.begin(),kPacketDataBytesPerWord,
                    full.begin()+word*kPacketDataBytesPerWord);
        }
        std::vector<uint8_t> payload(full.begin(),
                full.begin()+result.header.payload_length);
        if (packet_crc32(payload.data(),payload.size())!=result.header.chunk_crc)
            throw std::runtime_error("packet payload CRC mismatch");
        return payload;
    };

    auto hard_words=received_words;
    std::vector<int> failed_words;
    for (int word=0; word<kPacketWordsPerFrame; ++word) {
        try {
            ReedSolomon256::decode(hard_words[static_cast<size_t>(word)],
                    kPacketParityBytes);
        } catch (const std::exception&) {
            failed_words.push_back(word);
        }
    }
    try {
        result.payload=assemble_payload(hard_words);
    } catch (const std::exception&) {
        if (confidence==nullptr) throw;
        auto soft_words=hard_words;
        try {
            if (failed_words.empty()) {
                for (int word=0; word<kPacketWordsPerFrame; ++word)
                    soft_words[static_cast<size_t>(word)]=decode_gmd_word(word);
            } else {
                for (int word:failed_words)
                    soft_words[static_cast<size_t>(word)]=decode_gmd_word(word);
            }
            result.payload=assemble_payload(soft_words);
        } catch (const std::exception&) {
            if (!failed_words.empty()) {
                for (int word=0; word<kPacketWordsPerFrame; ++word)
                    soft_words[static_cast<size_t>(word)]=decode_gmd_word(word);
                result.payload=assemble_payload(soft_words);
            } else {
                throw;
            }
        }
    }
    return result;
}
} // namespace bin2vid
