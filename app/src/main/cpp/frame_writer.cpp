#include <jni.h>
#include <android/bitmap.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <string>
#include <stdexcept>
#include <vector>
#include "artwork_core.h"
#include "carrier_core.h"
#include "packet_codec.h"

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
std::string from_java_string(JNIEnv* env, jstring value) {
    if (value == nullptr) return {};
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) return {};
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}
jintArray render_reference(JNIEnv* env, const std::string& quote,
                           jint seed, const std::string& font_path) {
    try {
        const auto pixels = bin2vid::render_artwork(
                quote, static_cast<uint32_t>(seed), font_path);
        if (pixels.size() != static_cast<size_t>(kWidth) * kHeight) {
            throw_io(env, "Native artwork renderer returned invalid dimensions.");
            return nullptr;
        }
        jintArray result = env->NewIntArray(kWidth * kHeight);
        if (result == nullptr) return nullptr;
        env->SetIntArrayRegion(result, 0, kWidth * kHeight,
                reinterpret_cast<const jint*>(pixels.data()));
        return result;
    } catch (const std::exception& error) {
        throw_io(env, error.what());
        return nullptr;
    }
}
} // namespace

extern "C" JNIEXPORT jbyteArray JNICALL
Java_de_zettelmuseum_bin2vid_NativeArtwork_nativePrepareBase(
        JNIEnv* env, jclass, jstring quote_string, jint seed, jstring font_string) {
    const std::string quote = from_java_string(env, quote_string);
    const std::string font_path = from_java_string(env, font_string);
    try {
        const auto pixels = bin2vid::render_artwork(
                quote, static_cast<uint32_t>(seed), font_path);
        std::vector<uint8_t> y, remainder, u, v;
        bin2vid::artwork_to_yuv(pixels, y, remainder, u, v);
        const jsize packed_size = static_cast<jsize>(
                y.size() + remainder.size() + u.size() + v.size());
        jbyteArray result = env->NewByteArray(packed_size);
        if (result == nullptr) return nullptr;
        jsize offset = 0;
        env->SetByteArrayRegion(result, offset, static_cast<jsize>(y.size()),
                reinterpret_cast<const jbyte*>(y.data()));
        offset += static_cast<jsize>(y.size());
        env->SetByteArrayRegion(result, offset, static_cast<jsize>(remainder.size()),
                reinterpret_cast<const jbyte*>(remainder.data()));
        offset += static_cast<jsize>(remainder.size());
        env->SetByteArrayRegion(result, offset, static_cast<jsize>(u.size()),
                reinterpret_cast<const jbyte*>(u.data()));
        offset += static_cast<jsize>(u.size());
        env->SetByteArrayRegion(result, offset, static_cast<jsize>(v.size()),
                reinterpret_cast<const jbyte*>(v.data()));
        return result;
    } catch (const std::exception& error) {
        throw_io(env, error.what());
        return nullptr;
    }
}
extern "C" JNIEXPORT jintArray JNICALL
Java_de_zettelmuseum_bin2vid_NativeArtwork_nativeRenderReference(
        JNIEnv* env, jclass, jstring quote_string, jint seed, jstring font_string) {
    return render_reference(env, from_java_string(env, quote_string),
            seed, from_java_string(env, font_string));
}
extern "C" JNIEXPORT jintArray JNICALL
Java_de_zettelmuseum_bin2vid_NativeArtwork_nativeRenderBootstrap(
        JNIEnv* env, jclass, jstring font_string) {
    return render_reference(env, std::string(), 0, from_java_string(env, font_string));
}

extern "C" JNIEXPORT void JNICALL
Java_de_zettelmuseum_bin2vid_NativeFrameWriter_nativeWrite(
        JNIEnv* env, jclass,
        jobject y_buffer, jint y_position, jint y_row_stride, jint y_pixel_stride,
        jobject u_buffer, jint u_position, jint u_row_stride, jint u_pixel_stride,
        jobject v_buffer, jint v_position, jint v_row_stride, jint v_pixel_stride,
        jbyteArray packed_base_array, jintArray symbols_array) {
    constexpr int y_size = kWidth * kHeight;
    constexpr int chroma_size = (kWidth / 2) * (kHeight / 2);
    constexpr int packed_size = y_size * 2 + chroma_size * 2;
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
    if (packed_base_array == nullptr || symbols_array == nullptr
            || env->GetArrayLength(packed_base_array) != packed_size
            || env->GetArrayLength(symbols_array) != kCells) {
        throw_io(env, "Ungültige Dimensionen für die native YUV-Basis.");
        return;
    }
    jbyte* packed = static_cast<jbyte*>(
            env->GetPrimitiveArrayCritical(packed_base_array, nullptr));
    jint* symbols = static_cast<jint*>(
            env->GetPrimitiveArrayCritical(symbols_array, nullptr));
    if (packed == nullptr || symbols == nullptr) {
        if (symbols) env->ReleasePrimitiveArrayCritical(symbols_array, symbols, JNI_ABORT);
        if (packed) env->ReleasePrimitiveArrayCritical(packed_base_array, packed, JNI_ABORT);
        throw_io(env, "Nicht genügend Speicher für die native Bildkodierung.");
        return;
    }
    const jbyte* base_y = packed;
    const jbyte* base_u = packed + y_size * 2;
    const jbyte* base_v = base_u + chroma_size;
    write_luma(y + y_position, y_row_stride, y_pixel_stride,
            reinterpret_cast<const uint8_t*>(base_y),
            reinterpret_cast<const int32_t*>(symbols));
    copy_plane(u, u_position, u_row_stride, u_pixel_stride,
            base_u, kWidth / 2, kHeight / 2);
    copy_plane(v, v_position, v_row_stride, v_pixel_stride,
            base_v, kWidth / 2, kHeight / 2);
    env->ReleasePrimitiveArrayCritical(symbols_array, symbols, JNI_ABORT);
    env->ReleasePrimitiveArrayCritical(packed_base_array, packed, JNI_ABORT);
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
        throw_io(env, "Das dekodierte Bild muss 1280x720 ARGB_8888 sein.");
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
            observed_luma[row * kWidth + col] = bin2vid::artwork_gray709(
                    static_cast<int>(actual & 255),
                    static_cast<int>((actual >> 8) & 255),
                    static_cast<int>((actual >> 16) & 255));
            reference_luma[row * kWidth + col] = bin2vid::artwork_gray709(
                    static_cast<int>((expected >> 16) & 255),
                    static_cast<int>((expected >> 8) & 255),
                    static_cast<int>(expected & 255));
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


extern "C" JNIEXPORT jintArray JNICALL
Java_de_zettelmuseum_bin2vid_NativeFrameReader_nativeSampleBootstrap(
        JNIEnv* env, jclass, jobject bitmap) {
    if (bitmap == nullptr) {
        throw_io(env, "Kein Bild für den Bootstrap-Decoder.");
        return nullptr;
    }
    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS
            || info.width != kWidth || info.height != kHeight
            || info.format != ANDROID_BITMAP_FORMAT_RGBA_8888
            || info.stride < static_cast<uint32_t>(kWidth * 4)) {
        throw_io(env, "Das Bootstrap-Bild muss 1280x720 ARGB_8888 sein.");
        return nullptr;
    }
    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS
            || pixels == nullptr) {
        throw_io(env, "Das Bootstrap-Bild konnte nicht geöffnet werden.");
        return nullptr;
    }
    auto* observed = static_cast<const uint8_t*>(pixels);
    std::vector<uint8_t> luma(static_cast<size_t>(kWidth) * kHeight);
    for (int row = 0; row < kHeight; ++row) {
        const uint8_t* src = observed + row * info.stride;
        for (int col = 0; col < kWidth; ++col) {
            uint32_t actual;
            std::memcpy(&actual, src + col * 4, sizeof(actual));
            luma[row * kWidth + col] = bin2vid::artwork_gray709(
                    static_cast<int>(actual & 255),
                    static_cast<int>((actual >> 8) & 255),
                    static_cast<int>((actual >> 16) & 255));
        }
    }
    const auto decoded = bin2vid::sample_luma_blind(luma.data(), kWidth, kCells);
    AndroidBitmap_unlockPixels(env, bitmap);
    jintArray result = env->NewIntArray(kCells);
    if (result == nullptr) return nullptr;
    env->SetIntArrayRegion(result, 0, kCells,
            reinterpret_cast<const jint*>(decoded.data()));
    return result;
}

extern "C" JNIEXPORT jintArray JNICALL
Java_de_zettelmuseum_bin2vid_NativeFramePacketCodec_nativeEncodeFrame(
        JNIEnv* env, jclass, jint sequence, jint total_frames,
        jint original_length, jint packed_length, jboolean compressed,
        jint file_crc, jbyteArray packed_array, jint payload_offset,
        jint payload_length, jint visual_seed, jbyteArray quote_array) {
    if (packed_array == nullptr || quote_array == nullptr
            || payload_offset < 0 || payload_length < 0
            || original_length < 0 || packed_length < 0
            || sequence < 0 || total_frames < 1 || sequence >= total_frames) {
        throw_io(env, "Ungültige Eingabe für den nativen Frame-Encoder.");
        return nullptr;
    }
    const jsize packed_size = env->GetArrayLength(packed_array);
    const jsize quote_size = env->GetArrayLength(quote_array);
    if (payload_offset > packed_size || payload_length > packed_size - payload_offset
            || payload_length > bin2vid::kPacketPayloadBytes
            || quote_size > bin2vid::kPacketMaxQuoteBytes) {
        throw_io(env, "Frame-Nutzdaten oder Zitat überschreiten die native Kapazität.");
        return nullptr;
    }

    std::vector<uint8_t> packed(static_cast<size_t>(packed_size));
    std::vector<uint8_t> quote(static_cast<size_t>(quote_size));
    if (packed_size > 0)
        env->GetByteArrayRegion(packed_array, 0, packed_size,
                reinterpret_cast<jbyte*>(packed.data()));
    if (quote_size > 0)
        env->GetByteArrayRegion(quote_array, 0, quote_size,
                reinterpret_cast<jbyte*>(quote.data()));
    if (env->ExceptionCheck()) return nullptr;

    try {
        bin2vid::PacketHeader header;
        header.sequence = sequence;
        header.total_frames = total_frames;
        header.original_length = original_length;
        header.packed_length = packed_length;
        header.compressed = compressed == JNI_TRUE;
        header.file_crc = static_cast<uint32_t>(file_crc);
        header.visual_seed = static_cast<uint32_t>(visual_seed);
        header.quote.assign(reinterpret_cast<const char*>(quote.data()), quote.size());
        const auto symbols = bin2vid::encode_packet_frame(header, packed,
                static_cast<size_t>(payload_offset), static_cast<size_t>(payload_length));
        jintArray result = env->NewIntArray(bin2vid::kPacketCells);
        if (result == nullptr) return nullptr;
        env->SetIntArrayRegion(result, 0, bin2vid::kPacketCells,
                reinterpret_cast<const jint*>(symbols.data()));
        return result;
    } catch (const std::exception& error) {
        throw_io(env, error.what());
        return nullptr;
    }
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_de_zettelmuseum_bin2vid_NativeFramePacketCodec_nativeDecodePayload(
        JNIEnv* env, jclass, jintArray symbols_array, jfloatArray confidence_array) {
    if (symbols_array == nullptr
            || env->GetArrayLength(symbols_array) != bin2vid::kPacketCells) {
        throw_io(env, "Ungültige Bildsymbol-Anzahl für den nativen Frame-Decoder.");
        return nullptr;
    }
    std::array<int32_t, bin2vid::kPacketCells> symbols{};
    env->GetIntArrayRegion(symbols_array, 0, bin2vid::kPacketCells,
            reinterpret_cast<jint*>(symbols.data()));
    if (env->ExceptionCheck()) return nullptr;

    jfloat* confidence = nullptr;
    if (confidence_array != nullptr) {
        if (env->GetArrayLength(confidence_array)
                != kCells * bin2vid::kBitsPerCell) {
            throw_io(env, "Ungültige Confidence-Dimensionen für den nativen Frame-Decoder.");
            return nullptr;
        }
        confidence = env->GetFloatArrayElements(confidence_array, nullptr);
        if (confidence == nullptr) return nullptr;
    }
    try {
        const auto decoded = bin2vid::decode_packet_frame(symbols, confidence);
        if (confidence != nullptr)
            env->ReleaseFloatArrayElements(confidence_array, confidence, JNI_ABORT);
        jbyteArray result = env->NewByteArray(static_cast<jsize>(decoded.payload.size()));
        if (result == nullptr) return nullptr;
        if (!decoded.payload.empty()) {
            env->SetByteArrayRegion(result, 0,
                    static_cast<jsize>(decoded.payload.size()),
                    reinterpret_cast<const jbyte*>(decoded.payload.data()));
        }
        return result;
    } catch (const std::exception& error) {
        if (confidence != nullptr)
            env->ReleaseFloatArrayElements(confidence_array, confidence, JNI_ABORT);
        throw_io(env, error.what());
        return nullptr;
    }
}


extern "C" JNIEXPORT void JNICALL
Java_de_zettelmuseum_bin2vid_NativeFrameWriter_nativeWriteRaw(
        JNIEnv* env, jclass, jbyteArray yuv_array,
        jbyteArray packed_base_array, jintArray symbols_array) {
    constexpr int y_size = kWidth * kHeight;
    constexpr int chroma_size = (kWidth / 2) * (kHeight / 2);
    constexpr int packed_size = y_size * 2 + chroma_size * 2;
    if (yuv_array == nullptr || packed_base_array == nullptr || symbols_array == nullptr
            || env->GetArrayLength(yuv_array) != y_size + 2 * chroma_size
            || env->GetArrayLength(packed_base_array) != packed_size
            || env->GetArrayLength(symbols_array) != kCells) {
        throw_io(env, "Ungültige Dimensionen für den rohen YUV420-Frame.");
        return;
    }
    jbyte* output = env->GetByteArrayElements(yuv_array, nullptr);
    jbyte* packed = env->GetByteArrayElements(packed_base_array, nullptr);
    jint* symbols = env->GetIntArrayElements(symbols_array, nullptr);
    if (output == nullptr || packed == nullptr || symbols == nullptr) {
        if (symbols) env->ReleaseIntArrayElements(symbols_array, symbols, JNI_ABORT);
        if (packed) env->ReleaseByteArrayElements(packed_base_array, packed, JNI_ABORT);
        if (output) env->ReleaseByteArrayElements(yuv_array, output, JNI_ABORT);
        throw_io(env, "Nicht genügend Speicher für den rohen YUV420-Frame.");
        return;
    }
    const jbyte* base_y = packed;
    const jbyte* base_u = packed + y_size * 2;
    const jbyte* base_v = base_u + chroma_size;
    write_luma(reinterpret_cast<uint8_t*>(output), kWidth, 1,
            reinterpret_cast<const uint8_t*>(base_y),
            reinterpret_cast<const int32_t*>(symbols));
    std::memcpy(output + y_size, base_u, chroma_size);
    std::memcpy(output + y_size + chroma_size, base_v, chroma_size);
    env->ReleaseIntArrayElements(symbols_array, symbols, JNI_ABORT);
    env->ReleaseByteArrayElements(packed_base_array, packed, JNI_ABORT);
    env->ReleaseByteArrayElements(yuv_array, output, 0);
}

extern "C" JNIEXPORT jintArray JNICALL
Java_de_zettelmuseum_bin2vid_NativeFrameReader_nativeSampleGray(
        JNIEnv* env, jclass, jbyteArray gray_array,
        jintArray reference_array, jint cell_limit, jfloatArray confidence_array) {
    constexpr int pixel_count = kWidth * kHeight;
    if (gray_array == nullptr || reference_array == nullptr
            || env->GetArrayLength(gray_array) != pixel_count
            || env->GetArrayLength(reference_array) != pixel_count
            || confidence_array == nullptr
            || env->GetArrayLength(confidence_array) != kCells * bin2vid::kBitsPerCell
            || cell_limit < 1 || cell_limit > kCells) {
        throw_io(env, "Ungültige Graustufen-Dimensionen für den nativen Frame-Decoder.");
        return nullptr;
    }
    jbyte* gray = env->GetByteArrayElements(gray_array, nullptr);
    jint* reference = env->GetIntArrayElements(reference_array, nullptr);
    jfloat* confidence = env->GetFloatArrayElements(confidence_array, nullptr);
    if (gray == nullptr || reference == nullptr || confidence == nullptr) {
        if (confidence) env->ReleaseFloatArrayElements(confidence_array, confidence, JNI_ABORT);
        if (reference) env->ReleaseIntArrayElements(reference_array, reference, JNI_ABORT);
        if (gray) env->ReleaseByteArrayElements(gray_array, gray, JNI_ABORT);
        throw_io(env, "Nicht genügend Speicher für den nativen Graustufen-Decoder.");
        return nullptr;
    }
    std::vector<uint8_t> reference_luma(pixel_count);
    for (int i = 0; i < pixel_count; ++i) {
        const uint32_t argb = static_cast<uint32_t>(reference[i]);
        // FFmpeg's yuv420p -> gray conversion expands limited-range Y
        // back to full-range grayscale. Match nativeSample/nativeSampleRgb.
        reference_luma[i] = bin2vid::artwork_gray709(
                static_cast<int>((argb >> 16) & 255),
                static_cast<int>((argb >> 8) & 255),
                static_cast<int>(argb & 255));
    }
    const auto decoded = sample_luma(
            reinterpret_cast<const uint8_t*>(gray), kWidth,
            reference_luma.data(), kWidth, cell_limit, confidence);
    env->ReleaseFloatArrayElements(confidence_array, confidence, 0);
    env->ReleaseIntArrayElements(reference_array, reference, JNI_ABORT);
    env->ReleaseByteArrayElements(gray_array, gray, JNI_ABORT);
    jintArray result = env->NewIntArray(kCells);
    if (result == nullptr) return nullptr;
    env->SetIntArrayRegion(result, 0, kCells,
            reinterpret_cast<const jint*>(decoded.data()));
    return result;
}

extern "C" JNIEXPORT jintArray JNICALL
Java_de_zettelmuseum_bin2vid_NativeFrameReader_nativeSampleBootstrapGray(
        JNIEnv* env, jclass, jbyteArray gray_array) {
    constexpr int pixel_count = kWidth * kHeight;
    if (gray_array == nullptr || env->GetArrayLength(gray_array) != pixel_count) {
        throw_io(env, "Ungültige Graustufen-Dimensionen für den Bootstrap-Decoder.");
        return nullptr;
    }
    jbyte* gray = env->GetByteArrayElements(gray_array, nullptr);
    if (gray == nullptr) {
        throw_io(env, "Nicht genügend Speicher für den Bootstrap-Decoder.");
        return nullptr;
    }
    const auto decoded = bin2vid::sample_luma_blind(
            reinterpret_cast<const uint8_t*>(gray), kWidth, kCells);
    env->ReleaseByteArrayElements(gray_array, gray, JNI_ABORT);
    jintArray result = env->NewIntArray(kCells);
    if (result == nullptr) return nullptr;
    env->SetIntArrayRegion(result, 0, kCells,
            reinterpret_cast<const jint*>(decoded.data()));
    return result;
}

extern "C" JNIEXPORT jintArray JNICALL
Java_de_zettelmuseum_bin2vid_NativeFrameReader_nativeSampleRgb(
        JNIEnv* env, jclass, jbyteArray rgb_array,
        jintArray reference_array, jint cell_limit) {
    constexpr int pixel_count = kWidth * kHeight;
    if (rgb_array == nullptr || reference_array == nullptr
            || env->GetArrayLength(rgb_array) != pixel_count * 3
            || env->GetArrayLength(reference_array) != pixel_count
            || cell_limit < 1 || cell_limit > kCells) {
        throw_io(env, "Ungültige RGB24-Dimensionen für den nativen Frame-Decoder.");
        return nullptr;
    }
    jbyte* rgb = env->GetByteArrayElements(rgb_array, nullptr);
    jint* reference = env->GetIntArrayElements(reference_array, nullptr);
    if (rgb == nullptr || reference == nullptr) {
        if (reference) env->ReleaseIntArrayElements(reference_array, reference, JNI_ABORT);
        if (rgb) env->ReleaseByteArrayElements(rgb_array, rgb, JNI_ABORT);
        throw_io(env, "Nicht genügend Speicher für den nativen RGB24-Decoder.");
        return nullptr;
    }
    std::vector<uint8_t> observed_luma(pixel_count);
    std::vector<uint8_t> reference_luma(pixel_count);
    for (int i = 0; i < pixel_count; ++i) {
        const int red = static_cast<uint8_t>(rgb[i * 3]);
        const int green = static_cast<uint8_t>(rgb[i * 3 + 1]);
        const int blue = static_cast<uint8_t>(rgb[i * 3 + 2]);
        const uint32_t argb = static_cast<uint32_t>(reference[i]);
        observed_luma[i] = bin2vid::artwork_gray709(red, green, blue);
        reference_luma[i] = bin2vid::artwork_gray709(
                static_cast<int>((argb >> 16) & 255),
                static_cast<int>((argb >> 8) & 255),
                static_cast<int>(argb & 255));
    }
    const auto decoded = sample_luma(observed_luma.data(), kWidth,
            reference_luma.data(), kWidth, cell_limit);
    env->ReleaseIntArrayElements(reference_array, reference, JNI_ABORT);
    env->ReleaseByteArrayElements(rgb_array, rgb, JNI_ABORT);
    jintArray result = env->NewIntArray(kCells);
    if (result == nullptr) return nullptr;
    env->SetIntArrayRegion(result, 0, kCells,
            reinterpret_cast<const jint*>(decoded.data()));
    return result;
}
