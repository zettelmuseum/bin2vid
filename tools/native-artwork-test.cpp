#include "../app/src/main/cpp/artwork_core.h"
#include "../app/src/main/cpp/carrier_core.h"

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
    const float font_scale = stbtt_ScaleForPixelHeight(&font_info, 100.0f);
    int gx0 = 0, gy0 = 0, gx1 = 0, gy1 = 0;
    stbtt_GetCodepointBitmapBox(&font_info, 'A', font_scale, font_scale,
            &gx0, &gy0, &gx1, &gy1);
    const int gw = gx1 - gx0, gh = gy1 - gy0;
    std::vector<unsigned char> glyph(static_cast<size_t>(gw) * gh);
    stbtt_MakeCodepointBitmap(&font_info, glyph.data(), gw, gh, gw,
            font_scale, font_scale, 'A');
    size_t ink = 0, nonzero = 0;
    unsigned int maximum = 0;
    for (unsigned char value : glyph) { ink += value; nonzero += value != 0; maximum = std::max(maximum, static_cast<unsigned int>(value)); }
    int advance = 0, bearing = 0, ascent = 0, descent = 0, gap = 0;
    stbtt_GetCodepointHMetrics(&font_info, 'A', &advance, &bearing);
    stbtt_GetFontVMetrics(&font_info, &ascent, &descent, &gap);
    std::printf("glyph A: %dx%d ink=%zu nonzero=%zu max=%u scale=%f advance=%d bearing=%d metrics=%d/%d/%d\\n",
            gw, gh, ink, nonzero, maximum, font_scale, advance, bearing, ascent, descent, gap);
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
    std::vector<uint8_t> embedded = y;
    std::vector<int32_t> symbols(bin2vid::kCells);
    for (int i = 0; i < bin2vid::kCells; ++i)
        symbols[static_cast<size_t>(i)] = (i * 13 + (i >> 4) + 7) & ((1 << bin2vid::kBitsPerCell) - 1);
    bin2vid::write_luma(embedded.data(), bin2vid::kWidth, 1,
            y.data(), symbols.data());
    const auto decoded = bin2vid::sample_luma(embedded.data(), bin2vid::kWidth,
            y.data(), bin2vid::kWidth, bin2vid::kCells);
    for (int i = 0; i < bin2vid::kCells; ++i) {
        if (decoded[static_cast<size_t>(i)] != symbols[static_cast<size_t>(i)]) {
            std::fprintf(stderr, "FAIL: artwork-backed carrier mismatch at cell %d\\n", i);
            return 1;
        }
    }
    std::printf("PASS: native artwork deterministic and unique; YUV planes and all %d eleven-bit artwork-backed carrier cells round-trip\n",
            bin2vid::kCells);
    return 0;
}
