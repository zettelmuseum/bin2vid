# Bin2Vid

Offline Android app that stores a binary file inside an H.264 MP4 and reconstructs it from the video. The video also displays a user-entered quote in a separate footer.

## Current format (v3)

- 1920 × 1080 H.264 at 24 fps.
- The upper 960 pixels carry the frame data in a 128 × 64 array of 15-pixel patches. The lower 120 pixels are reserved for the quote.
- Each patch carries four bits through two orthogonal luminance-phase components.
- 15 Reed–Solomon RS(255,223) codewords per frame (32 parity bytes per codeword), spatially interleaved.
- 36-byte frame header repeated three times; frame and file CRCs.
- 3,345 bytes of packed file data per video frame. With one data frame per 1/24 second, nominal throughput is 80,280 bytes/s (about 78.4 KiB/s) before optional DEFLATE savings.
- The footer quote is rendered as two centered lines when needed. It never overlaps the cells used by the v3 data packet.
- The decoder continues to support earlier v2 videos that do not contain the quote footer.

## Encoding performance

The encoder now prepares the quote artwork and its YUV representation once. Each data frame is written directly into the MediaCodec YUV input image. The previous pipeline created an RGB bitmap and converted the full frame to YUV twice for every packet, even though the second image was identical. Phase-delta patterns are also precomputed instead of recalculating trigonometric functions for every pixel.

The v3 format no longer duplicates every complete data frame. This increases nominal payload throughput from about 45,492 bytes/s in v2 to 80,280 bytes/s in v3 (about 76% more). The trade-off is that an entirely lost video frame cannot be recovered from a duplicate; Reed–Solomon still corrects up to 16 erroneous bytes in each codeword. The actual wall-clock encode speed depends on the phone's MediaCodec implementation and has not yet been benchmarked on-device.

## Recompression limits

The design uses luminance rather than chroma to reduce damage from 4:2:0 video encoding. Phase spread over 15 × 15 pixel patches and Reed–Solomon parity provide resilience against errors within a frame.

This is not a guarantee against arbitrary editing. Resizing, cropping, rotation, aspect-ratio changes, strong filtering, aggressive denoising, frame interpolation, dropped frames or very low output bitrates can exceed the correction budget. Always run a decode test on the recompressed MP4 before relying on it. If the file CRC does not match, the app refuses to write a partial or silently corrupted output.

## Privacy and visual limits

The quote is an ordinary visible overlay; it does not encrypt the embedded bytes or guarantee resistance to steganalysis. The embedded bytes are not encrypted; encrypt confidential input separately before encoding. CRCs detect accidental corruption but do not authenticate the content or its sender.

## Build

GitHub Actions runs JVM tests and builds a debug APK on pushes and pull requests. The app uses Android MediaCodec/MediaMuxer and ZXing's Reed–Solomon implementation. No native libraries, Termux, internet access or broad storage permissions are required.
