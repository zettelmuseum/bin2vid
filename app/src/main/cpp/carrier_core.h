#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>

namespace bin2vid {
constexpr int kWidth = 1920;
constexpr int kHeight = 1080;
constexpr int kGridWidth = 160;
constexpr int kGridHeight = 90;
constexpr int kTile = 12;
constexpr int kCells = kGridWidth * kGridHeight;
constexpr float kAmplitude = 52.0f;

inline const std::array<std::array<std::array<float, kTile>, kTile>, 4>& basis() {
    static const auto value = [] {
        std::array<std::array<std::array<float, kTile>, kTile>, 4> result{};
        constexpr int carriers[4][2] = {{0, 1}, {1, 0}, {1, 1}, {0, 2}};
        for (int k = 0; k < 4; ++k) {
            double norm = 0.0;
            for (int y = 0; y < kTile; ++y) {
                for (int x = 0; x < kTile; ++x) {
                    const double v = std::cos(3.14159265358979323846
                            * (x + 0.5) * carriers[k][0] / kTile)
                            * std::cos(3.14159265358979323846
                            * (y + 0.5) * carriers[k][1] / kTile);
                    result[k][y][x] = static_cast<float>(v);
                    norm += v * v;
                }
            }
            const float scale = static_cast<float>(1.0 / std::sqrt(norm));
            for (int y = 0; y < kTile; ++y)
                for (int x = 0; x < kTile; ++x)
                    result[k][y][x] *= scale;
        }
        return result;
    }();
    return value;
}

inline uint8_t clamp_byte(int value) {
    return static_cast<uint8_t>(std::max(0, std::min(255, value)));
}

// Shared production carrier writer. Used by both JNI and the Linux test binary.
inline void write_luma(uint8_t* output, int row_stride, int pixel_stride,
                       const uint8_t* reference, const int32_t* symbols) {
    const auto& b = basis();
    for (int ty = 0; ty < kGridHeight; ++ty) {
        for (int tx = 0; tx < kGridWidth; ++tx) {
            const int cell = ty * kGridWidth + tx;
            const uint32_t symbol = static_cast<uint32_t>(symbols[cell]) & 15u;
            float current[4] = {0, 0, 0, 0};
            const int ox = tx * kTile;
            const int oy = ty * kTile;
            for (int row = 0; row < kTile; ++row) {
                const uint8_t* src = reference + (oy + row) * kWidth + ox;
                for (int col = 0; col < kTile; ++col)
                    for (int k = 0; k < 4; ++k)
                        current[k] += src[col] * b[k][row][col];
            }
            float target[4];
            for (int k = 0; k < 4; ++k)
                target[k] = (symbol & (1u << k)) ? kAmplitude : -kAmplitude;
            for (int row = 0; row < kTile; ++row) {
                const int py = oy + row;
                const uint8_t* src = reference + py * kWidth + ox;
                uint8_t* dst = output + py * row_stride + ox * pixel_stride;
                for (int col = 0; col < kTile; ++col) {
                    float v = src[col];
                    for (int k = 0; k < 4; ++k)
                        v += (target[k] - current[k]) * b[k][row][col];
                    dst[col * pixel_stride] =
                            clamp_byte(static_cast<int>(std::lround(v)));
                }
            }
        }
    }
}

// Shared production carrier sampler over luma planes.
inline std::array<int32_t, kCells> sample_luma(
        const uint8_t* observed, int observed_stride,
        const uint8_t* reference, int reference_stride, int cell_limit) {
    std::array<int32_t, kCells> decoded{};
    const auto& b = basis();
    for (int cell = 0; cell < cell_limit; ++cell) {
        const int ox = (cell % kGridWidth) * kTile;
        const int oy = (cell / kGridWidth) * kTile;
        float corr[4] = {0, 0, 0, 0};
        for (int row = 0; row < kTile; ++row) {
            const uint8_t* actual = observed + (oy + row) * observed_stride + ox;
            const uint8_t* expected = reference + (oy + row) * reference_stride + ox;
            for (int col = 0; col < kTile; ++col) {
                const float delta = static_cast<float>(actual[col]) - expected[col];
                for (int k = 0; k < 4; ++k)
                    corr[k] += delta * b[k][row][col];
            }
        }
        int symbol = 0;
        for (int k = 0; k < 4; ++k)
            if (corr[k] > 0.0f) symbol |= 1 << k;
        decoded[cell] = symbol;
    }
    return decoded;
}
} // namespace bin2vid
