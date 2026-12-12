#include "../app/src/main/cpp/reed_solomon.h"
#include <cstdint>
#include <cstdio>
#include <vector>

int main() {
    using namespace bin2vid;
    uint32_t state = 0x9e3779b9u;
    for (int trial = 0; trial < 100; ++trial) {
        std::vector<uint8_t> data(223);
        for (auto& value : data) {
            state ^= state << 13; state ^= state >> 17; state ^= state << 5;
            value = static_cast<uint8_t>(state >> 24);
        }
        const auto codeword = ReedSolomon256::encode(data, 32);
        for (int errors = 0; errors <= 16; ++errors) {
            auto damaged = codeword;
            for (int i = 0; i < errors; ++i) {
                state ^= state << 13; state ^= state >> 17; state ^= state << 5;
                const int position = static_cast<int>(state % 255);
                state ^= state << 13; state ^= state >> 17; state ^= state << 5;
                damaged[position] ^= static_cast<uint8_t>((state % 255) + 1);
            }
            ReedSolomon256::decode(damaged, 32);
            if (damaged != codeword) {
                std::fprintf(stderr, "RS mismatch: trial %d, errors %d\n", trial, errors);
                return 1;
            }
        }
    }
    std::puts("PASS: RS(255,223), 100 trials with 0..16 random byte errors");
    return 0;
}
