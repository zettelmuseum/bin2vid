#include <jni.h>
#include <android/bitmap.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <vector>
#include "carrier_core.h"
#include "reed_solomon.h"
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


extern "C" JNIEXPORT jbyteArray JNICALL
Java_de_zettelmuseum_bin2vid_NativeFramePacketCodec_nativeEncodeWords(
        JNIEnv* env, jclass, jbyteArray payload_array, jint words_per_frame) {
    constexpr int kDataBytes = 223;
    constexpr int kParityBytes = 32;
    constexpr int kCodewordBytes = kDataBytes + kParityBytes;
    if (payload_array == nullptr || words_per_frame < 1 || words_per_frame > 26) {
        throw_io(env, "Ungültige Eingabe für die native Reed-Solomon-Kodierung.");
        return nullptr;
    }
    const jsize payload_length = env->GetArrayLength(payload_array);
    if (payload_length > words_per_frame * kDataBytes) {
        throw_io(env, "Reed-Solomon-Nutzdaten überschreiten die Frame-Kapazität.");
        return nullptr;
    }
    jbyte* payload = env->GetByteArrayElements(payload_array, nullptr);
    if (payload == nullptr) {
        throw_io(env, "Nicht genügend Speicher für Reed-Solomon-Kodierung.");
        return nullptr;
    }
    std::vector<uint8_t> encoded;
    encoded.reserve(words_per_frame * kCodewordBytes);
    try {
        for (int word = 0; word < words_per_frame; ++word) {
            std::vector<uint8_t> data(kDataBytes, 0);
            const int start = word * kDataBytes;
            for (int i = 0; i < kDataBytes && start + i < payload_length; ++i)
                data[i] = static_cast<uint8_t>(payload[start + i]);
            const auto codeword = bin2vid::ReedSolomon256::encode(data, kParityBytes);
            encoded.insert(encoded.end(), codeword.begin(), codeword.end());
        }
    } catch (const std::exception& error) {
        env->ReleaseByteArrayElements(payload_array, payload, JNI_ABORT);
        throw_io(env, error.what());
        return nullptr;
    }
    env->ReleaseByteArrayElements(payload_array, payload, JNI_ABORT);
    jbyteArray result = env->NewByteArray(static_cast<jsize>(encoded.size()));
    if (result == nullptr) return nullptr;
    env->SetByteArrayRegion(result, 0, static_cast<jsize>(encoded.size()),
            reinterpret_cast<const jbyte*>(encoded.data()));
    return result;
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_de_zettelmuseum_bin2vid_NativeFramePacketCodec_nativeDecodeWords(
        JNIEnv* env, jclass, jintArray symbols_array, jint words_per_frame,
        jint data_start, jint payload_length) {
    constexpr int kDataBytes = 223;
    constexpr int kParityBytes = 32;
    constexpr int kCodewordBytes = kDataBytes + kParityBytes;
    constexpr int kCodewordSymbols = kCodewordBytes * 2;
    if (symbols_array == nullptr || words_per_frame < 1 || words_per_frame > 26
            || data_start < 0 || payload_length < 0
            || payload_length > words_per_frame * kDataBytes
            || data_start + words_per_frame * kCodewordSymbols > kCells) {
        throw_io(env, "Ungültige Eingabe für die native Reed-Solomon-Dekodierung.");
        return nullptr;
    }
    if (env->GetArrayLength(symbols_array) != kCells) {
        throw_io(env, "Ungültige Anzahl von Bildsymbolen.");
        return nullptr;
    }
    jint* symbols = env->GetIntArrayElements(symbols_array, nullptr);
    if (symbols == nullptr) {
        throw_io(env, "Nicht genügend Speicher für Reed-Solomon-Dekodierung.");
        return nullptr;
    }
    std::vector<uint8_t> payload;
    payload.reserve(words_per_frame * kDataBytes);
    try {
        for (int word = 0; word < words_per_frame; ++word) {
            std::vector<uint8_t> codeword(kCodewordBytes, 0);
            for (int nibble = 0; nibble < kCodewordSymbols; ++nibble) {
                const int value = symbols[data_start + nibble * words_per_frame + word] & 0x0F;
                const int byte_index = nibble / 2;
                if ((nibble & 1) == 0) codeword[byte_index] = static_cast<uint8_t>(value << 4);
                else codeword[byte_index] |= static_cast<uint8_t>(value);
            }
            bin2vid::ReedSolomon256::decode(codeword, kParityBytes);
            payload.insert(payload.end(), codeword.begin(), codeword.begin() + kDataBytes);
        }
    } catch (const std::exception& error) {
        env->ReleaseIntArrayElements(symbols_array, symbols, JNI_ABORT);
        throw_io(env, error.what());
        return nullptr;
    }
    env->ReleaseIntArrayElements(symbols_array, symbols, JNI_ABORT);
    payload.resize(payload_length);
    jbyteArray result = env->NewByteArray(payload_length);
    if (result == nullptr) return nullptr;
    if (payload_length > 0) {
        env->SetByteArrayRegion(result, 0, payload_length,
                reinterpret_cast<const jbyte*>(payload.data()));
    }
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
        JNIEnv* env, jclass, jintArray symbols_array) {
    if (symbols_array == nullptr
            || env->GetArrayLength(symbols_array) != bin2vid::kPacketCells) {
        throw_io(env, "Ungültige Bildsymbol-Anzahl für den nativen Frame-Decoder.");
        return nullptr;
    }
    std::array<int32_t, bin2vid::kPacketCells> symbols{};
    env->GetIntArrayRegion(symbols_array, 0, bin2vid::kPacketCells,
            reinterpret_cast<jint*>(symbols.data()));
    if (env->ExceptionCheck()) return nullptr;
    try {
        const auto decoded = bin2vid::decode_packet_frame(symbols);
        jbyteArray result = env->NewByteArray(static_cast<jsize>(decoded.payload.size()));
        if (result == nullptr) return nullptr;
        if (!decoded.payload.empty()) {
            env->SetByteArrayRegion(result, 0,
                    static_cast<jsize>(decoded.payload.size()),
                    reinterpret_cast<const jbyte*>(decoded.payload.data()));
        }
        return result;
    } catch (const std::exception& error) {
        throw_io(env, error.what());
        return nullptr;
    }
}
