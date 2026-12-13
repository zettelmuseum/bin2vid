#include "../app/src/main/cpp/artwork_core.h"
#include "../app/src/main/cpp/chroma_large_carrier_core.h"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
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
    if (argc < 4 || argc > 7 || (std::strcmp(argv[1], "encode") != 0
            && std::strcmp(argv[1], "verify") != 0)) {
        std::fprintf(stderr,
                "usage: %s encode|verify video.yuv symbols.bin [amplitude] [repeat] [seed]\n",
                argv[0]);
        return 2;
    }
    const bool encode = std::strcmp(argv[1], "encode") == 0;
    float amplitude = kLargeChromaAmplitude;
    if (argc >= 5) {
        char* end = nullptr;
        amplitude = std::strtof(argv[4], &end);
        if (end == argv[4] || *end != '\\0' || !std::isfinite(amplitude)
                || amplitude < 1.0f || amplitude > 80.0f) {
            std::fprintf(stderr, "invalid amplitude\\n");
            return 2;
        }
    }
    int repeat_frames = 1;
    if (argc >= 6) {
        char* end = nullptr;
        const long value = std::strtol(argv[5], &end, 10);
        if (end == argv[5] || *end != '\\0' || value < 1 || value > 8) {
            std::fprintf(stderr, "repeat must be between 1 and 8\\n");
            return 2;
        }
        repeat_frames = static_cast<int>(value);
    }
    uint32_t data_seed = 0x91e10da5u;
    if (argc >= 7) {
        char* end = nullptr;
        const unsigned long value = std::strtoul(argv[6], &end, 10);
        if (end == argv[6] || *end != '\\0' || value > 0xfffffffful) {
            std::fprintf(stderr, "invalid seed\\n");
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
    std::vector<uint32_t> symbols(kLargeChromaCells);
    uint32_t random_state = data_seed;
    uint64_t bit_errors[kLargeChromaCarriers * 2] = {};
    uint64_t bit_total = 0;
    uint64_t chroma_abs_delta = 0;
    uint64_t chroma_delta_squared = 0;
    uint64_t chroma_max_abs_delta = 0;

    for (int frame_index = 0; frame_index < kFrames; ++frame_index) {
        if (encode) {
            if (frame_index % repeat_frames == 0)
                for (uint32_t& symbol : symbols) symbol = next_random(random_state);
            std::copy(base_y.begin(), base_y.end(), frame.begin());
            std::copy(base_u.begin(), base_u.end(),
                    frame.begin() + static_cast<long>(kYSize));
            std::copy(base_v.begin(), base_v.end(),
                    frame.begin() + static_cast<long>(kYSize + kChromaSize));
            write_large_chroma_plane(frame.data() + kYSize, kLargeChromaWidth,
                    base_u.data(), symbols.data(), 0, amplitude);
            write_large_chroma_plane(frame.data() + kYSize + kChromaSize,
                    kLargeChromaWidth, base_v.data(), symbols.data(), 16, amplitude);
            for (size_t i = 0; i < kChromaSize; ++i) {
                const int du = static_cast<int>(frame[kYSize + i]) - base_u[i];
                const int dv = static_cast<int>(
                        frame[kYSize + kChromaSize + i]) - base_v[i];
                for (int delta : {du, dv}) {
                    const uint64_t magnitude =
                            static_cast<uint64_t>(std::abs(delta));
                    chroma_abs_delta += magnitude;
                    chroma_delta_squared += magnitude * magnitude;
                    chroma_max_abs_delta = std::max(chroma_max_abs_delta, magnitude);
                }
            }
            if (!write_all(video, frame.data(), frame.size())
                    || !write_all(symbol_file, symbols.data(),
                            symbols.size() * sizeof(uint32_t))) {
                std::fprintf(stderr, "failed to write frame %d\\n", frame_index);
                return 2;
            }
        } else {
            if (!read_all(video, frame.data(), frame.size())
                    || !read_all(symbol_file, symbols.data(),
                            symbols.size() * sizeof(uint32_t))) {
                std::fprintf(stderr, "missing frame %d\\n", frame_index);
                return 2;
            }
            const auto decoded_u = sample_large_chroma_plane(
                    frame.data() + kYSize, kLargeChromaWidth, base_u.data());
            const auto decoded_v = sample_large_chroma_plane(
                    frame.data() + kYSize + kChromaSize,
                    kLargeChromaWidth, base_v.data());
            for (int cell = 0; cell < kLargeChromaCells; ++cell) {
                const uint16_t expected_u = static_cast<uint16_t>(symbols[cell]);
                const uint16_t expected_v = static_cast<uint16_t>(symbols[cell] >> 16);
                const uint16_t diff_u = static_cast<uint16_t>(decoded_u[cell] ^ expected_u);
                const uint16_t diff_v = static_cast<uint16_t>(decoded_v[cell] ^ expected_v);
                for (int bit = 0; bit < kLargeChromaCarriers; ++bit) {
                    bit_errors[bit] += (diff_u >> bit) & 1u;
                    bit_errors[kLargeChromaCarriers + bit] += (diff_v >> bit) & 1u;
                }
                bit_total += kLargeChromaCarriers * 2;
            }
        }
    }
    std::fclose(video);
    std::fclose(symbol_file);

    if (encode) {
        const double chroma_samples = static_cast<double>(kFrames)
                * 2.0 * kChromaSize;
        const double bytes_per_second = static_cast<double>(kLargeChromaCells)
                * kLargeChromaCarriers * 2 * kFrames
                / (8.0 * repeat_frames);
        std::printf("Encoded large-tile chroma: repeat=%d seed=%u; %d carriers/plane, "
                "%d cells/frame; gross %.0f byte/s.\\n",
                repeat_frames, data_seed, kLargeChromaCarriers,
                kLargeChromaCells, bytes_per_second);
        std::printf("Chroma change: MAE %.4f, RMS %.4f, max %llu levels; luma unchanged.\\n",
                static_cast<double>(chroma_abs_delta) / chroma_samples,
                std::sqrt(static_cast<double>(chroma_delta_squared) / chroma_samples),
                static_cast<unsigned long long>(chroma_max_abs_delta));
        return 0;
    }

    uint64_t total_errors = 0;
    for (uint64_t value : bit_errors) total_errors += value;
    std::printf("Large-tile chroma BER: %llu / %llu bits (%.4f%%).\\n",
            static_cast<unsigned long long>(total_errors),
            static_cast<unsigned long long>(bit_total),
            bit_total == 0 ? 0.0 : 100.0 * total_errors / bit_total);
    std::printf("Per-carrier bit errors U0..U15,V0..V15:");
    for (uint64_t value : bit_errors)
        std::printf(" %llu", static_cast<unsigned long long>(value));
    std::printf("\\n");
    return 0;
}
