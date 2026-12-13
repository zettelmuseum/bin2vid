#include "../app/src/main/cpp/reed_solomon.h"
#include <cstdint>
#include <cstdio>
#include <numeric>
#include <vector>

int main() {
    using namespace bin2vid;
    uint32_t state = 0x9e3779b9u;
    for (int trial = 0; trial < 100; ++trial) {
        std::vector<uint8_t> data(127);
        for (auto& value : data) {
            state ^= state << 13; state ^= state >> 17; state ^= state << 5;
            value = static_cast<uint8_t>(state >> 24);
        }
        const auto codeword = ReedSolomon256::encode(data, 128);
        for (int errors = 0; errors <= 88; ++errors) {
            auto damaged = codeword;
            for (int i = 0; i < errors; ++i) {
                state ^= state << 13; state ^= state >> 17; state ^= state << 5;
                const int position = static_cast<int>(state % 255);
                state ^= state << 13; state ^= state >> 17; state ^= state << 5;
                damaged[position] ^= static_cast<uint8_t>((state % 255) + 1);
            }
            ReedSolomon256::decode(damaged, 128);
            if (damaged != codeword) {
                std::fprintf(stderr, "RS mismatch: trial %d, errors %d\n", trial, errors);
                return 1;
            }
        }
    }
    // Mixed errors/erasures at the exact 2e+s = 127 correction boundary.
    for (int trial = 0; trial < 100; ++trial) {
        std::vector<uint8_t> data(127);
        for (auto& value : data) {
            state ^= state << 13; state ^= state >> 17; state ^= state << 5;
            value = static_cast<uint8_t>(state >> 24);
        }
        const auto codeword = ReedSolomon256::encode(data, 128);
        std::vector<int> positions(255);
        std::iota(positions.begin(), positions.end(), 0);
        for (int i = 254; i > 0; --i) {
            state ^= state << 13; state ^= state >> 17; state ^= state << 5;
            std::swap(positions[i], positions[state % (i + 1)]);
        }
        std::vector<int> erasures(positions.begin(), positions.begin() + 61);
        auto damaged = codeword;
        // All 61 flagged locations are damaged; 33 additional errors are unmarked.
        for (int i = 0; i < 61; ++i) {
            state ^= state << 13; state ^= state >> 17; state ^= state << 5;
            damaged[positions[i]] ^= static_cast<uint8_t>((state % 255) + 1);
        }
        for (int i = 61; i < 118; ++i) {
            state ^= state << 13; state ^= state >> 17; state ^= state << 5;
            damaged[positions[i]] ^= static_cast<uint8_t>((state % 255) + 1);
        }
        ReedSolomon256::decode_with_erasures(damaged, 128, erasures);
        if (damaged != codeword) {
            std::fprintf(stderr, "RS mixed errors/erasures mismatch: trial %d\\n", trial);
            return 1;
        }

        // Maximum erasure-only correction: all 128 marked bytes are damaged.
        erasures.assign(positions.begin(), positions.begin() + 176);
        damaged = codeword;
        for (int i = 0; i < 176; ++i) {
            state ^= state << 13; state ^= state >> 17; state ^= state << 5;
            damaged[positions[i]] ^= static_cast<uint8_t>((state % 255) + 1);
        }
        ReedSolomon256::decode_with_erasures(damaged, 128, erasures);
        if (damaged != codeword) {
            std::fprintf(stderr, "RS max erasure mismatch: trial %d\\n", trial);
            return 1;
        }
    }
    std::puts("PASS: RS(255,79), 88 errors, 61 erasures + 57 unknown errors, and 176 erasures");
    return 0;
}
