# Bin2Vid

Offline Android app that stores a binary file inside an H.264 MP4. A user-entered quote is displayed over a seeded, full-frame artwork. The binary data is carried openly by luminance patterns across the complete image; this is not encryption or steganography.

## Format v4

- 1920 × 1080 H.264 at 24 fps.
- 160 × 90 carrier cells, each 12 × 12 pixels. All 14,400 cells carry four luminance-phase bits; the visible quote is not a reserved blank region.
- 25 interleaved Reed–Solomon RS(255,223) codewords per frame, with 32 parity bytes per codeword.
- 113-byte header repeated five times. It stores frame sequence, file lengths, CRCs, artwork seed and quote (up to 72 UTF-8 bytes).
- 5,575 bytes of binary payload per frame; nominal payload rate is **133,800 bytes/s** at 24 fps. This is format capacity, not a guarantee of throughput after every possible transcode.
- Each video has a distinct seeded artwork and quote. The decoder recovers the header first, recreates the reference artwork, then samples the full frame.
- This format intentionally does not promise backward compatibility with earlier prototypes.

## Native processing

The carrier writer/reader, frame packet construction, CRC handling and Reed–Solomon encoder/decoder are implemented in shared C++ code. Android calls the same native code through JNI; the Linux workflow compiles and tests those same headers without an emulator. FFmpeg now performs Android H.264 video encoding and decoding; raw YUV420 frames are streamed to its stdin and decoded luma frames are streamed back from stdout. Java still prepares the quote artwork and orchestrates file/stream handling; the remaining Android drawing code is a candidate for the next native migration step.

The static ARM64 FFmpeg binary from the existing FFMpegHelper build is bundled in the APK and can be launched from the app-private native library directory through `FfmpegRunner`. The bundled FFmpeg binary is the statically linked ARM64 executable from the FFMpegHelper project, verified in CI against its pinned archive hash.

## Verified Linux tests

GitHub Actions runs headless tests for:
- Native carrier writer/reader exact roundtrip across all 14,400 cells.
- RS(255,223) correction in 100 test rounds with up to 16 random byte errors per codeword.
- Full native packet encode/decode, damaged header copies and partial frames.
- Full binary → video → binary reconstruction of 133,800 random bytes after H.264 encoding from planar YUV420P, downscaling to 1280 × 720, CRF 22 recompression and upscaling for luma decode.

The 720p CRF 22 result is a reproducible test configuration, not proof of robustness against every social platform. Cropping, rotation, frame loss, interpolation, denoising and more aggressive recompression still need separate tests.

## Privacy and integrity

The quote and artwork are visible metadata, not encryption. CRCs detect accidental corruption but do not authenticate the content or sender. Encrypt confidential input separately before encoding. The decoder must reject incomplete or CRC-mismatched output rather than silently writing corrupted data.

## Build

The workflow caches the Android SDK, NDK, CMake and Gradle; the pinned static FFmpeg archive is vendored in binary chunks in the repository. It builds an ARM64 debug APK and compiles the instrumentation-test APK headlessly, without starting an emulator. The target device is ARM64 Android.
