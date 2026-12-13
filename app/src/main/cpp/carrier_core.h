#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>

namespace bin2vid {
constexpr int kWidth = 1280;
constexpr int kHeight = 720;
constexpr int kGridWidth = 160;
constexpr int kGridHeight = 90;
constexpr int kTile = 8;
constexpr int kBitsPerCell = 6;
constexpr int kCells = kGridWidth * kGridHeight;
constexpr float kAmplitude[kBitsPerCell] = {
        75.0f, 75.0f, 75.0f, 75.0f, 75.0f, 75.0f
};

inline const std::array<std::array<std::array<float, kTile>, kTile>, kBitsPerCell>& basis() {
    static const auto value = [] {
        std::array<std::array<std::array<float, kTile>, kTile>, kBitsPerCell> result{};
        // Sequency-ordered 8x8 Walsh-Hadamard carriers.  Every pattern is
        // exactly +/-1/8, has zero mean on both axes, and is orthogonal to
        // local DC and linear gradients.  Unlike the cosine basis, six
        // simultaneous carriers have a strict peak bound of 6/8 of the
        // per-carrier amplitude, preventing pixel clipping in our deliberately
        // headroom-limited synthetic artwork.
        constexpr int carriers[kBitsPerCell][2] = {
                {1, 1}, {1, 2}, {2, 1}, {2, 3}, {1, 3}, {3, 1}
        };
        auto reverse3 = [](int value) {
            return ((value & 1) << 2) | (value & 2) | ((value & 4) >> 2);
        };
        auto natural_row = [&](int sequency) {
            const int gray = sequency ^ (sequency >> 1);
            return reverse3(gray);
        };
        auto hadamard = [](int row, int position) {
            unsigned value = static_cast<unsigned>(row & position);
            value ^= value >> 2;
            value ^= value >> 1;
            return (value & 1u) ? -1.0f : 1.0f;
        };
        for (int k = 0; k < kBitsPerCell; ++k) {
            const int row_x = natural_row(carriers[k][0]);
            const int row_y = natural_row(carriers[k][1]);
            for (int y = 0; y < kTile; ++y) {
                for (int x = 0; x < kTile; ++x) {
                    result[k][y][x] = hadamard(row_x, x)
                            * hadamard(row_y, y) / 8.0f;
                }
            }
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
    const int limit = std::max(0, std::min(cell_limit, kCells));
    for (int cell = 0; cell < limit; ++cell) {
        const int ox = (cell % kGridWidth) * kTile;
        const int oy = (cell / kGridWidth) * kTile;
        double sum = 0.0;
        for (int row = 0; row < kTile; ++row) {
            const uint8_t* actual = observed + (oy + row) * observed_stride + ox;
            for (int col = 0; col < kTile; ++col)
                sum += actual[col];
        }
        const float mean = static_cast<float>(sum / (kTile * kTile));
        float corr[kBitsPerCell] = {};
        for (int row = 0; row < kTile; ++row) {
            const uint8_t* actual = observed + (oy + row) * observed_stride + ox;
            for (int col = 0; col < kTile; ++col) {
                // All carrier DCT modes have zero mean. Remove only local DC;
                // fitting a gradient would erase the low-frequency carrier.
                const float residual = actual[col] - mean;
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
