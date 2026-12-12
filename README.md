# Bin2Vid

Offline Android app that turns a binary file into an abstract-art MP4 and reconstructs it from the MP4.

## Current format

- 960 × 540 H.264 video, 24 fps, no audio.
- 48 × 27 colour-cell grid. Each cell represents a four-bit symbol.
- Two interleaved Reed–Solomon RS(255,223) codewords per frame (32 parity bytes per codeword).
- 446 bytes of packed file data per unique frame, repeated twice to tolerate ordinary frame-rate conversion and isolated dropped frames.
- Frame/header/file CRCs, plus optional DEFLATE compression when it actually saves space.
- Each frame calibrates its 16-colour palette from a known reference strip, making decoding less sensitive to ordinary colour shifts.

The video is deliberately a colourful geometric composition rather than a readable barcode. All work happens locally; the app asks the user to choose input and output documents through Android's Storage Access Framework.

## Important limits

No pixel-based scheme can promise recovery after arbitrary video processing. The format is designed to tolerate ordinary H.264 re-encoding, bitrate changes, moderate scaling and small colour shifts. Cropping, rotation, aspect-ratio changes, strong filters, frame-rate conversion that removes both copies of a frame, or very low-quality encoding can destroy data. Keep the entire picture and do not trim the video. Always test a recompressed copy before relying on it.

The error-correction layer corrects up to 16 erroneous bytes in each RS codeword. It does not repair missing whole frames; duplicate frames are used for that case. The decoder verifies every recovered frame and the final file CRC, and refuses to silently output a corrupted file.

## Build

GitHub Actions builds a debug APK and runs JVM tests on pushes and pull requests. The app uses Android's built-in MediaCodec/MediaMuxer APIs and ZXing's small Reed–Solomon implementation; no native libraries, network access, or runtime permissions are required.

## Capacity

The nominal payload is 446 bytes per unique frame (before compression). With two identical copies at 24 fps, that is about 5.2 KiB/s of source data, or about 5.2 MB per 1,000 seconds. Actual MP4 size depends heavily on the encoder and the visual complexity of the generated frames. This is a deliberate capacity/reliability trade-off: much higher payload density would require smaller visual cells or more finely separated colours, both of which are more fragile after re-encoding.
