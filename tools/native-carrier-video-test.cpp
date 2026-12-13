#include "../app/src/main/cpp/artwork_core.h"
#include "../app/src/main/cpp/carrier_core.h"
#include "../app/src/main/cpp/packet_codec.h"

#include <array>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

namespace {
constexpr int kFrames = 60;
uint32_t next_random(uint32_t& s) {
    s ^= s << 13; s ^= s >> 17; s ^= s << 5; return s;
}
void make_artwork(std::vector<uint8_t>& reference,
                  std::vector<uint8_t>& y, std::vector<uint8_t>& u,
                  std::vector<uint8_t>& v) {
    const auto pixels = bin2vid::render_artwork(
            "The quiet mind sees a wider world.", 0x6a09e667u,
            "/usr/share/fonts/truetype/dejavu/DejaVuSerif-Bold.ttf");
    std::vector<uint8_t> remainder;
    bin2vid::artwork_to_yuv(pixels, y, remainder, u, v);
    reference.resize(pixels.size());
    for (size_t i = 0; i < pixels.size(); ++i) {
        const uint32_t p = pixels[i];
        reference[i] = bin2vid::artwork_gray709(
                static_cast<int>((p >> 16) & 255),
                static_cast<int>((p >> 8) & 255),
                static_cast<int>(p & 255));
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

    std::vector<uint8_t> reference, base_y, base_u, base_v;
    make_artwork(reference, base_y, base_u, base_v);
    const size_t y_size = static_cast<size_t>(kWidth) * kHeight;
    const size_t chroma_size = y_size / 4;
    // Encoding consumes YUV420; decoding receives only one grayscale luma plane.
    std::vector<uint8_t> frame(encode ? y_size + 2 * chroma_size : y_size);
    uint32_t state = 0x6d2b79f5u;
    int errors = 0;
    long long channel_errors[kBitsPerCell] = {};
    for (int f = 0; f < kFrames; ++f) {
        std::array<int32_t, kCells> symbols{};
        if (encode) {
            for (int i = 0; i < kCells; ++i)
                symbols[i] = static_cast<int32_t>((next_random(state) >> 8) & ((1u << kBitsPerCell) - 1u));
            std::copy(base_y.begin(), base_y.end(), frame.begin());
            std::copy(base_u.begin(), base_u.end(), frame.begin() + static_cast<long>(y_size));
            std::copy(base_v.begin(), base_v.end(),
                    frame.begin() + static_cast<long>(y_size + chroma_size));
            write_luma(frame.data(), kWidth, 1, base_y.data(), symbols.data());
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
            for (int i = 0; i < kCells; ++i) {
                const uint32_t difference = static_cast<uint32_t>(decoded[i] ^ symbols[i]);
                if (difference != 0) ++errors;
                for (int channel = 0; channel < kBitsPerCell; ++channel) {
                    if ((difference >> channel) & 1u) ++channel_errors[channel];
                }
            }
        }
    }
    std::fclose(raw);
    std::fclose(symbol_file);
    if (!encode) {
        const long long total = static_cast<long long>(kFrames) * kCells;
        std::printf("Native direct-720p H.264 carrier errors: %d / %lld cells (%.3f%%)\n",
                errors, total, 100.0 * errors / total);
        std::printf("Per-channel bit errors:");
        for (int channel = 0; channel < kBitsPerCell; ++channel)
            std::printf(" %lld", channel_errors[channel]);
        std::printf("\n");
        // Never report this H.264 carrier probe as successful if a carrier is
        // effectively erased by compression.  A 2% per-channel ceiling leaves
        // room for RS correction while catching a collapsed basis mode early.
        constexpr double kMaxCarrierBitErrorRate = 0.02;
        bool carrier_ok = true;
        for (int channel = 0; channel < kBitsPerCell; ++channel) {
            const double rate = static_cast<double>(channel_errors[channel]) / total;
            if (rate > kMaxCarrierBitErrorRate) carrier_ok = false;
        }
        if (!carrier_ok) {
            std::fprintf(stderr,
                    "FAIL: at least one carrier channel exceeds the %.1f%% H.264 bit-error ceiling.\\n",
                    100.0 * kMaxCarrierBitErrorRate);
            return 1;
        }
        // Passing this probe is only a per-channel transport gate; the exact
        // binary -> video -> binary packet roundtrip remains the final test.
        return 0;
    }
    std::printf("Generated %d native 720p YUV420 frames; payload rate %d bytes/s at 60 fps.\n",
            kFrames, kPacketPayloadBytes * 60);
    return 0;
}
