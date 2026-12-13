#pragma once
#include "carrier_core.h"
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>

namespace bin2vid {
constexpr int kLargeChromaTile = 8;
constexpr int kLargeChromaWidth = kWidth / 2;
constexpr int kLargeChromaHeight = kHeight / 2;
constexpr int kLargeChromaGridWidth = kLargeChromaWidth / kLargeChromaTile;
constexpr int kLargeChromaGridHeight = kLargeChromaHeight / kLargeChromaTile;
constexpr int kLargeChromaCells = kLargeChromaGridWidth * kLargeChromaGridHeight;
constexpr int kLargeChromaCarriers = 16;
constexpr float kLargeChromaAmplitude = 34.0f;

using LargeChromaBasis = std::array<
        std::array<std::array<float, kLargeChromaTile>, kLargeChromaTile>,
        kLargeChromaCarriers>;

inline const LargeChromaBasis& large_chroma_basis() {
    static const LargeChromaBasis basis = [] {
        constexpr int frequencies[kLargeChromaCarriers][2] = {
                {1, 0}, {0, 1}, {1, 1}, {2, 0},
                {0, 2}, {2, 1}, {1, 2}, {2, 2},
                {3, 0}, {0, 3}, {3, 1}, {1, 3},
                {3, 2}, {2, 3}, {3, 3}, {4, 0}
        };
        LargeChromaBasis result{};
        for (int k = 0; k < kLargeChromaCarriers; ++k) {
            double norm = 0.0;
            for (int y = 0; y < kLargeChromaTile; ++y) {
                for (int x = 0; x < kLargeChromaTile; ++x) {
                    const double v = std::cos(3.14159265358979323846
                            * (x + 0.5) * frequencies[k][0] / kLargeChromaTile)
                            * std::cos(3.14159265358979323846
                            * (y + 0.5) * frequencies[k][1] / kLargeChromaTile);
                    result[k][y][x] = static_cast<float>(v);
                    norm += v * v;
                }
            }
            const float scale = static_cast<float>(1.0 / std::sqrt(norm));
            for (int y = 0; y < kLargeChromaTile; ++y)
                for (int x = 0; x < kLargeChromaTile; ++x)
                    result[k][y][x] *= scale;
        }
        return result;
    }();
    return basis;
}

inline void write_large_chroma_plane(uint8_t* output, int row_stride,
                                     const uint8_t* reference,
                                     const uint32_t* symbols, int bit_offset,
                                     float amplitude = kLargeChromaAmplitude) {
    const auto& basis = large_chroma_basis();
    for (int ty = 0; ty < kLargeChromaGridHeight; ++ty) {
        for (int tx = 0; tx < kLargeChromaGridWidth; ++tx) {
            const int cell = ty * kLargeChromaGridWidth + tx;
            const int ox = tx * kLargeChromaTile;
            const int oy = ty * kLargeChromaTile;
            float target[kLargeChromaCarriers];
            for (int k = 0; k < kLargeChromaCarriers; ++k)
                target[k] = (symbols[cell] & (1u << (bit_offset + k)))
                        ? amplitude : -amplitude;
            for (int y = 0; y < kLargeChromaTile; ++y) {
                const uint8_t* src = reference + (oy + y) * kLargeChromaWidth + ox;
                uint8_t* dst = output + (oy + y) * row_stride + ox;
                for (int x = 0; x < kLargeChromaTile; ++x) {
                    float value = src[x];
                    for (int k = 0; k < kLargeChromaCarriers; ++k)
                        value += target[k] * basis[k][y][x];
                    dst[x] = static_cast<uint8_t>(std::max(16,
                            std::min(240, static_cast<int>(std::lround(value)))));
                }
            }
        }
    }
}

inline std::array<uint16_t, kLargeChromaCells> sample_large_chroma_plane(
        const uint8_t* observed, int observed_stride, const uint8_t* reference,
        float* confidence = nullptr) {
    std::array<uint16_t, kLargeChromaCells> decoded{};
    const auto& basis = large_chroma_basis();
    for (int cell = 0; cell < kLargeChromaCells; ++cell) {
        const int ox = (cell % kLargeChromaGridWidth) * kLargeChromaTile;
        const int oy = (cell / kLargeChromaGridWidth) * kLargeChromaTile;
        float corr[kLargeChromaCarriers] = {};
        for (int y = 0; y < kLargeChromaTile; ++y) {
            const uint8_t* actual = observed + (oy + y) * observed_stride + ox;
            const uint8_t* expected = reference + (oy + y) * kLargeChromaWidth + ox;
            for (int x = 0; x < kLargeChromaTile; ++x) {
                const float delta = static_cast<float>(actual[x]) - expected[x];
                for (int k = 0; k < kLargeChromaCarriers; ++k)
                    corr[k] += delta * basis[k][y][x];
            }
        }
        uint16_t symbol = 0;
        for (int k = 0; k < kLargeChromaCarriers; ++k) {
            if (corr[k] > 0.0f) symbol |= static_cast<uint16_t>(1u << k);
            if (confidence != nullptr)
                confidence[cell * kLargeChromaCarriers + k] = std::fabs(corr[k]);
        }
        decoded[cell] = symbol;
    }
    return decoded;
}
} // namespace bin2vid
