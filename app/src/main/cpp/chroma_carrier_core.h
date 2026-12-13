#pragma once
#include "carrier_core.h"
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>

namespace bin2vid {
constexpr int kChromaTile = 4;
constexpr int kChromaWidth = kWidth / 2;
constexpr int kChromaHeight = kHeight / 2;
constexpr int kChromaGridWidth = kChromaWidth / kChromaTile;
constexpr int kChromaGridHeight = kChromaHeight / kChromaTile;
constexpr int kChromaCells = kChromaGridWidth * kChromaGridHeight;
constexpr int kChromaCarriers = 4;
constexpr float kChromaAmplitude = 34.0f;

using ChromaBasis = std::array<std::array<std::array<float, kChromaTile>,
        kChromaTile>, kChromaCarriers>;

inline ChromaBasis make_chroma_basis(const int (*frequencies)[2]) {
    ChromaBasis result{};
    for (int k = 0; k < kChromaCarriers; ++k) {
        double norm = 0.0;
        for (int y = 0; y < kChromaTile; ++y) {
            for (int x = 0; x < kChromaTile; ++x) {
                const double v = std::cos(3.14159265358979323846
                        * (x + 0.5) * frequencies[k][0] / kChromaTile)
                        * std::cos(3.14159265358979323846
                        * (y + 0.5) * frequencies[k][1] / kChromaTile);
                result[k][y][x] = static_cast<float>(v);
                norm += v * v;
            }
        }
        const float scale = static_cast<float>(1.0 / std::sqrt(norm));
        for (int y = 0; y < kChromaTile; ++y)
            for (int x = 0; x < kChromaTile; ++x)
                result[k][y][x] *= scale;
    }
    return result;
}

inline const ChromaBasis& chroma_basis(int carrier_set = 0) {
    static const ChromaBasis high_frequency = [] {
        constexpr int frequencies[kChromaCarriers][2] = {
                {1, 1}, {1, 2}, {2, 1}, {2, 2}
        };
        return make_chroma_basis(frequencies);
    }();
    static const ChromaBasis smooth_frequency = [] {
        constexpr int frequencies[kChromaCarriers][2] = {
                {1, 0}, {0, 1}, {1, 1}, {0, 2}
        };
        return make_chroma_basis(frequencies);
    }();
    static const ChromaBasis axis_frequency = [] {
        constexpr int frequencies[kChromaCarriers][2] = {
                {1, 0}, {0, 1}, {2, 0}, {0, 2}
        };
        return make_chroma_basis(frequencies);
    }();
    return carrier_set == 2 ? axis_frequency
            : carrier_set == 1 ? smooth_frequency : high_frequency;
}

inline void write_chroma_plane(uint8_t* output, int row_stride,
                               const uint8_t* reference,
                               const uint8_t* symbols, int bit_offset,
                               float amplitude = kChromaAmplitude,
                               int carrier_set = 0,
                               int active_carriers = kChromaCarriers) {
    const auto& basis = chroma_basis(carrier_set);
    for (int ty = 0; ty < kChromaGridHeight; ++ty) {
        for (int tx = 0; tx < kChromaGridWidth; ++tx) {
            const int cell = ty * kChromaGridWidth + tx;
            const int ox = tx * kChromaTile;
            const int oy = ty * kChromaTile;
            float target[kChromaCarriers];
            for (int k = 0; k < active_carriers; ++k)
                target[k] = (symbols[cell] & (1u << (bit_offset + k)))
                        ? amplitude : -amplitude;
            for (int y = 0; y < kChromaTile; ++y) {
                const uint8_t* src = reference + (oy + y) * kChromaWidth + ox;
                uint8_t* dst = output + (oy + y) * row_stride + ox;
                for (int x = 0; x < kChromaTile; ++x) {
                    float value = src[x];
                    for (int k = 0; k < active_carriers; ++k)
                        value += target[k] * basis[k][y][x];
                    dst[x] = static_cast<uint8_t>(std::max(16,
                            std::min(240, static_cast<int>(std::lround(value)))));
                }
            }
        }
    }
}

inline std::array<uint8_t, kChromaCells> sample_chroma_plane(
        const uint8_t* observed, int observed_stride,
        const uint8_t* reference, int cell_limit = kChromaCells,
        float* confidence = nullptr, int carrier_set = 0,
        int active_carriers = kChromaCarriers) {
    std::array<uint8_t, kChromaCells> decoded{};
    const auto& basis = chroma_basis(carrier_set);
    const int limit = std::max(0, std::min(cell_limit, kChromaCells));
    for (int cell = 0; cell < limit; ++cell) {
        const int ox = (cell % kChromaGridWidth) * kChromaTile;
        const int oy = (cell / kChromaGridWidth) * kChromaTile;
        float corr[kChromaCarriers] = {};
        for (int y = 0; y < kChromaTile; ++y) {
            const uint8_t* actual = observed + (oy + y) * observed_stride + ox;
            const uint8_t* expected = reference + (oy + y) * kChromaWidth + ox;
            for (int x = 0; x < kChromaTile; ++x) {
                const float delta = static_cast<float>(actual[x]) - expected[x];
                for (int k = 0; k < kChromaCarriers; ++k)
                    corr[k] += delta * basis[k][y][x];
            }
        }
        uint8_t symbol = 0;
        for (int k = 0; k < active_carriers; ++k) {
            if (corr[k] > 0.0f) symbol |= static_cast<uint8_t>(1u << k);
            if (confidence != nullptr)
                confidence[cell * kChromaCarriers + k] = std::fabs(corr[k]);
        }
        decoded[cell] = symbol;
    }
    return decoded;
}
} // namespace bin2vid
