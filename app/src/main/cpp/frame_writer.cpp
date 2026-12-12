#include <jni.h>
#include <android/log.h>
#include <algorithm>
#include <cmath>
#include <mutex>
#include <cstdint>

namespace {
constexpr int kWidth = 1920;
constexpr int kHeight = 1080;
constexpr int kGridWidth = 128;
constexpr int kGridHeight = 72;
constexpr int kTile = 15;
constexpr int kCells = kGridWidth * kGridHeight;
constexpr int kTilePixels = kTile * kTile;

int8_t g_patterns[16][kTilePixels];
std::once_flag g_patterns_once;

void prepare_patterns_once() {
    double cosine[kTile], sine[kTile];
    for (int i = 0; i < kTile; ++i) {
        const double angle = 2.0 * M_PI * (i + 0.5) / kTile;
        cosine[i] = std::cos(angle);
        sine[i] = std::sin(angle);
    }
    const double phase_cos[4] = {1.0, 0.0, -1.0, 0.0};
    const double phase_sin[4] = {0.0, 1.0, 0.0, -1.0};
    for (int px = 0; px < 4; ++px) {
        for (int py = 0; py < 4; ++py) {
            const int pattern_index = px * 4 + py;
            for (int y = 0; y < kTile; ++y) {
                const double vertical = cosine[y] * phase_cos[py]
                        - sine[y] * phase_sin[py];
                for (int x = 0; x < kTile; ++x) {
                    const double horizontal = cosine[x] * phase_cos[px]
                            - sine[x] * phase_sin[px];
                    const double value = 11.0 * (horizontal + vertical);
                    // Match java.lang.Math.round, including negative half values.
                    g_patterns[pattern_index][y * kTile + x] =
                            static_cast<int8_t>(std::floor(value + 0.5));
                }
            }
        }
    }
}

void prepare_patterns() {
    std::call_once(g_patterns_once, prepare_patterns_once);
}

inline int gray(int value) {
    return value ^ (value >> 1);
}

inline int phase_x(int cell) {
    uint32_t value = static_cast<uint32_t>(cell) * 0x045D9F3Bu + 0x27100001u;
    value ^= value >> 16;
    return static_cast<int>((value >> 30) & 3u);
}

inline int phase_y(int cell) {
    uint32_t value = static_cast<uint32_t>(cell) * 0x119DE1F3u + 0x6A09E667u;
    value ^= value >> 13;
    return static_cast<int>((value >> 28) & 3u);
}

inline uint8_t clamp_byte(int value) {
    return static_cast<uint8_t>(value < 0 ? 0 : (value > 255 ? 255 : value));
}

void copy_plane(uint8_t* dst, int position, int row_stride, int pixel_stride,
                const jbyte* src, int width, int height) {
    if (pixel_stride == 1) {
        for (int y = 0; y < height; ++y) {
            std::copy(src + y * width, src + (y + 1) * width,
                      dst + position + y * row_stride);
        }
    } else {
        for (int y = 0; y < height; ++y) {
            uint8_t* out = dst + position + y * row_stride;
            const jbyte* in = src + y * width;
            for (int x = 0; x < width; ++x) {
                out[x * pixel_stride] = static_cast<uint8_t>(in[x]);
            }
        }
    }
}

void throw_io(JNIEnv* env, const char* message) {
    jclass cls = env->FindClass("java/io/IOException");
    if (cls != nullptr) env->ThrowNew(cls, message);
}
} // namespace

extern "C" JNIEXPORT void JNICALL
Java_de_zettelmuseum_bin2vid_NativeFrameWriter_nativeWrite(
        JNIEnv* env, jclass,
        jobject y_buffer, jint y_position, jint y_row_stride, jint y_pixel_stride,
        jobject u_buffer, jint u_position, jint u_row_stride, jint u_pixel_stride,
        jobject v_buffer, jint v_position, jint v_row_stride, jint v_pixel_stride,
        jbyteArray base_y_array, jbyteArray remainder_array,
        jbyteArray base_u_array, jbyteArray base_v_array, jintArray symbols_array) {
    auto* y = static_cast<uint8_t*>(env->GetDirectBufferAddress(y_buffer));
    auto* u = static_cast<uint8_t*>(env->GetDirectBufferAddress(u_buffer));
    auto* v = static_cast<uint8_t*>(env->GetDirectBufferAddress(v_buffer));
    if (y == nullptr || u == nullptr || v == nullptr) {
        throw_io(env, "YUV-Puffer sind nicht direkt adressierbar.");
        return;
    }
    if (y_pixel_stride < 1 || u_pixel_stride < 1 || v_pixel_stride < 1
            || y_row_stride < kWidth || u_row_stride < (kWidth / 2)
            || v_row_stride < (kWidth / 2)) {
        throw_io(env, "Ungültige YUV-Zeilen- oder Pixelabstände.");
        return;
    }

    prepare_patterns();
    jbyte* base_y = static_cast<jbyte*>(env->GetPrimitiveArrayCritical(base_y_array, nullptr));
    jbyte* remainder = static_cast<jbyte*>(env->GetPrimitiveArrayCritical(remainder_array, nullptr));
    jbyte* base_u = static_cast<jbyte*>(env->GetPrimitiveArrayCritical(base_u_array, nullptr));
    jbyte* base_v = static_cast<jbyte*>(env->GetPrimitiveArrayCritical(base_v_array, nullptr));
    jint* symbols = static_cast<jint*>(env->GetPrimitiveArrayCritical(symbols_array, nullptr));
    if (base_y == nullptr || remainder == nullptr || base_u == nullptr
            || base_v == nullptr || symbols == nullptr) {
        if (symbols) env->ReleasePrimitiveArrayCritical(symbols_array, symbols, JNI_ABORT);
        if (base_v) env->ReleasePrimitiveArrayCritical(base_v_array, base_v, JNI_ABORT);
        if (base_u) env->ReleasePrimitiveArrayCritical(base_u_array, base_u, JNI_ABORT);
        if (remainder) env->ReleasePrimitiveArrayCritical(remainder_array, remainder, JNI_ABORT);
        if (base_y) env->ReleasePrimitiveArrayCritical(base_y_array, base_y, JNI_ABORT);
        throw_io(env, "Nicht genügend Speicher für die native Bildkodierung.");
        return;
    }

    for (int cell = 0; cell < kCells; ++cell) {
        const uint32_t symbol = static_cast<uint32_t>(symbols[cell]) & 15u;
        const int px = (gray(static_cast<int>(symbol & 3u)) + phase_x(cell)) & 3;
        const int py = (gray(static_cast<int>((symbol >> 2) & 3u)) + phase_y(cell)) & 3;
        const int8_t* pattern = g_patterns[px * 4 + py];
        const int tile_x = (cell % kGridWidth) * kTile;
        const int tile_y = (cell / kGridWidth) * kTile;

        for (int row = 0; row < kTile; ++row) {
            const int source_offset = (tile_y + row) * kWidth + tile_x;
            uint8_t* out = y + y_position + (tile_y + row) * y_row_stride
                    + tile_x * y_pixel_stride;
            const jbyte* in_y = base_y + source_offset;
            const jbyte* in_rem = remainder + source_offset;
            const int8_t* pat = pattern + row * kTile;
            if (y_pixel_stride == 1) {
                for (int col = 0; col < kTile; ++col) {
                    const int rem = static_cast<uint8_t>(in_rem[col]);
                    const int value = static_cast<uint8_t>(in_y[col])
                            + ((rem + 220 * static_cast<int>(pat[col])) >> 8);
                    out[col] = clamp_byte(value);
                }
            } else {
                for (int col = 0; col < kTile; ++col) {
                    const int rem = static_cast<uint8_t>(in_rem[col]);
                    const int value = static_cast<uint8_t>(in_y[col])
                            + ((rem + 220 * static_cast<int>(pat[col])) >> 8);
                    out[col * y_pixel_stride] = clamp_byte(value);
                }
            }
        }
    }

    copy_plane(u, u_position, u_row_stride, u_pixel_stride, base_u, kWidth / 2, kHeight / 2);
    copy_plane(v, v_position, v_row_stride, v_pixel_stride, base_v, kWidth / 2, kHeight / 2);

    env->ReleasePrimitiveArrayCritical(symbols_array, symbols, JNI_ABORT);
    env->ReleasePrimitiveArrayCritical(base_v_array, base_v, JNI_ABORT);
    env->ReleasePrimitiveArrayCritical(base_u_array, base_u, JNI_ABORT);
    env->ReleasePrimitiveArrayCritical(remainder_array, remainder, JNI_ABORT);
    env->ReleasePrimitiveArrayCritical(base_y_array, base_y, JNI_ABORT);
}
