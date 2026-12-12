# Bin2Vid

Offline Android app that stores a binary file inside a full-HD abstract-art MP4 and reconstructs it from the video.

## Format v2

- 1920 × 1080 H.264 at 24 fps.
- Continuous procedural abstract artwork: broad colour gradients, soft organic shapes and flowing strokes. No visible cell borders, barcode, QR pattern or data labels are drawn.
- A 120 × 67 array of 16-pixel image patches; each patch carries four bits through two orthogonal luminance-phase components. The phases are superimposed as a fine, low-amplitude texture on the generated artwork.
- 15 Reed–Solomon RS(255,223) codewords per frame (32 parity bytes per codeword), interleaved spatially.
- 36-byte frame header repeated three times; frame and file CRCs.
- 3,345 bytes of packed file data per unique frame, with each frame stored twice at 24 fps. Nominal throughput is about 40 KiB/s before optional DEFLATE savings.
- The decoder recreates the artwork reference and correlates each patch against its two phase carriers. It does not depend on a visible colour palette or hard grid lines.

The app works offline and uses Android's Storage Access Framework for input and output. It includes no network permission.

## Recompression limits

The design uses luminance rather than chroma to reduce damage from 4:2:0 video encoding. Phase spread over 15 × 15 pixel patches, repeated frames, interleaving and Reed–Solomon parity provide resilience against ordinary H.264 re-encoding and some isolated frame loss.

This is not a guarantee against arbitrary editing. Resizing, cropping, rotation, aspect-ratio changes, strong filtering, aggressive denoising, frame interpolation or very low output bitrates can exceed the correction budget. Always run a decode test on the recompressed MP4 before relying on it. If the file CRC does not match, the app refuses to write a partial or silently corrupted output.

## Privacy and visual limits

The artwork is visual camouflage, not encryption or a guarantee against steganalysis. The embedded bytes are not encrypted; encrypt confidential input separately before encoding. CRCs detect accidental corruption but do not authenticate the content or its sender.

## Build

GitHub Actions runs JVM tests and builds a debug APK on pushes and pull requests. The app uses Android MediaCodec/MediaMuxer and ZXing's Reed–Solomon implementation. No native libraries, Termux, internet access or broad storage permissions are required.

## Capacity and size

Nominal input throughput is about 3,345 bytes × 12 unique frames/second = 40,140 bytes/second (about 39.2 KiB/s) before DEFLATE. The video itself is encoded at a 6 Mbit/s target bitrate; actual MP4 size depends on the device encoder and scene complexity. This intentionally favours a recovery margin over maximum density. A 1 MiB source therefore takes roughly 27 seconds of video before compression savings.
