#pragma once
#include "carrier_core.h"
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>

namespace bin2vid {
constexpr int kHugeChromaTile = 16;
constexpr int kHugeChromaWidth = kWidth / 2;
constexpr int kHugeChromaHeight = kHeight / 2;
constexpr int kHugeChromaGridWidth = kHugeChromaWidth / kHugeChromaTile;
constexpr int kHugeChromaGridHeight = kHugeChromaHeight / kHugeChromaTile;
constexpr int kHugeChromaCells = kHugeChromaGridWidth * kHugeChromaGridHeight;
constexpr int kHugeChromaCarriers = 64;
constexpr int kHugeChromaMaxFrequencySum = 10;
constexpr float kHugeChromaAmplitude = 34.0f;

using HugeChromaBasis = std::array<
        std::array<std::array<float, kHugeChromaTile>, kHugeChromaTile>,
        kHugeChromaCarriers>;

struct HugeChromaSymbol {
    uint64_t u;
    uint64_t v;
};

inline const std::array<std::array<int, 2>, kHugeChromaCarriers>&
huge_chroma_frequencies() {
    static const auto frequencies = [] {
        std::array<std::array<int, 2>, kHugeChromaCarriers> result{};
        int index = 0;
        for (int sum = 1; sum <= kHugeChromaMaxFrequencySum; ++sum) {
            for (int u = 0; u <= sum; ++u) {
                const int v = sum - u;
                if (u == 0 && v == kHugeChromaMaxFrequencySum) continue;
                if (index >= kHugeChromaCarriers) break;
                result[index++] = {{u, v}};
            }
        }
        return result;
    }();
    return frequencies;
}

inline const HugeChromaBasis& huge_chroma_basis() {
    static const HugeChromaBasis basis = [] {
        HugeChromaBasis result{};
        const auto& frequencies = huge_chroma_frequencies();
        for (int k = 0; k < kHugeChromaCarriers; ++k) {
            double norm = 0.0;
            const int fu = frequencies[k][0];
            const int fv = frequencies[k][1];
            for (int y = 0; y < kHugeChromaTile; ++y) {
                for (int x = 0; x < kHugeChromaTile; ++x) {
                    const double a = std::cos(3.14159265358979323846
                            * (x + 0.5) * fu / kHugeChromaTile);
                    const double b = std::cos(3.14159265358979323846
                            * (y + 0.5) * fv / kHugeChromaTile);
                    const double value = a * b;
                    result[k][y][x] = static_cast<float>(value);
                    norm += value * value;
                }
            }
            const float scale = static_cast<float>(1.0 / std::sqrt(norm));
            for (int y = 0; y < kHugeChromaTile; ++y)
                for (int x = 0; x < kHugeChromaTile; ++x)
                    result[k][y][x] *= scale;
        }
        return result;
    }();
    return basis;
}

inline void write_huge_chroma_plane(uint8_t* output, int row_stride,
                                    const uint8_t* reference,
                                    const uint64_t* symbols,
                                    float amplitude = kHugeChromaAmplitude) {
    const auto& basis = huge_chroma_basis();
    for (int ty = 0; ty < kHugeChromaGridHeight; ++ty) {
        for (int tx = 0; tx < kHugeChromaGridWidth; ++tx) {
            const int cell = ty * kHugeChromaGridWidth + tx;
            const int ox = tx * kHugeChromaTile;
            const int oy = ty * kHugeChromaTile;
            float target[kHugeChromaCarriers];
            for (int k = 0; k < kHugeChromaCarriers; ++k)
                target[k] = (symbols[cell] & (uint64_t{1} << k))
                        ? amplitude : -amplitude;
            for (int y = 0; y < kHugeChromaTile; ++y) {
                const uint8_t* src = reference + (oy + y) * kHugeChromaWidth + ox;
                uint8_t* dst = output + (oy + y) * row_stride + ox;
                for (int x = 0; x < kHugeChromaTile; ++x) {
                    float value = src[x];
                    for (int k = 0; k < kHugeChromaCarriers; ++k)
                        value += target[k] * basis[k][y][x];
                    dst[x] = static_cast<uint8_t>(std::max(16,
                            std::min(240, static_cast<int>(std::lround(value)))));
                }
            }
        }
    }
}

inline std::array<uint64_t, kHugeChromaCells> sample_huge_chroma_plane(
        const uint8_t* observed, int observed_stride, const uint8_t* reference) {
    std::array<uint64_t, kHugeChromaCells> decoded{};
    const auto& basis = huge_chroma_basis();
    for (int cell = 0; cell < kHugeChromaCells; ++cell) {
        const int ox = (cell % kHugeChromaGridWidth) * kHugeChromaTile;
        const int oy = (cell / kHugeChromaGridWidth) * kHugeChromaTile;
        float corr[kHugeChromaCarriers] = {};
        for (int y = 0; y < kHugeChromaTile; ++y) {
            const uint8_t* actual = observed + (oy + y) * observed_stride + ox;
            const uint8_t* expected = reference + (oy + y) * kHugeChromaWidth + ox;
            for (int x = 0; x < kHugeChromaTile; ++x) {
                const float delta = static_cast<float>(actual[x]) - expected[x];
                for (int k = 0; k < kHugeChromaCarriers; ++k)
                    corr[k] += delta * basis[k][y][x];
            }
        }
        uint64_t symbol = 0;
        for (int k = 0; k < kHugeChromaCarriers; ++k)
            if (corr[k] > 0.0f) symbol |= (uint64_t{1} << k);
        decoded[cell] = symbol;
    }
    return decoded;
}
} // namespace bin2vid
