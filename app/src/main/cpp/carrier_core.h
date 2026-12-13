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
constexpr int kBitsPerCell = 6;
constexpr int kCells = kGridWidth * kGridHeight;
constexpr float kAmplitude[kBitsPerCell] = {56.0f, 56.0f, 56.0f, 64.0f, 62.0f, 72.0f};

inline const std::array<std::array<std::array<float, kTile>, kTile>, kBitsPerCell>& basis() {
    static const auto value = [] {
        std::array<std::array<std::array<float, kTile>, kTile>, kBitsPerCell> result{};
        constexpr int carriers[kBitsPerCell][2] = {{1, 1}, {1, 2}, {2, 1}, {2, 2}, {1, 3}, {3, 1}};
        for (int k = 0; k < kBitsPerCell; ++k) {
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
            const uint32_t symbol = static_cast<uint32_t>(symbols[cell]) & ((1u << kBitsPerCell) - 1u);
            const int ox = tx * kTile;
            const int oy = ty * kTile;
            float target[kBitsPerCell];
            for (int k = 0; k < kBitsPerCell; ++k)
                target[k] = (symbol & (1u << k)) ? kAmplitude[k] : -kAmplitude[k];
            for (int row = 0; row < kTile; ++row) {
                const int py = oy + row;
                const uint8_t* src = reference + py * kWidth + ox;
                uint8_t* dst = output + py * row_stride + ox * pixel_stride;
                for (int col = 0; col < kTile; ++col) {
                    float v = src[col];
                    // The decoder correlates (observed - reference), so encode
                    // the signed carrier delta directly rather than forcing the
                    // absolute image coefficient to a target value.
                    for (int k = 0; k < kBitsPerCell; ++k)
                        v += target[k] * b[k][row][col];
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
        const uint8_t* reference, int reference_stride, int cell_limit,
        float* confidence = nullptr) {
    std::array<int32_t, kCells> decoded{};
    const auto& b = basis();
    for (int cell = 0; cell < cell_limit; ++cell) {
        const int ox = (cell % kGridWidth) * kTile;
        const int oy = (cell / kGridWidth) * kTile;
        float corr[kBitsPerCell] = {};
        for (int row = 0; row < kTile; ++row) {
            const uint8_t* actual = observed + (oy + row) * observed_stride + ox;
            const uint8_t* expected = reference + (oy + row) * reference_stride + ox;
            for (int col = 0; col < kTile; ++col) {
                const float delta = static_cast<float>(actual[col]) - expected[col];
                for (int k = 0; k < kBitsPerCell; ++k)
                    corr[k] += delta * b[k][row][col];
            }
        }
        int symbol = 0;
        for (int k = 0; k < kBitsPerCell; ++k) {
            if (corr[k] > 0.0f) symbol |= 1 << k;
            if (confidence != nullptr)
                confidence[cell * kBitsPerCell + k] = std::fabs(corr[k]);
        }
        decoded[cell] = symbol;
    }
    return decoded;
}

/*
 * Bootstrap decoder: recover the scattered packet header before its
 * quote/seed-specific reference image is known.  Each carrier basis has
 * nonzero horizontal and vertical frequency, so it is orthogonal to a
 * locally fitted affine background (constant + x slope + y slope).
 */
inline std::array<int32_t, kCells> sample_luma_blind(
        const uint8_t* observed, int observed_stride, int cell_limit) {
    std::array<int32_t, kCells> decoded{};
    const auto& b = basis();
    const float center = (kTile - 1) * 0.5f;
    float sum_x2 = 0.0f, sum_y2 = 0.0f;
    for (int i = 0; i < kTile; ++i) {
        const float d = i - center;
        sum_x2 += d * d * kTile;
        sum_y2 += d * d * kTile;
    }
    const int limit = std::max(0, std::min(cell_limit, kCells));
    for (int cell = 0; cell < limit; ++cell) {
        const int ox = (cell % kGridWidth) * kTile;
        const int oy = (cell / kGridWidth) * kTile;
        double sum = 0.0, sum_x = 0.0, sum_y = 0.0;
        for (int row = 0; row < kTile; ++row) {
            const float dy = row - center;
            const uint8_t* actual = observed + (oy + row) * observed_stride + ox;
            for (int col = 0; col < kTile; ++col) {
                const float dx = col - center;
                const double value = actual[col];
                sum += value;
                sum_x += dx * value;
                sum_y += dy * value;
            }
        }
        const float mean = static_cast<float>(sum / (kTile * kTile));
        const float slope_x = static_cast<float>(sum_x / sum_x2);
        const float slope_y = static_cast<float>(sum_y / sum_y2);
        float corr[kBitsPerCell] = {};
        for (int row = 0; row < kTile; ++row) {
            const float dy = row - center;
            const uint8_t* actual = observed + (oy + row) * observed_stride + ox;
            for (int col = 0; col < kTile; ++col) {
                const float dx = col - center;
                const float residual = actual[col] - mean
                        - slope_x * dx - slope_y * dy;
                for (int k = 0; k < kBitsPerCell; ++k)
                    corr[k] += residual * b[k][row][col];
            }
        }
        int symbol = 0;
        for (int k = 0; k < kBitsPerCell; ++k)
            if (corr[k] > 0.0f) symbol |= 1 << k;
        decoded[cell] = symbol;
    }
    return decoded;
}

} // namespace bin2vid
