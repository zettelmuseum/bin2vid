# Bin2Vid

Offline Android app that stores a binary file inside an H.264 MP4 and reconstructs it from the video. A user-entered quote is displayed in large lettering at the centre of the artwork.

## Format v4

- 1920 × 1080 H.264 at 24 fps.
- The full 128 × 72 grid of 15-pixel patches carries data. The quote does not reserve or blank out any area.
- Each patch carries four bits through two orthogonal luminance-phase components. The carrier is written over the quote glyphs as well as the background.
- 16 Reed–Solomon RS(255,223) codewords per frame (32 parity bytes per codeword), spatially interleaved.
- 113-byte header repeated three times. It stores frame metadata, the quote (up to 72 UTF-8 bytes), and a random artwork seed. Header checksum and file CRCs are included.
- 3,568 bytes of packed file data per video frame. At 24 fps, nominal throughput is 85,632 bytes/s (about 83.6 KiB/s) before optional DEFLATE savings.
- Each output video gets a different deterministic random-art seed. The decoder reads the repeated header from a small invariant bootstrap area, then reconstructs the exact seeded artwork and quote before decoding the full frame.
- The decoder continues to support earlier v2 and v3 videos.

## Encoding performance

The quote artwork and YUV planes are prepared once per video, not once per frame. The per-frame pixel loop is implemented in an ARM64 native C++ library (JNI), compiled with -O3 and ARM NEON-capable toolchain settings. It writes the luma carrier and chroma planes directly into MediaCodec's direct YUV buffers; no Java ByteBuffer.put() call is made per pixel. Reed–Solomon packet construction and Android MediaCodec orchestration remain in Java. This removes the main Java-side pixel-loop bottleneck. Actual frame time still depends on the phone and must be measured on-device.

The v4 format omits the duplicate data frame. This trades the ability to replace a completely dropped frame with its duplicate for a larger data payload per encoded frame. Reed–Solomon still corrects up to 16 erroneous bytes in each codeword. The nominal payload rate is about 88% higher than the earlier v2 configuration. Actual wall-clock encoding speed depends on the phone's hardware encoder and must still be measured on-device.

## Recompression limits

The design uses luminance rather than chroma to reduce damage from 4:2:0 video encoding. Phase spread over 15 × 15 pixel patches and Reed–Solomon parity provide resilience against errors within a frame. The quote is included in the reference image used by the decoder, and data modulation is applied over the letters.

This is not a guarantee against arbitrary editing. Resizing, cropping, rotation, aspect-ratio changes, strong filtering, aggressive denoising, frame interpolation, dropped frames or very low output bitrates can exceed the correction budget. Always run a decode test on the recompressed MP4 before relying on it. If the file CRC does not match, the app refuses to write a partial or silently corrupted output.

## Privacy and visual limits

The quote is an ordinary visible overlay. The random artwork and quote do not encrypt the embedded bytes or guarantee resistance to steganalysis. Encrypt confidential input separately before encoding. CRCs detect accidental corruption but do not authenticate the content or its sender.

## Build

GitHub Actions runs JVM tests and builds a debug APK on pushes and pull requests. The app uses Android MediaCodec/MediaMuxer and ZXing's Reed–Solomon implementation. No native libraries, Termux, internet access or broad storage permissions are required.
