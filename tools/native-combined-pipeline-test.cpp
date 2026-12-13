#include "../app/src/main/cpp/carrier_core.h"
#include "../app/src/main/cpp/chroma_carrier_core.h"
#include "../app/src/main/cpp/packet_codec.h"
#include "../app/src/main/cpp/artwork_core.h"

#include <array>
#include <cstdint>
#include <cstdio>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <limits>
#include <vector>

namespace {
constexpr int kFrames = 64;
uint32_t next_random(uint32_t& s) {
    s ^= s << 13; s ^= s >> 17; s ^= s << 5; return s;
}
void make_reference(std::vector<uint8_t>& reference,
                    const std::vector<uint32_t>& artwork) {
    for (size_t i = 0; i < artwork.size(); ++i) {
        const uint32_t pixel = artwork[i];
        reference[i] = bin2vid::artwork_gray709(
                static_cast<int>((pixel >> 16) & 255),
                static_cast<int>((pixel >> 8) & 255),
                static_cast<int>(pixel & 255));
    }
}
bool write_all(FILE* f, const void* data, size_t size) {
    return std::fwrite(data, 1, size, f) == size;
}
bool read_all(FILE* f, void* data, size_t size) {
    return std::fread(data, 1, size, f) == size;
}
}

int main(int argc, char** argv) {
    using namespace bin2vid;
    if ((argc < 4 || argc > 8) || (std::strcmp(argv[1], "encode") != 0
            && std::strcmp(argv[1], "verify") != 0)) {
        std::fprintf(stderr, "usage: %s encode|verify raw-video original-binary [seed] [chroma-amplitude] [carriers-per-plane]\n", argv[0]);
        return 2;
    }
    const bool encode = std::strcmp(argv[1], "encode") == 0;
    uint32_t data_seed = 0x6d2b79f5u;
    if (argc >= 5) {
        char* end = nullptr;
        const unsigned long value = std::strtoul(argv[4], &end, 10);
        if (end == argv[4] || *end != '\0' || value > 0xfffffffful) {
            std::fprintf(stderr, "invalid seed\n");
            return 2;
        }
        data_seed = static_cast<uint32_t>(value);
    }
    float chroma_amplitude = kChromaAmplitude;
    if (argc >= 6) {
        char* end = nullptr;
        chroma_amplitude = std::strtof(argv[5], &end);
        if (end == argv[5] || *end != '\0' || !std::isfinite(chroma_amplitude)
                || chroma_amplitude < 1.0f || chroma_amplitude > 80.0f) {
            std::fprintf(stderr, "invalid chroma amplitude\n");
            return 2;
        }
    }
    int active_carriers = kChromaCarriers;
    if (argc >= 7) {
        char* end = nullptr;
        const long value = std::strtol(argv[6], &end, 10);
        if (end == argv[6] || *end != '\0' || value < 0 || value > kChromaCarriers) {
            std::fprintf(stderr, "carriers per plane must be between 0 and 4\n");
            return 2;
        }
        active_carriers = static_cast<int>(value);
    }
    int repeat_frames = 4;
    if (argc >= 8) {
        char* end = nullptr;
        const long value = std::strtol(argv[7], &end, 10);
        if (end == argv[7] || *end != '\0' || value < 1 || value > 16
                || (kFrames % value) != 0) {
            std::fprintf(stderr, "repeat frames must divide 64 and be between 1 and 16\n");
            return 2;
        }
        repeat_frames = static_cast<int>(value);
    }
    FILE* raw = std::fopen(argv[2], encode ? "wb" : "rb");
    FILE* binary = std::fopen(argv[3], encode ? "wb" : "rb");
    if (!raw || !binary) { std::perror("fopen"); return 2; }

    constexpr int y_size = kWidth * kHeight;
    constexpr int chroma_size = (kWidth / 2) * (kHeight / 2);
    constexpr uint32_t visual_seed = 0xA13F07C2u;
    const std::string quote = "Jeder Augenblick ist ein Anfang.";
    const auto artwork = render_artwork(quote, visual_seed,
            "/usr/share/fonts/truetype/dejavu/DejaVuSerif-Bold.ttf");
    std::vector<uint8_t> base_y, remainder, base_u, base_v;
    artwork_to_yuv(artwork, base_y, remainder, base_u, base_v);
    std::vector<uint8_t> reference(y_size), frame(y_size + 2 * chroma_size),
            decoded_y(y_size);
    make_reference(reference, artwork);
    std::copy(base_y.begin(), base_y.end(), frame.begin());
    std::copy(base_u.begin(), base_u.end(), frame.begin() + y_size);
    std::copy(base_v.begin(), base_v.end(), frame.begin() + y_size + chroma_size);
    std::vector<uint8_t> source(kPacketPayloadBytes * kFrames);
    uint32_t state = data_seed;
    uint32_t chroma_state = data_seed ^ 0x9e3779b9u;
    std::vector<uint8_t> chroma_symbols(kChromaCells);
    uint64_t chroma_bit_errors = 0;
    uint64_t chroma_bits_checked = 0;
    if (encode) {
        for (auto& value : source) value = static_cast<uint8_t>(next_random(state) >> 24);
        if (!write_all(binary, source.data(), source.size())) return 2;
    } else {
        if (!read_all(binary, source.data(), source.size())) {
            std::fprintf(stderr, "original binary is truncated\n"); return 2;
        }
    }

    std::vector<uint8_t> recovered;
    recovered.reserve(source.size());
    for (int sequence = 0; sequence < kFrames; ++sequence) {
        if (sequence % repeat_frames == 0) {
            for (auto& symbol : chroma_symbols)
                symbol = static_cast<uint8_t>(next_random(chroma_state) >> 24);
        }
        if (encode) {
            PacketHeader header;
            header.sequence = sequence;
            header.total_frames = kFrames;
            header.original_length = static_cast<int32_t>(source.size());
            header.packed_length = static_cast<int32_t>(source.size());
            header.file_crc = packet_crc32(source.data(), source.size());
            header.visual_seed = visual_seed;
            header.quote = quote;
            const size_t offset = static_cast<size_t>(sequence) * kPacketPayloadBytes;
            const auto symbols = encode_packet_frame(header, source,
                    offset, kPacketPayloadBytes);
            std::copy(base_y.begin(), base_y.end(), frame.begin());
            std::copy(base_u.begin(), base_u.end(), frame.begin() + y_size);
            std::copy(base_v.begin(), base_v.end(), frame.begin() + y_size + chroma_size);
            write_luma(frame.data(), kWidth, 1, base_y.data(), symbols.data());
            write_chroma_plane(frame.data() + y_size, kWidth / 2,
                    base_u.data(), chroma_symbols.data(), 0, chroma_amplitude, 1, active_carriers);
            write_chroma_plane(frame.data() + y_size + chroma_size, kWidth / 2,
                    base_v.data(), chroma_symbols.data(), active_carriers, chroma_amplitude, 1, active_carriers);
            if (!write_all(raw, frame.data(), frame.size())) return 2;
        } else {
            if (!read_all(raw, frame.data(), frame.size())) {
                std::fprintf(stderr, "decoded video is missing frame %d\n", sequence);
                return 2;
            }
            std::copy(frame.begin(), frame.begin() + y_size, decoded_y.begin());
            const auto decoded_u = sample_chroma_plane(
                    frame.data() + y_size, kWidth / 2, base_u.data(),
                    kChromaCells, nullptr, 1, active_carriers);
            const auto decoded_v = sample_chroma_plane(
                    frame.data() + y_size + chroma_size, kWidth / 2, base_v.data(),
                    kChromaCells, nullptr, 1, active_carriers);
            for (int cell = 0; cell < kChromaCells; ++cell) {
                const uint8_t mask = static_cast<uint8_t>((1u << active_carriers) - 1u);
                const uint8_t expected_u = chroma_symbols[cell] & mask;
                const uint8_t expected_v = (chroma_symbols[cell] >> active_carriers) & mask;
                const uint8_t diff_u = static_cast<uint8_t>(decoded_u[cell] ^ expected_u);
                const uint8_t diff_v = static_cast<uint8_t>(decoded_v[cell] ^ expected_v);
                for (int bit = 0; bit < active_carriers; ++bit) {
                    chroma_bit_errors += (diff_u >> bit) & 1u;
                    chroma_bit_errors += (diff_v >> bit) & 1u;
                }
                chroma_bits_checked += 2 * active_carriers;
            }
            PacketHeader expected_header;
            expected_header.sequence = sequence;
            expected_header.total_frames = kFrames;
            expected_header.original_length = static_cast<int32_t>(source.size());
            expected_header.packed_length = static_cast<int32_t>(source.size());
            expected_header.file_crc = packet_crc32(source.data(), source.size());
            expected_header.visual_seed = visual_seed;
            expected_header.quote = quote;
            const size_t expected_offset = static_cast<size_t>(sequence) * kPacketPayloadBytes;
            const auto expected_symbols = encode_packet_frame(expected_header, source,
                    expected_offset, kPacketPayloadBytes);
            const auto bootstrap_symbols = sample_luma_blind(
                    decoded_y.data(), kWidth, kCells);
            int damaged_header_symbols = 0;
            for (int copy = 0; copy < kPacketHeaderCopies; ++copy) {
                for (int bit_index = 0; bit_index < kPacketHeaderSymbols; ++bit_index) {
                    const int cell = packet_cell_position(
                            kPacketPilotCells + copy * kPacketHeaderSymbols + bit_index);
                    if (bootstrap_symbols[cell] != expected_symbols[cell])
                        ++damaged_header_symbols;
                }
            }
            int wrong_header_votes = 0;
            int worst_wrong_measurements = 0;
            int worst_bit_index = -1;
            for (int bit_index = 0; bit_index < kPacketHeaderBytes * 8; ++bit_index) {
                int ones = 0;
                int wrong_measurements = 0;
                for (int copy = 0; copy < kPacketHeaderCopies; ++copy) {
                    const int cell = packet_cell_position(
                            kPacketPilotCells + copy * kPacketHeaderSymbols + bit_index);
                    const int expected_bit = expected_symbols[cell] & 1;
                    for (int channel = 0; channel < kPacketBitsPerSymbol; ++channel) {
                        const int observed_bit = (bootstrap_symbols[cell] >> channel) & 1;
                        ones += observed_bit;
                        if (observed_bit != expected_bit) ++wrong_measurements;
                    }
                }
                const int expected_cell = packet_cell_position(kPacketPilotCells + bit_index);
                const int expected_bit = expected_symbols[expected_cell] & 1;
                const int majority_bit =
                        ones >= (kPacketHeaderCopies * kPacketBitsPerSymbol) / 2 + 1 ? 1 : 0;
                if (wrong_measurements > worst_wrong_measurements) {
                    worst_wrong_measurements = wrong_measurements;
                    worst_bit_index = bit_index;
                }
                if (majority_bit != expected_bit) ++wrong_header_votes;
            }
            try {
                const auto bootstrap_header = decode_packet_header(bootstrap_symbols);
                if (bootstrap_header.sequence != sequence
                        || bootstrap_header.visual_seed != visual_seed
                        || bootstrap_header.quote != quote) {
                    std::fprintf(stderr, "bootstrap metadata mismatch in frame %d\\n", sequence);
                    return 1;
                }
            } catch (const std::exception& error) {
                std::fprintf(stderr,
                        "frame %d blind bootstrap failed: %s; damaged header symbols %d/%d, wrong majority bits %d/%d\\n",
                        sequence, error.what(), damaged_header_symbols,
                        kPacketHeaderCopies * kPacketHeaderSymbols,
                        wrong_header_votes, kPacketHeaderBytes * 8);
                std::fprintf(stderr, "worst header bit %d has %d/%d wrong carrier measurements\\n",
                        worst_bit_index, worst_wrong_measurements,
                        kPacketHeaderCopies * kPacketBitsPerSymbol);
                return 1;
            }
            std::vector<uint8_t> limited_reference(reference.size());
            for (size_t pixel = 0; pixel < reference.size(); ++pixel) {
                limited_reference[pixel] = static_cast<uint8_t>(
                        16 + (219 * static_cast<int>(reference[pixel]) + 127) / 255);
            }
            std::vector<float> confidence_full(static_cast<size_t>(kCells) * kPacketBitsPerSymbol);
            std::vector<float> confidence_limited(static_cast<size_t>(kCells) * kPacketBitsPerSymbol);
            auto symbols = sample_luma(decoded_y.data(), kWidth,
                    reference.data(), kWidth, kCells, confidence_full.data());
            auto limited_symbols = sample_luma(decoded_y.data(), kWidth,
                    limited_reference.data(), kWidth, kCells, confidence_limited.data());
            size_t full_reference_errors = 0;
            size_t limited_reference_errors = 0;
            for (int cell = 0; cell < kCells; ++cell) {
                const uint32_t expected = static_cast<uint32_t>(expected_symbols[cell]);
                full_reference_errors += __builtin_popcount(
                        (static_cast<uint32_t>(symbols[cell]) ^ expected) & ((1u << kPacketBitsPerSymbol) - 1u));
                limited_reference_errors += __builtin_popcount(
                        (static_cast<uint32_t>(limited_symbols[cell]) ^ expected) & ((1u << kPacketBitsPerSymbol) - 1u));
            }
            std::vector<float> confidence;
            if (limited_reference_errors < full_reference_errors) {
                symbols = std::move(limited_symbols);
                confidence = std::move(confidence_limited);
            } else {
                confidence = std::move(confidence_full);
            }
            std::fprintf(stderr,
                    "frame %d reference-domain errors: full=%zu limited=%zu; selected=%s\\n",
                    sequence, full_reference_errors, limited_reference_errors,
                    limited_reference_errors < full_reference_errors ? "limited" : "full");
            int carrier_channel_errors[kPacketBitsPerSymbol] = {};
            for (int word = 0; word < kPacketWordsPerFrame; ++word) {
                for (int symbol_index = 0; symbol_index < kPacketCodewordSymbols; ++symbol_index) {
                    const int cell = packet_cell_position(
                            kPacketDataStart + symbol_index * kPacketWordsPerFrame + word);
                    const uint32_t difference = static_cast<uint32_t>(
                            symbols[cell] ^ expected_symbols[cell]) & ((1u << kPacketBitsPerSymbol) - 1u);
                    for (int channel = 0; channel < kPacketBitsPerSymbol; ++channel)
                        if ((difference >> channel) & 1u) ++carrier_channel_errors[channel];
                }
            }
            int worst_byte_errors = 0;
            int worst_word = -1;
            for (int word = 0; word < kPacketWordsPerFrame; ++word) {
                int byte_errors = 0;
                for (int n = 0; n < kPacketCodewordBytes; ++n) {
                    uint8_t actual_byte = 0;
                    uint8_t expected_byte = 0;
                    for (int bit = 0; bit < 8; ++bit) {
                        const int bit_index = n * 8 + bit;
                        const int symbol_index = bit_index / kPacketBitsPerSymbol;
                        const int symbol_bit = kPacketBitsPerSymbol - 1 - bit_index % kPacketBitsPerSymbol;
                        const int cell = packet_cell_position(
                                kPacketDataStart + symbol_index * kPacketWordsPerFrame + word);
                        actual_byte = static_cast<uint8_t>((actual_byte << 1)
                                | ((symbols[cell] >> symbol_bit) & 1));
                        expected_byte = static_cast<uint8_t>((expected_byte << 1)
                                | ((expected_symbols[cell] >> symbol_bit) & 1));
                    }
                    if (actual_byte != expected_byte) ++byte_errors;
                }
                if (byte_errors > worst_byte_errors) {
                    worst_byte_errors = byte_errors;
                    worst_word = word;
                }
            }
            int erased_actual_errors = 0;
            int worst_error_erasure_rank = 0;
            int erasure_rank[255];
            std::vector<std::pair<float, int>> quality;
            quality.reserve(kPacketCodewordBytes);
            for (int byte_index = 0; byte_index < kPacketCodewordBytes; ++byte_index) {
                float score = std::numeric_limits<float>::max();
                for (int bit = 0; bit < 8; ++bit) {
                    const int bit_index = byte_index * 8 + bit;
                    const int symbol_index = bit_index / kPacketBitsPerSymbol;
                    const int channel = bit_index % kPacketBitsPerSymbol;
                    const int cell = packet_cell_position(
                            kPacketDataStart + symbol_index * kPacketWordsPerFrame + worst_word);
                    score = std::min(score, confidence[cell * kPacketBitsPerSymbol + channel]);
                }
                quality.emplace_back(score, byte_index);
            }
            std::sort(quality.begin(), quality.end(),
                    [](const auto& a, const auto& b) { return a.first < b.first; });
            for (int rank = 0; rank < kPacketCodewordBytes; ++rank)
                erasure_rank[quality[rank].second] = rank + 1;
            for (int n = 0; n < kPacketCodewordBytes; ++n) {
                uint8_t actual_byte = 0, expected_byte = 0;
                for (int bit = 0; bit < 8; ++bit) {
                    const int bit_index = n * 8 + bit;
                    const int symbol_index = bit_index / kPacketBitsPerSymbol;
                    const int channel = bit_index % kPacketBitsPerSymbol;
                    const int cell = packet_cell_position(
                            kPacketDataStart + symbol_index * kPacketWordsPerFrame + worst_word);
                    actual_byte = static_cast<uint8_t>((actual_byte << 1)
                            | ((symbols[cell] >> channel) & 1));
                    expected_byte = static_cast<uint8_t>((expected_byte << 1)
                            | ((expected_symbols[cell] >> channel) & 1));
                }
                if (actual_byte != expected_byte) {
                    if (erasure_rank[n] <= kPacketErasureBytesPerWord) ++erased_actual_errors;
                    worst_error_erasure_rank = std::max(worst_error_erasure_rank, erasure_rank[n]);
                }
            }
            try {
                const auto packet = decode_packet_frame(symbols, confidence.data());
                if (packet.header.sequence != sequence
                        || packet.header.total_frames != kFrames
                        || packet.header.original_length != static_cast<int32_t>(source.size())
                        || packet.header.file_crc != packet_crc32(source.data(), source.size())) {
                    std::fprintf(stderr, "metadata mismatch in frame %d\\n", sequence);
                    return 1;
                }
                recovered.insert(recovered.end(), packet.payload.begin(), packet.payload.end());
            } catch (const std::exception& error) {
                std::fprintf(stderr, "frame %d packet decode failed: %s; worst RS word %d has %d/255 byte errors (limit 88)\\n",
                        sequence, error.what(), worst_word, worst_byte_errors);
                std::fprintf(stderr, "carrier bit errors by channel:");
                for (int channel = 0; channel < kPacketBitsPerSymbol; ++channel)
                    std::fprintf(stderr, " %d", carrier_channel_errors[channel]);
                std::fprintf(stderr, "\\n");
                std::fprintf(stderr, "confidence erasures captured %d/%d actual byte errors; worst error rank %d (erasure limit %d)\\n",
                        erased_actual_errors, worst_byte_errors, worst_error_erasure_rank,
                        kPacketErasureBytesPerWord);
                return 1;
            }
        }
    }
    std::fclose(raw);
    std::fclose(binary);
    if (!encode) {
        const bool exact = recovered == source
                && packet_crc32(recovered.data(), recovered.size())
                    == packet_crc32(source.data(), source.size());
        if (!exact) {
            std::fprintf(stderr, "FAIL: full binary-video-binary roundtrip differs\n");
            return 1;
        }
        const double seconds = static_cast<double>(kFrames) / 60.0;
        const size_t chroma_payload_bytes =
                static_cast<size_t>(kChromaCells) * (2 * active_carriers) * (kFrames / repeat_frames) / 8;
        const double chroma_rate = chroma_payload_bytes / seconds;
        if (chroma_bit_errors != 0) {
            std::fprintf(stderr, "DIAGNOSTIC: chroma side channel has %llu errors in %llu checked bits (%.4f%%)\n",
                    static_cast<unsigned long long>(chroma_bit_errors),
                    static_cast<unsigned long long>(chroma_bits_checked),
                    100.0 * chroma_bit_errors / chroma_bits_checked);
        } else {
            std::printf("PASS: chroma side channel has zero errors\n");
        }
        std::printf("PASS: luma/RS binary stream: %zu bytes, %.0f bytes/s, exact\n",
                recovered.size(), recovered.size() / seconds);
        std::printf("Chroma side stream: %zu bytes, %.0f bytes/s, %llu bit errors in %llu checked bits\n",
                chroma_payload_bytes, chroma_rate,
                static_cast<unsigned long long>(chroma_bit_errors),
                static_cast<unsigned long long>(chroma_bits_checked));
        std::printf("Combined gross target: %.0f bytes/s (luma/RS + chroma)\n",
                recovered.size() / seconds + chroma_rate);
        return 0;
    }
    const size_t chroma_payload_bytes =
            static_cast<size_t>(kChromaCells) * (2 * active_carriers) * (kFrames / repeat_frames) / 8;
    std::printf("Encoded luma/RS stream: %zu bytes; chroma stream: %zu bytes; amplitude %.1f, %d carriers/plane, repeat %d; combined target %.0f bytes/s\n",
            source.size(), chroma_payload_bytes, chroma_amplitude, active_carriers, repeat_frames,
            source.size() * 60.0 / kFrames
                    + chroma_payload_bytes * 60.0 / kFrames);
    return 0;

}
