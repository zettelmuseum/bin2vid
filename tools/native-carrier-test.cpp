#include "../app/src/main/cpp/carrier_core.h"

#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <vector>

int main() {
    using namespace bin2vid;
    std::vector<uint8_t> reference(kWidth * kHeight);
    std::vector<uint8_t> encoded(kWidth * kHeight);
    std::array<int32_t, kCells> symbols{};

    uint32_t state = 0x6d2b79f5u;
    for (int i = 0; i < kWidth * kHeight; ++i) {
        state ^= state << 13;
        state ^= state >> 17;
        state ^= state << 5;
        reference[i] = static_cast<uint8_t>(112 + ((i % kWidth) / 24) % 40
                + ((i / kWidth) / 18) % 30 + (state % 7));
    }
    encoded = reference;

    for (int i = 0; i < kCells; ++i) {
        state ^= state << 13;
        state ^= state >> 17;
        state ^= state << 5;
        symbols[i] = static_cast<int32_t>((state >> 8) & ((1u << kBitsPerCell) - 1u));
    }

    write_luma(encoded.data(), kWidth, 1, reference.data(), symbols.data());
    const auto decoded = sample_luma(encoded.data(), kWidth,
            reference.data(), kWidth, kCells);

    int errors = 0;
    for (int i = 0; i < kCells; ++i) {
        if (decoded[i] != symbols[i]) {
            if (errors < 8) {
                std::fprintf(stderr, "cell %d: expected %d, got %d\n",
                        i, symbols[i], decoded[i]);
            }
            ++errors;
        }
    }
    if (errors != 0) {
        std::fprintf(stderr, "FAIL: %d / %d carrier symbols differ\n",
                errors, kCells);
        return 1;
    }

    std::printf("PASS: native carrier writer/reader exact roundtrip: %d/%d symbols\n",
            kCells, kCells);
    return 0;
}
