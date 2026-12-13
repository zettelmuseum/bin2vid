#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <fstream>
#include <iterator>
#include <stdexcept>
#include <string>
#include <vector>

#define STB_TRUETYPE_IMPLEMENTATION
#include "stb_truetype.h"

namespace bin2vid {

constexpr int kArtWidth = 1280;
constexpr int kArtHeight = 720;

inline int artwork_y709_limited(int red, int green, int blue) {
    const int value = 47 * red + 157 * green + 16 * blue + 128;
    return std::max(16, std::min(235, (value >> 8) + 16));
}

inline uint8_t artwork_gray709(int red, int green, int blue) {
    const int limited = artwork_y709_limited(red, green, blue);
    return static_cast<uint8_t>(std::max(0, std::min(255,
            ((limited - 16) * 255 + 109) / 219)));
}

inline uint32_t art_rgba(int r, int g, int b, int a = 255) {
    return (static_cast<uint32_t>(a) << 24)
            | (static_cast<uint32_t>(r) << 16)
            | (static_cast<uint32_t>(g) << 8)
            | static_cast<uint32_t>(b);
}

inline uint32_t art_blend(uint32_t dst, int r, int g, int b, int a) {
    a = std::max(0, std::min(255, a));
    const int inv = 255 - a;
    const int dr = (dst >> 16) & 255, dg = (dst >> 8) & 255, db = dst & 255;
    return art_rgba((r * a + dr * inv + 127) / 255,
            (g * a + dg * inv + 127) / 255,
            (b * a + db * inv + 127) / 255);
}

inline uint32_t art_random(uint32_t& s) {
    s ^= s << 13; s ^= s >> 17; s ^= s << 5;
    return s;
}

inline std::vector<uint32_t> art_utf8(const std::string& text) {
    std::vector<uint32_t> out;
    for (size_t i = 0; i < text.size();) {
        const uint8_t c = static_cast<uint8_t>(text[i++]);
        if (c < 0x80) { out.push_back(c); continue; }
        uint32_t cp = 0xfffd;
        int n = (c & 0xe0) == 0xc0 ? 1 : (c & 0xf0) == 0xe0 ? 2
                : (c & 0xf8) == 0xf0 ? 3 : 0;
        if (n == 0 || i + static_cast<size_t>(n) > text.size()) {
            out.push_back(cp); continue;
        }
        cp = c & (n == 1 ? 0x1f : n == 2 ? 0x0f : 0x07);
        bool valid = true;
        for (int j = 0; j < n; ++j) {
            const uint8_t d = static_cast<uint8_t>(text[i++]);
            if ((d & 0xc0) != 0x80) { valid = false; break; }
            cp = (cp << 6) | (d & 0x3f);
        }
        if (!valid || cp > 0x10ffff || (cp >= 0xd800 && cp <= 0xdfff))
            cp = 0xfffd;
        out.push_back(cp);
    }
    return out;
}

inline bool art_load_font(const std::string& requested,
                          std::vector<unsigned char>& bytes,
                          stbtt_fontinfo& font) {
    const std::array<std::string, 4> candidates = {{
        requested,
        "/system/fonts/NotoSerif-BoldItalic.ttf",
        "/system/fonts/Roboto-BoldItalic.ttf",
        "/usr/share/fonts/truetype/dejavu/DejaVuSerif-Bold.ttf"
    }};
    for (const auto& path : candidates) {
        if (path.empty()) continue;
        std::ifstream in(path, std::ios::binary);
        if (!in) continue;
        bytes.assign(std::istreambuf_iterator<char>(in), {});
        if (!bytes.empty() && stbtt_InitFont(&font, bytes.data(), 0)) return true;
    }
    return false;
}

inline float art_text_width(const std::vector<uint32_t>& cps,
                            const stbtt_fontinfo& font, float scale) {
    float width = 0.0f;
    int previous = 0;
    for (uint32_t cp : cps) {
        int advance = 0, bearing = 0;
        stbtt_GetCodepointHMetrics(&font, static_cast<int>(cp), &advance, &bearing);
        const int glyph = stbtt_FindGlyphIndex(&font, static_cast<int>(cp));
        if (previous) width += scale * stbtt_GetGlyphKernAdvance(&font, previous, glyph);
        width += scale * advance;
        previous = glyph;
    }
    return width;
}

inline void art_blit_glyph(std::vector<uint32_t>& pixels, int x, int baseline,
                           uint32_t cp, const stbtt_fontinfo& font, float scale,
                           int red, int green, int blue, int alpha) {
    int x0 = 0, y0 = 0, x1 = 0, y1 = 0;
    stbtt_GetCodepointBitmapBox(&font, static_cast<int>(cp), scale, scale,
            &x0, &y0, &x1, &y1);
    const int w = x1 - x0, h = y1 - y0;
    if (w <= 0 || h <= 0 || w > 500 || h > 500) return;
    std::vector<unsigned char> bitmap(static_cast<size_t>(w) * h);
    stbtt_MakeCodepointBitmap(&font, bitmap.data(), w, h, w, scale, scale,
            static_cast<int>(cp));
    const int left = x + x0, top = baseline + y0;
    for (int gy = 0; gy < h; ++gy) {
        const int py = top + gy;
        if (py < 0 || py >= kArtHeight) continue;
        for (int gx = 0; gx < w; ++gx) {
            const int px = left + gx;
            if (px < 0 || px >= kArtWidth) continue;
            const int coverage = bitmap[static_cast<size_t>(gy) * w + gx] * alpha / 255;
            if (coverage == 0) continue;
            const size_t at = static_cast<size_t>(py) * kArtWidth + px;
            pixels[at] = art_blend(pixels[at], red, green, blue, coverage);
        }
    }
}

inline void art_draw_text(std::vector<uint32_t>& pixels, const std::string& quote,
                          const stbtt_fontinfo& font, uint32_t seed) {
    const auto cps = art_utf8(quote);
    if (cps.empty()) return;
    float pixel_height = cps.size() > 58 ? 55.0f : cps.size() > 42 ? 64.0f : 75.0f;
    std::vector<std::vector<uint32_t>> lines;
    float scale = stbtt_ScaleForPixelHeight(&font, pixel_height);
    const float max_width = static_cast<float>(kArtWidth - 160);
    auto wrap = [&](float sc) {
        std::vector<std::vector<uint32_t>> result(1);
        for (uint32_t cp : cps) {
            if (cp == '\n') { if (result.size() < 4) result.emplace_back(); continue; }
            auto& line = result.back();
            line.push_back(cp);
            if (art_text_width(line, font, sc) > max_width && line.size() > 1) {
                uint32_t last = line.back();
                line.pop_back();
                size_t split = line.size();
                while (split > 0 && line[split - 1] != ' ') --split;
                if (split > 0) {
                    std::vector<uint32_t> rest(line.begin() + static_cast<long>(split), line.end());
                    line.erase(line.begin() + static_cast<long>(split), line.end());
                    if (result.size() < 4) {
                        rest.push_back(last);
                        result.push_back(std::move(rest));
                    }
                } else if (result.size() < 4) result.push_back({last});
            }
        }
        while (!result.empty() && result.back().empty()) result.pop_back();
        return result;
    };
    for (;;) {
        lines = wrap(scale);
        float widest = 0;
        for (const auto& line : lines)
            widest = std::max(widest, art_text_width(line, font, scale));
        if ((lines.size() <= 4 && widest <= max_width) || pixel_height <= 28.0f) break;
        pixel_height -= 1.5f;
        scale = stbtt_ScaleForPixelHeight(&font, pixel_height);
    }
    int ascent = 0, descent = 0, line_gap = 0;
    stbtt_GetFontVMetrics(&font, &ascent, &descent, &line_gap);
    const int line_height = static_cast<int>(std::lround((ascent - descent + line_gap)
            * scale * 1.05f)) + 3;
    const int total_height = line_height * static_cast<int>(lines.size());
    const int first_baseline = (kArtHeight - total_height) / 2
            + static_cast<int>(std::lround(ascent * scale));
    const bool serif = (seed & 1u) == 0;
    const int text_r = serif ? 249 : 245;
    const int text_g = serif ? 243 : 247;
    const int text_b = serif ? 232 : 242;
    for (int pass = 0; pass < 2; ++pass) {
        for (size_t li = 0; li < lines.size(); ++li) {
            const auto& line = lines[li];
            float width = art_text_width(line, font, scale);
            float pen = (kArtWidth - width) * 0.5f;
            int previous = 0;
            const int baseline = first_baseline + static_cast<int>(li) * line_height;
            for (uint32_t cp : line) {
                int advance = 0, bearing = 0;
                stbtt_GetCodepointHMetrics(&font, static_cast<int>(cp), &advance, &bearing);
                const int glyph = stbtt_FindGlyphIndex(&font, static_cast<int>(cp));
                if (previous) pen += scale * stbtt_GetGlyphKernAdvance(&font, previous, glyph);
                const int x = static_cast<int>(std::lround(pen));
                if (pass == 0) {
                    for (int oy = -1; oy <= 1; ++oy)
                        for (int ox = -1; ox <= 1; ++ox)
                            art_blit_glyph(pixels, x + ox, baseline + oy, cp, font,
                                    scale, 8, 12, 19, 210);
                } else {
                    art_blit_glyph(pixels, x, baseline, cp, font, scale,
                            text_r, text_g, text_b, 255);
                }
                pen += scale * advance;
                previous = glyph;
            }
        }
    }
}

inline std::vector<uint32_t> render_artwork(const std::string& quote,
                                             uint32_t seed,
                                             const std::string& font_path = {}) {
    std::vector<uint32_t> pixels(static_cast<size_t>(kArtWidth) * kArtHeight);
    const std::array<std::array<int, 3>, 5> stops = {{
        {{36, 56, 78}}, {{65, 108, 119}}, {{143, 138, 120}},
        {{190, 146, 117}}, {{224, 201, 160}}
    }};
    for (int y = 0; y < kArtHeight; ++y) {
        for (int x = 0; x < kArtWidth; ++x) {
            const float t = std::min(0.99999f, (x + y) / 2000.0f) * 4.0f;
            const int index = static_cast<int>(t);
            const float f = t - index;
            const auto& a = stops[static_cast<size_t>(index)];
            const auto& b = stops[static_cast<size_t>(index + 1)];
            int r = static_cast<int>(a[0] + (b[0] - a[0]) * f);
            int g = static_cast<int>(a[1] + (b[1] - a[1]) * f);
            int bl = static_cast<int>(a[2] + (b[2] - a[2]) * f);
            const float nx = x / static_cast<float>(kArtWidth);
            const float ny = y / static_cast<float>(kArtHeight);
            const std::array<std::array<float, 4>, 5> glows = {{
                {{0.22f, 0.28f, 0.27f, 0.17f}}, {{0.72f, 0.34f, 0.32f, 0.12f}},
                {{0.48f, 0.78f, 0.38f, 0.11f}}, {{0.91f, 0.82f, 0.23f, 0.10f}},
                {{0.08f, 0.88f, 0.20f, 0.09f}}
            }};
            for (const auto& glow : glows) {
                const float dx = (nx - glow[0]) * kArtWidth / (glow[2] * kArtWidth);
                const float dy = (ny - glow[1]) * kArtHeight / (glow[2] * kArtHeight);
                const float q = std::exp(-(dx * dx + dy * dy) * 2.0f);
                r = std::min(255, r + static_cast<int>((70 - r) * q * glow[3] * 5));
                g = std::min(255, g + static_cast<int>((150 - g) * q * glow[3] * 5));
                bl = std::min(255, bl + static_cast<int>((170 - bl) * q * glow[3] * 5));
            }
            pixels[static_cast<size_t>(y) * kArtWidth + x] = art_rgba(r, g, bl);
        }
    }

    uint32_t rng = seed ^ 0x9e3779b9u;
    const int composition = static_cast<int>(seed % 5u);
    for (int shape = 0; shape < 24; ++shape) {
        const int cx = static_cast<int>(art_random(rng) % kArtWidth);
        const int cy = 74 + static_cast<int>(art_random(rng) % 566);
        const int radius = 23 + static_cast<int>(art_random(rng) % 174);
        const int cr = 110 + static_cast<int>(art_random(rng) % 100);
        const int cg = 115 + static_cast<int>(art_random(rng) % 100);
        const int cb = 125 + static_cast<int>(art_random(rng) % 100);
        const int alpha = 18 + static_cast<int>(art_random(rng) % 25);
        const int y0 = std::max(74, cy - radius), y1 = std::min(kArtHeight, cy + radius);
        const int x0 = std::max(0, cx - radius), x1 = std::min(kArtWidth, cx + radius);
        for (int y = y0; y < y1; ++y) {
            for (int x = x0; x < x1; ++x) {
                const float dx = (x - cx) / static_cast<float>(radius);
                const float dy = (y - cy) / static_cast<float>(radius);
                const float d = dx * dx + dy * dy;
                if (d < 1.0f) {
                    const int a = static_cast<int>(alpha * (1.0f - d) * (composition == 2 ? 1.3f : 1.0f));
                    auto& p = pixels[static_cast<size_t>(y) * kArtWidth + x];
                    p = art_blend(p, cr, cg, cb, a);
                }
            }
        }
    }

    std::vector<unsigned char> font_bytes;
    stbtt_fontinfo font{};
    if (art_load_font(font_path, font_bytes, font)) art_draw_text(pixels, quote, font, seed);

    // Keep headroom for all eleven carrier basis functions, including bright quote glyphs.
    // The carrier writer adds a signed per-pixel luma delta; unclamped highlights/shadows
    // would clip and become undecodable after video encoding.
    for (uint32_t& pixel : pixels) {
        int red = static_cast<int>((pixel >> 16) & 255);
        int green = static_cast<int>((pixel >> 8) & 255);
        int blue = static_cast<int>(pixel & 255);
        const int luma = artwork_gray709(red, green, blue);
        const int target = std::max(76, std::min(179, luma));
        if (target != luma) {
            const int delta = target - luma;
            red = std::max(0, std::min(255, red + delta));
            green = std::max(0, std::min(255, green + delta));
            blue = std::max(0, std::min(255, blue + delta));
            pixel = art_rgba(red, green, blue);
        }
    }
    return pixels;
}

inline void artwork_to_yuv(const std::vector<uint32_t>& pixels,
                           std::vector<uint8_t>& y_plane,
                           std::vector<uint8_t>& remainder,
                           std::vector<uint8_t>& u_plane,
                           std::vector<uint8_t>& v_plane) {
    const size_t count = static_cast<size_t>(kArtWidth) * kArtHeight;
    if (pixels.size() != count) throw std::invalid_argument("invalid artwork dimensions");
    y_plane.resize(count);
    remainder.resize(count);
    const size_t chroma = count / 4;
    u_plane.resize(chroma);
    v_plane.resize(chroma);
    for (size_t i = 0; i < count; ++i) {
        const uint32_t p = pixels[i];
        const int r = (p >> 16) & 255, g = (p >> 8) & 255, b = p & 255;
        const int n = 47 * r + 157 * g + 16 * b + 128;
        y_plane[i] = static_cast<uint8_t>(std::max(0, std::min(255, (n >> 8) + 16)));
        remainder[i] = static_cast<uint8_t>(n & 255);
    }
    for (int y = 0; y < kArtHeight; y += 2) {
        for (int x = 0; x < kArtWidth; x += 2) {
            int su = 0, sv = 0;
            for (int dy = 0; dy < 2; ++dy) for (int dx = 0; dx < 2; ++dx) {
                const uint32_t p = pixels[static_cast<size_t>(y + dy) * kArtWidth + x + dx];
                const int r = (p >> 16) & 255, g = (p >> 8) & 255, b = p & 255;
                su += std::max(0, std::min(255, ((-26*r - 87*g + 112*b + 128) >> 8) + 128));
                sv += std::max(0, std::min(255, ((112*r - 102*g - 10*b + 128) >> 8) + 128));
            }
            const size_t at = static_cast<size_t>(y / 2) * (kArtWidth / 2) + x / 2;
            u_plane[at] = static_cast<uint8_t>((su + 2) / 4);
            v_plane[at] = static_cast<uint8_t>((sv + 2) / 4);
        }
    }
}

} // namespace bin2vid
