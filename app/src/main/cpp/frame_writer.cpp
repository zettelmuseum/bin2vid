#include <jni.h>
#include <android/bitmap.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>

namespace {
constexpr int kWidth = 1920;
constexpr int kHeight = 1080;
constexpr int kGridWidth = 160;
constexpr int kGridHeight = 90;
constexpr int kTile = 12;
constexpr int kCells = kGridWidth * kGridHeight;
constexpr float kAmplitude = 52.0f;
constexpr int kCarriers[4][2] = {{0, 1}, {1, 0}, {1, 1}, {0, 2}};
float g_basis[4][kTile][kTile];

void prepare_basis() {
    for (int k = 0; k < 4; ++k) {
        const int u = kCarriers[k][0];
        const int v = kCarriers[k][1];
        double norm = 0.0;
        for (int y = 0; y < kTile; ++y) {
            for (int x = 0; x < kTile; ++x) {
                const double value = std::cos(3.14159265358979323846
                        * (x + 0.5) * u / kTile)
                        * std::cos(3.14159265358979323846
                        * (y + 0.5) * v / kTile);
                g_basis[k][y][x] = static_cast<float>(value);
                norm += value * value;
            }
        }
        const float scale = static_cast<float>(1.0 / std::sqrt(norm));
        for (int y = 0; y < kTile; ++y)
            for (int x = 0; x < kTile; ++x) g_basis[k][y][x] *= scale;
    }
}

inline uint8_t clamp_byte(int value) {
    return static_cast<uint8_t>(value < 0 ? 0 : (value > 255 ? 255 : value));
}

void copy_plane(uint8_t* dst, int position, int row_stride, int pixel_stride,
                const jbyte* src, int width, int height) {
    if (pixel_stride == 1) {
        for (int y = 0; y < height; ++y)
            std::copy(src + y * width, src + (y + 1) * width,
                      dst + position + y * row_stride);
    } else {
        for (int y = 0; y < height; ++y) {
            uint8_t* out = dst + position + y * row_stride;
            const jbyte* in = src + y * width;
            for (int x = 0; x < width; ++x)
                out[x * pixel_stride] = static_cast<uint8_t>(in[x]);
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

    prepare_basis();
    for (int tile_y = 0; tile_y < kGridHeight; ++tile_y) {
        for (int tile_x = 0; tile_x < kGridWidth; ++tile_x) {
            const int cell = tile_y * kGridWidth + tile_x;
            const uint32_t symbol = static_cast<uint32_t>(symbols[cell]) & 15u;
            float current[4] = {0, 0, 0, 0};
            const int origin_x = tile_x * kTile;
            const int origin_y = tile_y * kTile;
            for (int row = 0; row < kTile; ++row) {
                const jbyte* src = base_y + (origin_y + row) * kWidth + origin_x;
                for (int col = 0; col < kTile; ++col) {
                    const float value = static_cast<uint8_t>(src[col]);
                    for (int k = 0; k < 4; ++k)
                        current[k] += value * g_basis[k][row][col];
                }
            }
            float target[4];
            for (int k = 0; k < 4; ++k)
                target[k] = (symbol & (1u << k)) ? kAmplitude : -kAmplitude;

            for (int row = 0; row < kTile; ++row) {
                const int pixel_y = origin_y + row;
                const jbyte* src = base_y + pixel_y * kWidth + origin_x;
                uint8_t* dst = y + y_position + pixel_y * y_row_stride
                        + origin_x * y_pixel_stride;
                for (int col = 0; col < kTile; ++col) {
                    float value = static_cast<uint8_t>(src[col]);
                    for (int k = 0; k < 4; ++k)
                        value += (target[k] - current[k]) * g_basis[k][row][col];
                    dst[col * y_pixel_stride] = clamp_byte(static_cast<int>(std::lround(value)));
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


extern "C" JNIEXPORT jintArray JNICALL
Java_de_zettelmuseum_bin2vid_NativeFrameReader_nativeSample(
        JNIEnv* env, jclass, jobject bitmap, jintArray reference_array, jint cell_limit) {
    if (bitmap == nullptr || reference_array == nullptr
            || cell_limit < 1 || cell_limit > kCells) {
        throw_io(env, "Ungültige Eingabe für die native Bilddekodierung.");
        return nullptr;
    }

    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS
            || info.width != kWidth || info.height != kHeight
            || info.format != ANDROID_BITMAP_FORMAT_RGBA_8888
            || info.stride < static_cast<uint32_t>(kWidth * 4)) {
        throw_io(env, "Das dekodierte Bild muss 1920x1080 ARGB_8888 sein.");
        return nullptr;
    }

    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS
            || pixels == nullptr) {
        throw_io(env, "Das Videobild konnte nicht für die native Dekodierung geöffnet werden.");
        return nullptr;
    }

    jint* reference = env->GetIntArrayElements(reference_array, nullptr);
    if (reference == nullptr) {
        AndroidBitmap_unlockPixels(env, bitmap);
        throw_io(env, "Nicht genügend Speicher für die native Bilddekodierung.");
        return nullptr;
    }
    if (env->GetArrayLength(reference_array) != kWidth * kHeight) {
        env->ReleaseIntArrayElements(reference_array, reference, JNI_ABORT);
        AndroidBitmap_unlockPixels(env, bitmap);
        throw_io(env, "Ungültige Referenzbildgröße.");
        return nullptr;
    }

    prepare_basis();
    auto* observed = static_cast<const uint8_t*>(pixels);
    const int observed_stride = static_cast<int>(info.stride);
    jint decoded[kCells] = {};
    for (int cell = 0; cell < cell_limit; ++cell) {
        const int origin_x = (cell % kGridWidth) * kTile;
        const int origin_y = (cell / kGridWidth) * kTile;
        float correlations[4] = {0, 0, 0, 0};
        for (int row = 0; row < kTile; ++row) {
            const int offset = (origin_y + row) * observed_stride + origin_x * 4;
            for (int col = 0; col < kTile; ++col) {
                uint32_t actual;
                std::memcpy(&actual, observed + offset + col * 4, sizeof(actual));
                const int reference_index = (origin_y + row) * kWidth + origin_x + col;
                const uint32_t expected = static_cast<uint32_t>(reference[reference_index]);
                // AndroidBitmap RGBA_8888 bytes are R,G,B,A in memory on little-endian ARM.
                // Bitmap.getPixels() references are Java ARGB ints, so channel order differs.
                const int actual_y = (77 * (actual & 255)
                        + 150 * ((actual >> 8) & 255)
                        + 29 * ((actual >> 16) & 255)) >> 8;
                const int expected_y = (77 * ((expected >> 16) & 255)
                        + 150 * ((expected >> 8) & 255) + 29 * (expected & 255)) >> 8;
                const float delta = static_cast<float>(actual_y - expected_y);
                for (int k = 0; k < 4; ++k)
                    correlations[k] += delta * g_basis[k][row][col];
            }
        }
        int symbol = 0;
        for (int k = 0; k < 4; ++k)
            if (correlations[k] > 0.0f) symbol |= 1 << k;
        decoded[cell] = symbol;
    }

    AndroidBitmap_unlockPixels(env, bitmap);
    env->ReleaseIntArrayElements(reference_array, reference, JNI_ABORT);
    jintArray result = env->NewIntArray(kCells);
    if (result == nullptr) return nullptr;
    env->SetIntArrayRegion(result, 0, kCells, decoded);
    return result;
}
