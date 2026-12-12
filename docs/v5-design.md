# Bin2Vid v5 engineering plan

Status: prototype branch; design and acceptance criteria only. The v4 encoder/decoder is not yet replaced.

## Hard requirements

- Minimum recovered payload throughput: 100,000 bytes/s at 24 fps (at least 4,167 bytes/frame after all in-frame error correction).
- Preferred operating range: 150,000–250,000 recovered bytes/s, but only where measured recovery remains reliable.
- 1920x1080 master frames; 24 fps baseline.
- The complete image carries data, including the quote area. No reserved blank data panel.
- Every export gets a distinct generative composition, palette, texture and layout. The quote remains large and legible.
- ARM64 Android implementation; native hot paths are preferred.
- No v2/v3/v4 decoder compatibility requirement.

## What the current format tells us

The v4 raster is 128x72 = 9,216 cells. Each cell carries one 4-bit symbol. The 16 RS(255,223) codewords consume 8,160 cells, while the pilot and triplicated 113-byte header consume 742 cells. This leaves only 314 cells unused. The current payload is 3,568 bytes/frame, or 85,632 bytes/s at 24 fps.

Consequently, a simple increase in the number of RS words cannot reach the requested minimum. At least 19 v4-sized codewords would be needed for 4,167 payload bytes/frame, and those do not fit in the current grid. Increasing frame rate is not an acceptable substitute because common social-media transcodes change frame rate.

## v5 carrier investigation

The next prototype should compare two approaches rather than assume one is robust:

1. **Higher-order local carrier:** retain a spatially distributed luma carrier, but encode more than four reliably distinguishable states per cell. Candidate dimensions are orthogonal phase plus a separately estimated, normalized amplitude state. Amplitude states must be measured after codec round-trips; do not count them as capacity until they survive the test matrix.
2. **Smaller spatial cells / denser lattice:** increase the number of spatial symbols while retaining the current four-state-per-axis carrier. This is simpler to prototype, but smaller cells may be destroyed by 720p scaling and codec quantization. It is not accepted without transcode results.

Use luma as the primary robust channel. Chroma may be evaluated only as optional extra capacity; it must not be required for the baseline decode because 4:2:0 subsampling and chroma quantization are common.

The carrier should be designed against the *decoded* image, not just the encoder's source pixels. Use local differential/reference measurements, robust pilots distributed over the full frame, frame identity and spatial interleaving. The decoder must tolerate global brightness/contrast changes and modest color transforms.

## Error protection and framing

- Treat 100,000 bytes/s as recovered application payload, not raw symbols or pre-FEC bytes.
- Protect metadata independently and repeat it across spatially separated regions.
- Interleave codewords across the whole image so localized crop damage or block artifacts do not erase a complete codeword.
- Include per-frame integrity checks and whole-file integrity checks.
- Add controlled frame redundancy only after measuring the capacity/recovery trade-off; do not assume that adjacent frames survive independently.
- Frame sequence and synchronization must survive frame-rate conversion and dropped frames.

## Required transcode acceptance matrix

Every candidate must be encoded, transcoded, decoded, and compared byte-for-byte against the source. Record payload throughput, recovered frame ratio, file CRC, and failure reason.

1. Original MP4 (control).
2. H.264 re-encode at 1080p with medium and low bitrates.
3. 1080p to 720p H.264 downscale and re-encode.
4. 24 to 30 fps and 30 to 24 fps conversion.
5. VP9 and AV1 re-encodes where FFmpeg supports the encoders.
6. Combined 720p + low bitrate + frame-rate conversion.
7. Mild brightness, contrast, saturation and gamma changes.
8. Short damaged intervals and dropped frames.

The minimum throughput is accepted only on the stated transcode profiles, not merely on the original MP4. Report each profile separately; never hide a failing profile behind an average.

## Android performance constraints

- Keep MediaCodec/MediaExtractor for hardware video encode/decode.
- Avoid full-frame RGB conversion in the decoder. Sample directly from YUV_420_888 planes, respecting crop rect, row stride and pixel stride.
- Move the expensive carrier correlation and FEC decode into native ARM64 code after the algorithm is fixed and covered by host-side golden-vector tests.
- Keep the existing 16 KiB ELF LOAD alignment requirement for native libraries.
- Benchmark on a real Poco M5-class device before claiming usable encode/decode speed.

## Release gate

Do not call the format v5-ready and do not publish a claimed robust bitrate until:
- payload round-trip tests pass;
- all transcode profiles have machine-readable results;
- 100,000 recovered bytes/s is demonstrated on the agreed robustness profiles;
- the visual output is inspected across many independent seeds and quotes;
- Android native build, APK install, and on-device performance are verified.
