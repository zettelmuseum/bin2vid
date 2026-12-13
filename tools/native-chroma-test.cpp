#include "../app/src/main/cpp/artwork_core.h"
#include "../app/src/main/cpp/chroma_carrier_core.h"

#include <algorithm>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cmath>
#include <cstring>
#include <vector>

namespace {
constexpr int kFrames = 60;
constexpr size_t kYSize = static_cast<size_t>(bin2vid::kWidth) * bin2vid::kHeight;
constexpr size_t kChromaSize = kYSize / 4;
constexpr size_t kFrameSize = kYSize + 2 * kChromaSize;

uint32_t next_random(uint32_t& state) {
    state ^= state << 13;
    state ^= state >> 17;
    state ^= state << 5;
    return state;
}

bool read_all(FILE* file, void* data, size_t size) {
    return std::fread(data, 1, size, file) == size;
}
bool write_all(FILE* file, const void* data, size_t size) {
    return std::fwrite(data, 1, size, file) == size;
}

void make_reference(std::vector<uint8_t>& y, std::vector<uint8_t>& u,
                    std::vector<uint8_t>& v) {
    const auto artwork = bin2vid::render_artwork(
            "The quiet mind sees a wider world.", 0x6a09e667u,
            "/usr/share/fonts/truetype/dejavu/DejaVuSerif-Bold.ttf");
    std::vector<uint8_t> remainder;
    bin2vid::artwork_to_yuv(artwork, y, remainder, u, v);
}
}

int main(int argc, char** argv) {
    using namespace bin2vid;
    if ((argc < 4 || argc > 8) || (std::strcmp(argv[1], "encode") != 0
            && std::strcmp(argv[1], "verify") != 0)) {
        std::fprintf(stderr,
                "usage: %s encode|verify yuv420-video symbols.bin [amplitude] [carrier-set-0-or-1] [repeat-frames] [data-seed]\n", argv[0]);
        return 2;
    }
    const bool encode = std::strcmp(argv[1], "encode") == 0;
    float amplitude = kChromaAmplitude;
    if (argc >= 5) {
        char* end = nullptr;
        amplitude = std::strtof(argv[4], &end);
        if (end == argv[4] || *end != '\0' || !std::isfinite(amplitude)
                || amplitude < 1.0f || amplitude > 80.0f) {
            std::fprintf(stderr, "invalid amplitude\n");
            return 2;
        }
    }
    int carrier_set = 0;
    if (argc >= 6) {
        char* end = nullptr;
        const long value = std::strtol(argv[5], &end, 10);
        if (end == argv[5] || *end != '\0' || value < 0 || value > 2) {
            std::fprintf(stderr, "carrier set must be 0, 1 or 2\n");
            return 2;
        }
        carrier_set = static_cast<int>(value);
    }
    int repeat_frames = 1;
    if (argc >= 7) {
        char* end = nullptr;
        const long value = std::strtol(argv[6], &end, 10);
        if (end == argv[6] || *end != '\0' || value < 1 || value > 8) {
            std::fprintf(stderr, "repeat-frames must be between 1 and 8\n");
            return 2;
        }
        repeat_frames = static_cast<int>(value);
    }
    uint32_t data_seed = 0x91e10da5u;
    if (argc >= 8) {
        char* end = nullptr;
        const unsigned long value = std::strtoul(argv[7], &end, 10);
        if (end == argv[7] || *end != '\0' || value > 0xfffffffful) {
            std::fprintf(stderr, "invalid data seed\n");
            return 2;
        }
        data_seed = static_cast<uint32_t>(value);
    }
    FILE* video = std::fopen(argv[2], encode ? "wb" : "rb");
    FILE* symbol_file = std::fopen(argv[3], encode ? "wb" : "rb");
    if (video == nullptr || symbol_file == nullptr) {
        std::perror("fopen");
        return 2;
    }

    std::vector<uint8_t> base_y, base_u, base_v;
    make_reference(base_y, base_u, base_v);
    std::vector<uint8_t> frame(kFrameSize);
    std::vector<uint8_t> symbols(kChromaCells);
    uint32_t random_state = data_seed;
    uint64_t bit_errors[kChromaCarriers * 2] = {};
    uint64_t bit_total = 0;
    uint64_t symbol_errors = 0;
    uint64_t luma_abs_delta = 0;
    uint64_t chroma_abs_delta = 0;
    uint64_t chroma_delta_squared = 0;
    uint64_t chroma_max_abs_delta = 0;
    uint64_t chroma_boundary_samples = 0;

    for (int frame_index = 0; frame_index < kFrames; ++frame_index) {
        if (encode) {
            if (frame_index % repeat_frames == 0) {
                for (uint8_t& symbol : symbols)
                    symbol = static_cast<uint8_t>(next_random(random_state) >> 24);
            }
            std::copy(base_y.begin(), base_y.end(), frame.begin());
            std::copy(base_u.begin(), base_u.end(),
                    frame.begin() + static_cast<long>(kYSize));
            std::copy(base_v.begin(), base_v.end(),
                    frame.begin() + static_cast<long>(kYSize + kChromaSize));
            write_chroma_plane(frame.data() + kYSize, kChromaWidth,
                    base_u.data(), symbols.data(), 0, amplitude, carrier_set);
            write_chroma_plane(frame.data() + kYSize + kChromaSize,
                    kChromaWidth, base_v.data(), symbols.data(), 4, amplitude, carrier_set);
            for (size_t i = 0; i < kYSize; ++i)
                luma_abs_delta += static_cast<uint64_t>(
                        std::abs(static_cast<int>(frame[i]) - base_y[i]));
            for (size_t i = 0; i < kChromaSize; ++i) {
                const uint8_t out_u = frame[kYSize + i];
                const uint8_t out_v = frame[kYSize + kChromaSize + i];
                const int du = static_cast<int>(out_u) - base_u[i];
                const int dv = static_cast<int>(out_v) - base_v[i];
                for (int delta : {du, dv}) {
                    const uint64_t magnitude = static_cast<uint64_t>(std::abs(delta));
                    chroma_abs_delta += magnitude;
                    chroma_delta_squared += magnitude * magnitude;
                    chroma_max_abs_delta = std::max(chroma_max_abs_delta, magnitude);
                }
                if ((out_u == 16 || out_u == 240) && out_u != base_u[i])
                    ++chroma_boundary_samples;
                if ((out_v == 16 || out_v == 240) && out_v != base_v[i])
                    ++chroma_boundary_samples;
            }
            if (!write_all(video, frame.data(), frame.size())
                    || !write_all(symbol_file, symbols.data(), symbols.size())) {
                std::fprintf(stderr, "failed to write frame %d\n", frame_index);
                return 2;
            }
        } else {
            if (!read_all(video, frame.data(), frame.size())
                    || !read_all(symbol_file, symbols.data(), symbols.size())) {
                std::fprintf(stderr, "missing frame %d\n", frame_index);
                return 2;
            }
            const auto decoded_u = sample_chroma_plane(frame.data() + kYSize,
                    kChromaWidth, base_u.data(), kChromaCells, nullptr, carrier_set);
            const auto decoded_v = sample_chroma_plane(
                    frame.data() + kYSize + kChromaSize, kChromaWidth,
                    base_v.data(), kChromaCells, nullptr, carrier_set);
            for (int cell = 0; cell < kChromaCells; ++cell) {
                const uint8_t expected_u = symbols[cell] & 0x0f;
                const uint8_t expected_v = (symbols[cell] >> 4) & 0x0f;
                const uint8_t diff_u = static_cast<uint8_t>(decoded_u[cell] ^ expected_u);
                const uint8_t diff_v = static_cast<uint8_t>(decoded_v[cell] ^ expected_v);
                if (diff_u != 0 || diff_v != 0) ++symbol_errors;
                for (int bit = 0; bit < kChromaCarriers; ++bit) {
                    bit_errors[bit] += (diff_u >> bit) & 1u;
                    bit_errors[kChromaCarriers + bit] += (diff_v >> bit) & 1u;
                }
                bit_total += kChromaCarriers * 2;
            }
        }
    }
    std::fclose(video);
    std::fclose(symbol_file);

    if (encode) {
        const double chroma_samples = static_cast<double>(kFrames)
                * 2.0 * kChromaSize;
        std::printf("Encoded synthetic chroma channel: set=%d amplitude=%.1f repeat=%d seed=%u; %d bits/cell, %d cells/frame, "
                "%d fps; gross capacity %.0f bit/s (%.0f byte/s).\n",
                carrier_set, amplitude, repeat_frames, data_seed, kChromaCarriers * 2, kChromaCells,
                kFrames, static_cast<double>(kChromaCells)
                        * kChromaCarriers * 2 * kFrames,
                static_cast<double>(kChromaCells)
                        * kChromaCarriers * 2 * kFrames / (8.0 * repeat_frames));
        std::printf("Average source-plane change: luma %.4f, combined chroma MAE %.4f, "
                "RMS %.4f, max %llu levels; boundary samples %llu / %.0f.\\n",
                static_cast<double>(luma_abs_delta) / (kFrames * kYSize),
                static_cast<double>(chroma_abs_delta) / chroma_samples,
                std::sqrt(static_cast<double>(chroma_delta_squared) / chroma_samples),
                static_cast<unsigned long long>(chroma_max_abs_delta),
                static_cast<unsigned long long>(chroma_boundary_samples),
                chroma_samples);
        return 0;
    }

    std::printf("Chroma raw BER (set=%d amplitude=%.1f): %llu / %llu bits (%.4f%%); cells with any error: "
            "%llu / %llu.\n",
            carrier_set, amplitude, static_cast<unsigned long long>([&] {
                uint64_t total = 0;
                for (uint64_t value : bit_errors) total += value;
                return total;
            }()),
            static_cast<unsigned long long>(bit_total),
            bit_total == 0 ? 0.0 : 100.0 * [&] {
                uint64_t total = 0;
                for (uint64_t value : bit_errors) total += value;
                return total;
            }() / bit_total,
            static_cast<unsigned long long>(symbol_errors),
            static_cast<unsigned long long>(static_cast<uint64_t>(kFrames)
                    * kChromaCells));
    std::printf("Per-carrier bit errors U0..U3,V0..V3:");
    for (uint64_t value : bit_errors)
        std::printf(" %llu", static_cast<unsigned long long>(value));
    std::printf("\n");
    // This first experiment reports raw channel quality; packet FEC will only
    // be designed after the measured per-carrier errors are known.
    return 0;
}
