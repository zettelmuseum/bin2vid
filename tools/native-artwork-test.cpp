#include "../app/src/main/cpp/artwork_core.h"

#include <cstdint>
#include <cstdio>
#include <string>
#include <vector>

static uint64_t hash_pixels(const std::vector<uint32_t>& pixels) {
    uint64_t h = 1469598103934665603ull;
    for (uint32_t p : pixels) {
        h ^= p;
        h *= 1099511628211ull;
    }
    return h;
}

int main() {
    const std::string font = "/usr/share/fonts/truetype/dejavu/DejaVuSerif-Bold.ttf";
    std::vector<unsigned char> font_bytes;
    stbtt_fontinfo font_info{};
    const bool font_ok = bin2vid::art_load_font(font, font_bytes, font_info);
    std::printf("font loaded=%d bytes=%zu\\n", font_ok ? 1 : 0, font_bytes.size());
    const auto first = bin2vid::render_artwork(
            "Jeder Augenblick ist ein Anfang.", 0x12345678u, font);
    const auto same = bin2vid::render_artwork(
            "Jeder Augenblick ist ein Anfang.", 0x12345678u, font);
    const auto other_seed = bin2vid::render_artwork(
            "Jeder Augenblick ist ein Anfang.", 0x12345679u, font);
    const auto other_quote = bin2vid::render_artwork(
            "Auch aus kleinen Schritten entsteht ein Weg.", 0x12345678u, font);
    std::printf("art hashes: first=%llu same=%llu seed=%llu quote=%llu\\n",
            static_cast<unsigned long long>(hash_pixels(first)),
            static_cast<unsigned long long>(hash_pixels(same)),
            static_cast<unsigned long long>(hash_pixels(other_seed)),
            static_cast<unsigned long long>(hash_pixels(other_quote)));
    if (first.size() != static_cast<size_t>(bin2vid::kArtWidth) * bin2vid::kArtHeight
            || hash_pixels(first) != hash_pixels(same)
            || hash_pixels(first) == hash_pixels(other_seed)
            || hash_pixels(first) == hash_pixels(other_quote)) {
        std::fprintf(stderr, "FAIL: native artwork determinism/uniqueness\n");
        return 1;
    }

    std::vector<uint8_t> y, remainder, u, v;
    bin2vid::artwork_to_yuv(first, y, remainder, u, v);
    const size_t pixels = static_cast<size_t>(bin2vid::kArtWidth) * bin2vid::kArtHeight;
    if (y.size() != pixels || remainder.size() != pixels
            || u.size() != pixels / 4 || v.size() != pixels / 4) {
        std::fprintf(stderr, "FAIL: native artwork YUV plane dimensions\n");
        return 1;
    }
    std::printf("PASS: native artwork render deterministic and unique; %zu pixels, quote and seed alter image\n",
            first.size());
    return 0;
}
