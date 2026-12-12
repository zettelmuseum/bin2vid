#include <jni.h>
#include <android/bitmap.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <vector>
#include "carrier_core.h"

using bin2vid::kWidth;
using bin2vid::kHeight;
using bin2vid::kCells;
using bin2vid::kGridWidth;
using bin2vid::kTile;
using bin2vid::write_luma;
using bin2vid::sample_luma;

namespace {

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

    write_luma(y + y_position, y_row_stride, y_pixel_stride,
            reinterpret_cast<const uint8_t*>(base_y),
            reinterpret_cast<const int32_t*>(symbols));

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

    auto* observed = static_cast<const uint8_t*>(pixels);
    const int observed_stride = static_cast<int>(info.stride);
    const jsize pixel_count = kWidth * kHeight;
    std::vector<uint8_t> observed_luma(pixel_count);
    std::vector<uint8_t> reference_luma(pixel_count);
    for (int row = 0; row < kHeight; ++row) {
        const uint8_t* src = observed + row * observed_stride;
        for (int col = 0; col < kWidth; ++col) {
            uint32_t actual;
            std::memcpy(&actual, src + col * 4, sizeof(actual));
            const uint32_t expected = static_cast<uint32_t>(
                    reference[row * kWidth + col]);
            observed_luma[row * kWidth + col] = static_cast<uint8_t>(
                    (77 * (actual & 255) + 150 * ((actual >> 8) & 255)
                    + 29 * ((actual >> 16) & 255)) >> 8);
            reference_luma[row * kWidth + col] = static_cast<uint8_t>(
                    (77 * ((expected >> 16) & 255)
                    + 150 * ((expected >> 8) & 255)
                    + 29 * (expected & 255)) >> 8);
        }
    }
    const auto decoded = sample_luma(observed_luma.data(), kWidth,
            reference_luma.data(), kWidth, cell_limit);
    jint decoded_array[kCells] = {};
    for (int i = 0; i < kCells; ++i) decoded_array[i] = decoded[i];

    AndroidBitmap_unlockPixels(env, bitmap);
    env->ReleaseIntArrayElements(reference_array, reference, JNI_ABORT);
    jintArray result = env->NewIntArray(kCells);
    if (result == nullptr) return nullptr;
    env->SetIntArrayRegion(result, 0, kCells, decoded_array);
    return result;
}
