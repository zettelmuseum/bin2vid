#include "../app/src/main/cpp/carrier_core.h"
#include "../app/src/main/cpp/packet_codec.h"

#include <array>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <vector>

namespace {
constexpr int kFrames = 24;
uint32_t next_random(uint32_t& s) {
    s ^= s << 13; s ^= s >> 17; s ^= s << 5; return s;
}
void make_reference(std::vector<uint8_t>& reference) {
    uint32_t s = 0x13579bdfu;
    for (int i = 0; i < bin2vid::kWidth * bin2vid::kHeight; ++i) {
        next_random(s);
        reference[i] = static_cast<uint8_t>(112 + ((i % bin2vid::kWidth) / 24) % 40
                + ((i / bin2vid::kWidth) / 18) % 30 + (s % 7));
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
    if (argc != 4 || (std::strcmp(argv[1], "encode") != 0
            && std::strcmp(argv[1], "verify") != 0)) {
        std::fprintf(stderr, "usage: %s encode|verify raw-video original-binary\n", argv[0]);
        return 2;
    }
    const bool encode = std::strcmp(argv[1], "encode") == 0;
    FILE* raw = std::fopen(argv[2], encode ? "wb" : "rb");
    FILE* binary = std::fopen(argv[3], encode ? "wb" : "rb");
    if (!raw || !binary) { std::perror("fopen"); return 2; }

    constexpr int y_size = kWidth * kHeight;
    constexpr int chroma_size = (kWidth / 2) * (kHeight / 2);
    std::vector<uint8_t> reference(y_size), frame(y_size + 2 * chroma_size), decoded_y(y_size);
    make_reference(reference);
    std::vector<uint8_t> source(kPacketPayloadBytes * kFrames);
    uint32_t state = 0x6d2b79f5u;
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
        if (encode) {
            PacketHeader header;
            header.sequence = sequence;
            header.total_frames = kFrames;
            header.original_length = static_cast<int32_t>(source.size());
            header.packed_length = static_cast<int32_t>(source.size());
            header.file_crc = packet_crc32(source.data(), source.size());
            header.visual_seed = 0xA13F07C2u + static_cast<uint32_t>(sequence);
            header.quote = "Jeder Augenblick ist ein Anfang.";
            const size_t offset = static_cast<size_t>(sequence) * kPacketPayloadBytes;
            const auto symbols = encode_packet_frame(header, source,
                    offset, kPacketPayloadBytes);
            std::copy(reference.begin(), reference.end(), frame.begin());
            std::fill(frame.begin() + y_size, frame.end(), 128);
            write_luma(frame.data(), kWidth, 1, reference.data(), symbols.data());
            if (!write_all(raw, frame.data(), frame.size())) return 2;
        } else {
            if (!read_all(raw, decoded_y.data(), decoded_y.size())) {
                std::fprintf(stderr, "decoded video is missing frame %d\n", sequence);
                return 2;
            }
            const auto symbols = sample_luma(decoded_y.data(), kWidth,
                    reference.data(), kWidth, kCells);
            try {
                const auto packet = decode_packet_frame(symbols);
                if (packet.header.sequence != sequence
                        || packet.header.total_frames != kFrames
                        || packet.header.original_length != static_cast<int32_t>(source.size())
                        || packet.header.file_crc != packet_crc32(source.data(), source.size())) {
                    std::fprintf(stderr, "metadata mismatch in frame %d\\n", sequence);
                    return 1;
                }
                recovered.insert(recovered.end(), packet.payload.begin(), packet.payload.end());
            } catch (const std::exception& error) {
                std::fprintf(stderr, "frame %d packet decode failed: %s\\n",
                        sequence, error.what());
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
        const double seconds = static_cast<double>(kFrames) / 24.0;
        std::printf("PASS: native binary-video-binary roundtrip: %zu bytes, %.0f bytes/s, 24/24 frames exact\n",
                recovered.size(), recovered.size() / seconds);
        return 0;
    }
    std::printf("Encoded native packet stream: %zu bytes in %d frames (%.0f bytes/s)\n",
            source.size(), kFrames, source.size() * 24.0 / kFrames);
    return 0;
}
