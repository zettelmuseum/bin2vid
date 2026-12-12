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
}

int main(int argc, char** argv) {
    using namespace bin2vid;
    if (argc != 4 || (std::strcmp(argv[1], "encode") != 0
            && std::strcmp(argv[1], "verify") != 0)) {
        std::fprintf(stderr, "usage: %s encode|verify raw-video symbols\n", argv[0]);
        return 2;
    }
    const bool encode = std::strcmp(argv[1], "encode") == 0;
    FILE* raw = std::fopen(argv[2], encode ? "wb" : "rb");
    FILE* symbol_file = std::fopen(argv[3], encode ? "wb" : "rb");
    if (!raw || !symbol_file) { std::perror("fopen"); return 2; }

    std::vector<uint8_t> reference(kWidth * kHeight), frame(kWidth * kHeight);
    make_reference(reference);
    uint32_t state = 0x6d2b79f5u;
    int errors = 0;
    for (int f = 0; f < kFrames; ++f) {
        std::array<int32_t, kCells> symbols{};
        if (encode) {
            for (int i = 0; i < kCells; ++i)
                symbols[i] = static_cast<int32_t>((next_random(state) >> 8) & 15u);
            frame = reference;
            write_luma(frame.data(), kWidth, 1, reference.data(), symbols.data());
            if (std::fwrite(frame.data(), 1, frame.size(), raw) != frame.size()
                    || std::fwrite(symbols.data(), sizeof(int32_t), symbols.size(),
                            symbol_file) != symbols.size()) {
                std::fprintf(stderr, "failed to write frame %d\n", f); return 2;
            }
        } else {
            if (std::fread(frame.data(), 1, frame.size(), raw) != frame.size()
                    || std::fread(symbols.data(), sizeof(int32_t), symbols.size(),
                            symbol_file) != symbols.size()) {
                std::fprintf(stderr, "missing frame %d\n", f); return 2;
            }
            const auto decoded = sample_luma(frame.data(), kWidth,
                    reference.data(), kWidth, kCells);
            for (int i = 0; i < kCells; ++i)
                if (decoded[i] != symbols[i]) ++errors;
        }
    }
    std::fclose(raw);
    std::fclose(symbol_file);
    if (!encode) {
        const long long total = static_cast<long long>(kFrames) * kCells;
        std::printf("720p H.264 carrier errors: %d / %lld symbols (%.3f%%)\n",
                errors, total, 100.0 * errors / total);
        return errors == 0 ? 0 : 1;
    }
    std::printf("Generated %d frames; format payload rate: %d bytes/s at 24 fps.\n",
            kFrames, kPacketPayloadBytes * 24);
    return 0;
}
