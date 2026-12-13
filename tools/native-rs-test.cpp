#include "../app/src/main/cpp/reed_solomon.h"
#include <cstdint>
#include <cstdio>
#include <numeric>
#include <vector>

int main() {
    using namespace bin2vid;
    uint32_t state = 0x9e3779b9u;
    for (int trial = 0; trial < 100; ++trial) {
        std::vector<uint8_t> data(159);
        for (auto& value : data) {
            state ^= state << 13; state ^= state >> 17; state ^= state << 5;
            value = static_cast<uint8_t>(state >> 24);
        }
        const auto codeword = ReedSolomon256::encode(data, 96);
        for (int errors = 0; errors <= 48; ++errors) {
            auto damaged = codeword;
            for (int i = 0; i < errors; ++i) {
                state ^= state << 13; state ^= state >> 17; state ^= state << 5;
                const int position = static_cast<int>(state % 255);
                state ^= state << 13; state ^= state >> 17; state ^= state << 5;
                damaged[position] ^= static_cast<uint8_t>((state % 255) + 1);
            }
            ReedSolomon256::decode(damaged, 96);
            if (damaged != codeword) {
                std::fprintf(stderr, "RS mismatch: trial %d, errors %d\n", trial, errors);
                return 1;
            }
        }
    }
    // Mixed errors/erasures at the exact 2e+s = 71 correction boundary.
    for (int trial = 0; trial < 100; ++trial) {
        std::vector<uint8_t> data(159);
        for (auto& value : data) {
            state ^= state << 13; state ^= state >> 17; state ^= state << 5;
            value = static_cast<uint8_t>(state >> 24);
        }
        const auto codeword = ReedSolomon256::encode(data, 96);
        std::vector<int> positions(255);
        std::iota(positions.begin(), positions.end(), 0);
        for (int i = 254; i > 0; --i) {
            state ^= state << 13; state ^= state >> 17; state ^= state << 5;
            std::swap(positions[i], positions[state % (i + 1)]);
        }
        std::vector<int> erasures(positions.begin(), positions.begin() + 61);
        auto damaged = codeword;
        // 56 errors are identified as erasures; five additional errors are not.
        for (int i = 0; i < 61; ++i) {
            if (i >= 44 && i < 61) continue; // include seventeen clean erasure locations
            state ^= state << 13; state ^= state >> 17; state ^= state << 5;
            damaged[positions[i]] ^= static_cast<uint8_t>((state % 255) + 1);
        }
        for (int i = 61; i < 78; ++i) {
            state ^= state << 13; state ^= state >> 17; state ^= state << 5;
            damaged[positions[i]] ^= static_cast<uint8_t>((state % 255) + 1);
        }
        ReedSolomon256::decode_with_erasures(damaged, 96, erasures);
        if (damaged != codeword) {
            std::fprintf(stderr, "RS mixed errors/erasures mismatch: trial %d\\n", trial);
            return 1;
        }

        // Maximum erasure-only correction: all 71 marked bytes are damaged.
        erasures.assign(positions.begin(), positions.begin() + 96);
        damaged = codeword;
        for (int i = 0; i < 96; ++i) {
            state ^= state << 13; state ^= state >> 17; state ^= state << 5;
            damaged[positions[i]] ^= static_cast<uint8_t>((state % 255) + 1);
        }
        ReedSolomon256::decode_with_erasures(damaged, 96, erasures);
        if (damaged != codeword) {
            std::fprintf(stderr, "RS max erasure mismatch: trial %d\\n", trial);
            return 1;
        }
    }
    std::puts("PASS: RS(255,159), 48 errors, 61 erasures + 17 unknown errors, and 96 erasures");
    return 0;
}
