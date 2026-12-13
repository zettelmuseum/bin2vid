#pragma once
#include <algorithm>
#include <array>
#include <cstdint>
#include <stdexcept>
#include <vector>

namespace bin2vid {
class ReedSolomon256 {
public:
    static uint8_t multiply(uint8_t a, uint8_t b) {
        if (!a || !b) return 0;
        const auto& t = tables();
        return t.exp[t.log[a] + t.log[b]];
    }
    static uint8_t divide(uint8_t a, uint8_t b) {
        if (!b) throw std::invalid_argument("division by zero in GF(256)");
        if (!a) return 0;
        const auto& t = tables();
        int e = static_cast<int>(t.log[a]) - static_cast<int>(t.log[b]);
        if (e < 0) e += 255;
        return t.exp[e];
    }
    static uint8_t alpha(int exponent) {
        int e = exponent % 255;
        if (e < 0) e += 255;
        return tables().exp[e];
    }

    static std::vector<uint8_t> encode(const std::vector<uint8_t>& data,
                                       int parity_bytes) {
        if (parity_bytes < 1 || parity_bytes > 128 || data.size() + parity_bytes > 255)
            throw std::invalid_argument("invalid Reed-Solomon dimensions");
        const auto& gen = generator(parity_bytes);
        std::vector<uint8_t> work(data.size() + parity_bytes, 0);
        std::copy(data.begin(), data.end(), work.begin());
        for (size_t i = 0; i < data.size(); ++i) {
            const uint8_t coefficient = work[i];
            if (!coefficient) continue;
            for (size_t j = 1; j < gen.size(); ++j)
                work[i + j] ^= multiply(gen[j], coefficient);
        }
        std::copy(data.begin(), data.end(), work.begin());
        return work;
    }

    static void decode(std::vector<uint8_t>& received, int parity_bytes) {
        if (parity_bytes < 1 || parity_bytes > 128 || received.size() > 255
                || received.size() <= static_cast<size_t>(parity_bytes))
            throw std::invalid_argument("invalid Reed-Solomon dimensions");
        std::vector<uint8_t> syndromes(parity_bytes);
        bool clean = true;
        for (int i = 0; i < parity_bytes; ++i) {
            syndromes[i] = evaluate_desc(received, alpha(i));
            clean = clean && syndromes[i] == 0;
        }
        if (clean) return;

        std::vector<uint8_t> locator(1, 1), previous(1, 1);
        int degree = 0, shift = 1;
        uint8_t last_discrepancy = 1;
        for (int n = 0; n < parity_bytes; ++n) {
            uint8_t discrepancy = syndromes[n];
            for (int i = 1; i <= degree && i < static_cast<int>(locator.size()); ++i)
                discrepancy ^= multiply(locator[i], syndromes[n - i]);
            if (discrepancy == 0) { ++shift; continue; }
            const std::vector<uint8_t> saved = locator;
            const uint8_t scale = divide(discrepancy, last_discrepancy);
            if (locator.size() < previous.size() + static_cast<size_t>(shift))
                locator.resize(previous.size() + static_cast<size_t>(shift), 0);
            for (size_t i = 0; i < previous.size(); ++i)
                locator[i + shift] ^= multiply(scale, previous[i]);
            if (2 * degree <= n) {
                degree = n + 1 - degree;
                previous = saved;
                last_discrepancy = discrepancy;
                shift = 1;
            } else {
                ++shift;
            }
        }
        if (degree < 1 || degree > parity_bytes / 2)
            throw std::runtime_error("too many Reed-Solomon errors");
        locator.resize(degree + 1);

        std::vector<int> positions;
        std::vector<uint8_t> locations;
        for (int i = 0; i < static_cast<int>(received.size()); ++i) {
            if (evaluate_ascending(locator, alpha(-i)) == 0) {
                const int position = static_cast<int>(received.size()) - 1 - i;
                positions.push_back(position);
                locations.push_back(alpha(static_cast<int>(received.size()) - 1 - position));
            }
        }
        const int errors = static_cast<int>(positions.size());
        if (errors != degree)
            throw std::runtime_error("Reed-Solomon error locator roots incomplete");

        std::vector<std::vector<uint8_t>> matrix(errors,
                std::vector<uint8_t>(errors + 1, 0));
        for (int row = 0; row < errors; ++row) {
            for (int col = 0; col < errors; ++col) {
                uint8_t value = 1;
                for (int p = 0; p < row; ++p) value = multiply(value, locations[col]);
                matrix[row][col] = value;
            }
            matrix[row][errors] = syndromes[row];
        }
        for (int col = 0; col < errors; ++col) {
            int pivot = col;
            while (pivot < errors && matrix[pivot][col] == 0) ++pivot;
            if (pivot == errors) throw std::runtime_error("singular Reed-Solomon system");
            if (pivot != col) std::swap(matrix[pivot], matrix[col]);
            const uint8_t divisor = matrix[col][col];
            for (int j = col; j <= errors; ++j)
                matrix[col][j] = divide(matrix[col][j], divisor);
            for (int row = 0; row < errors; ++row) {
                if (row == col) continue;
                const uint8_t factor = matrix[row][col];
                if (!factor) continue;
                for (int j = col; j <= errors; ++j)
                    matrix[row][j] ^= multiply(factor, matrix[col][j]);
            }
        }
        for (int i = 0; i < errors; ++i)
            received[positions[i]] ^= matrix[i][errors];
        for (int i = 0; i < parity_bytes; ++i)
            if (evaluate_desc(received, alpha(i)) != 0)
                throw std::runtime_error("Reed-Solomon correction verification failed");
    }

    static void decode_with_erasures(std::vector<uint8_t>& received, int parity_bytes,
                                      const std::vector<int>& erasures) {
        if (erasures.empty()) {
            decode(received, parity_bytes);
            return;
        }
        if (parity_bytes < 1 || parity_bytes > 128 || received.size() > 255
                || received.size() <= static_cast<size_t>(parity_bytes)
                || erasures.size() > static_cast<size_t>(parity_bytes))
            throw std::invalid_argument("invalid Reed-Solomon erasure dimensions");

        std::vector<int> known = erasures;
        std::sort(known.begin(), known.end());
        if (std::adjacent_find(known.begin(), known.end()) != known.end())
            throw std::invalid_argument("duplicate Reed-Solomon erasure position");
        for (int position : known) {
            if (position < 0 || position >= static_cast<int>(received.size()))
                throw std::invalid_argument("Reed-Solomon erasure position out of range");
        }

        std::vector<uint8_t> syndromes(parity_bytes);
        bool clean = true;
        for (int i = 0; i < parity_bytes; ++i) {
            syndromes[i] = evaluate_desc(received, alpha(i));
            clean = clean && syndromes[i] == 0;
        }
        if (clean) return;

        // Remove the known erasure exponentials from the syndrome sequence.
        // The remaining sequence contains only unknown errors, so Berlekamp-
        // Massey can locate them with the standard 2e+s <= parity condition.
        std::vector<uint8_t> erasure_locator(1, 1);
        for (int position : known) {
            const uint8_t location = alpha(static_cast<int>(received.size()) - 1 - position);
            std::vector<uint8_t> next(erasure_locator.size() + 1, 0);
            for (size_t i = 0; i < erasure_locator.size(); ++i) {
                next[i] ^= erasure_locator[i];
                next[i + 1] ^= multiply(erasure_locator[i], location);
            }
            erasure_locator.swap(next);
        }
        std::vector<uint8_t> modified;
        modified.reserve(parity_bytes - static_cast<int>(known.size()));
        for (int n = static_cast<int>(known.size()); n < parity_bytes; ++n) {
            uint8_t value = 0;
            for (size_t i = 0; i < erasure_locator.size(); ++i) {
                if (n >= static_cast<int>(i))
                    value ^= multiply(erasure_locator[i], syndromes[n - static_cast<int>(i)]);
            }
            modified.push_back(value);
        }

        std::vector<uint8_t> locator(1, 1), previous(1, 1);
        int degree = 0, shift = 1;
        uint8_t last_discrepancy = 1;
        for (int n = 0; n < static_cast<int>(modified.size()); ++n) {
            uint8_t discrepancy = modified[n];
            for (int i = 1; i <= degree && i < static_cast<int>(locator.size()); ++i)
                discrepancy ^= multiply(locator[i], modified[n - i]);
            if (discrepancy == 0) { ++shift; continue; }
            const std::vector<uint8_t> saved = locator;
            const uint8_t scale = divide(discrepancy, last_discrepancy);
            if (locator.size() < previous.size() + static_cast<size_t>(shift))
                locator.resize(previous.size() + static_cast<size_t>(shift), 0);
            for (size_t i = 0; i < previous.size(); ++i)
                locator[i + shift] ^= multiply(scale, previous[i]);
            if (2 * degree <= n) {
                degree = n + 1 - degree;
                previous = saved;
                last_discrepancy = discrepancy;
                shift = 1;
            } else {
                ++shift;
            }
        }
        if (2 * degree + static_cast<int>(known.size()) > parity_bytes)
            throw std::runtime_error("too many Reed-Solomon errors and erasures");
        locator.resize(degree + 1);

        std::vector<int> positions = known;
        for (int i = 0; i < static_cast<int>(received.size()) && degree > 0; ++i) {
            if (evaluate_ascending(locator, alpha(-i)) == 0) {
                const int position = static_cast<int>(received.size()) - 1 - i;
                if (!std::binary_search(known.begin(), known.end(), position))
                    positions.push_back(position);
            }
        }
        if (positions.size() != known.size() + static_cast<size_t>(degree))
            throw std::runtime_error("Reed-Solomon error locator roots incomplete");

        const int errors = static_cast<int>(positions.size());
        std::vector<uint8_t> locations(errors);
        for (int i = 0; i < errors; ++i)
            locations[i] = alpha(static_cast<int>(received.size()) - 1 - positions[i]);

        // Solve error magnitudes using the first 'errors' syndromes.  Known
        // erasures may be clean; their solved magnitude is then simply zero.
        std::vector<std::vector<uint8_t>> matrix(errors,
                std::vector<uint8_t>(errors + 1, 0));
        for (int row = 0; row < errors; ++row) {
            for (int col = 0; col < errors; ++col) {
                uint8_t value = 1;
                for (int p = 0; p < row; ++p) value = multiply(value, locations[col]);
                matrix[row][col] = value;
            }
            matrix[row][errors] = syndromes[row];
        }
        for (int col = 0; col < errors; ++col) {
            int pivot = col;
            while (pivot < errors && matrix[pivot][col] == 0) ++pivot;
            if (pivot == errors) throw std::runtime_error("singular Reed-Solomon erasure system");
            if (pivot != col) std::swap(matrix[pivot], matrix[col]);
            const uint8_t divisor = matrix[col][col];
            for (int j = col; j <= errors; ++j)
                matrix[col][j] = divide(matrix[col][j], divisor);
            for (int row = 0; row < errors; ++row) {
                if (row == col) continue;
                const uint8_t factor = matrix[row][col];
                if (!factor) continue;
                for (int j = col; j <= errors; ++j)
                    matrix[row][j] ^= multiply(factor, matrix[col][j]);
            }
        }
        for (int i = 0; i < errors; ++i)
            received[positions[i]] ^= matrix[i][errors];
        for (int i = 0; i < parity_bytes; ++i)
            if (evaluate_desc(received, alpha(i)) != 0)
                throw std::runtime_error("Reed-Solomon erasure correction verification failed");
    }

private:
    struct Tables { std::array<uint8_t, 512> exp{}; std::array<uint8_t, 256> log{}; };
    static const Tables& tables() {
        static const Tables t = [] {
            Tables value{};
            int x = 1;
            for (int i = 0; i < 255; ++i) {
                value.exp[i] = static_cast<uint8_t>(x);
                value.log[x] = static_cast<uint8_t>(i);
                x <<= 1;
                if (x & 0x100) x ^= 0x11d;
            }
            for (int i = 255; i < 512; ++i) value.exp[i] = value.exp[i - 255];
            return value;
        }();
        return t;
    }
    static const std::vector<uint8_t>& generator(int parity_bytes) {
        static const auto cache = [] {
            std::array<std::vector<uint8_t>, 129> values{};
            values[0] = {1};
            for (int n = 1; n <= 128; ++n) {
                const auto& prev = values[n - 1];
                values[n].assign(n + 1, 0);
                const uint8_t root = alpha(n - 1);
                for (int i = 0; i < n; ++i) {
                    values[n][i] ^= prev[i];
                    values[n][i + 1] ^= multiply(prev[i], root);
                }
            }
            return values;
        }();
        return cache[parity_bytes];
    }
    static uint8_t evaluate_desc(const std::vector<uint8_t>& poly, uint8_t x) {
        uint8_t value = poly[0];
        for (size_t i = 1; i < poly.size(); ++i) value = multiply(value, x) ^ poly[i];
        return value;
    }
    static uint8_t evaluate_ascending(const std::vector<uint8_t>& poly, uint8_t x) {
        uint8_t value = 0, power = 1;
        for (uint8_t coefficient : poly) {
            value ^= multiply(coefficient, power);
            power = multiply(power, x);
        }
        return value;
    }
};
} // namespace bin2vid
