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


## First carrier prototype: 8-PSK × 8-PSK

The exploratory script `tools/v5_carrier_probe.py` now tests two orthogonal one-cycle luma carriers per 15x15 cell. Each carrier has eight phase states, giving six raw bits per cell (9,216 cells = 6,912 raw bytes/frame, or 165,888 raw bytes/s at 24 fps).

A practical frame budget can reserve roughly 376 cells for distributed synchronization and metadata, then use 26 RS(255,223) codewords. Four 6-bit cells pack exactly into three bytes, so each codeword occupies 340 cells. The resulting theoretical application payload is 26 × 223 = 5,798 bytes/frame, or 139,152 bytes/s at 24 fps, before any additional whole-file framing overhead. This is a capacity estimate, not a measured result.

The carrier probe deliberately starts without FEC so it can report raw 6-bit symbol error rates after image/video transforms. It tests H.264 at 1080p, H.264 at 720p, frame-rate conversion, a JPEG round trip, and VP9 when available. It is not yet a full v5 codec: the quote/artwork generator, pilot design, RS interleaver, packet header, native decoder and app integration remain to be implemented.

**Critical acceptance condition:** an 8-phase decision has only 45 degrees between adjacent states. If real platform transcodes cause too many phase errors, this candidate must be rejected or its modulation redesigned. Do not infer robust payload throughput from the theoretical 139 KB/s budget alone.


## Measurement: windowed 8-PSK candidate (2026-12-12)

The matched-filter probe completed successfully on GitHub Actions. At 18-level carrier amplitude, one 1080p frame produced these uncoded symbol-error counts:

| Transform | Symbol errors / 9,216 |
|---|---:|
| JPEG quality setting 5 | 2 |
| H.264 1080p, 2 Mbit/s | 0 |
| VP9 1080p, 2 Mbit/s | 16 |
| H.264 720p, 900 kbit/s | 167 |
| H.264 720p, 900 kbit/s, 30 fps conversion | 1,018 |

This is a useful diagnostic but **not a successful v5 robustness result**. In particular, the 720p+frame-rate conversion profile is far beyond what the proposed RS budget can correct. The carrier also remains visibly patterned in the grayscale test image; no quote or finished artwork is included yet. A follow-up amplitude-24 run is being used to test whether a stronger signal materially improves the downscaled profile without unacceptable clipping or visual contrast.

The test currently uses a known reference image for sampling. A real decoder must recover synchronization and reference/background estimates from the video itself; this probe does not establish that capability. Its nominal 165,888 raw bytes/s is only an uncoded modulation ceiling, not usable throughput.


## Measurement: carrier amplitude 24 (2026-12-12)

The amplitude-24 run completed successfully. The uncoded errors in its single sampled frame were:

| Transform | Symbol errors / 9,216 |
|---|---:|
| JPEG | 0 |
| H.264 1080p, 2 Mbit/s | 0 |
| VP9 1080p, 2 Mbit/s | 0 |
| H.264 720p, 900 kbit/s | 36 |
| H.264 720p, 900 kbit/s, 30 fps output | 372 |

This is a clear improvement over amplitude 18 (167 and 1,018 errors in the two 720p profiles), but it does not yet establish the required robustness. The 30-fps test is currently a single static frame, so it tests resampling/encoding rather than temporal frame synchronization. The probe also has the original reference image available to the decoder, no packet framing, no FEC, no lost-frame recovery and no blind synchronization.

Visual inspection of `carrier-master.png` confirms that the current per-cell carrier is plainly visible as a regular dotted texture. That fails the visual requirement. Amplitude 24 also increases luma modulation and may reduce headroom on other backgrounds. It is not suitable to merge into the app.

**Decision:** keep this as a measurement harness only. Do not treat 139 KB/s as achieved throughput. The next candidate needs a carrier whose energy is spread across larger spatial regions (with distributed pilot/reference recovery), and a genuinely multi-frame test clip with seeded palettes, quote overlay, dropped frames and independent decode. Until then, the current 8-PSK-per-cell design is not accepted.


## Visual stress gallery: seeded artwork and quote overlay (2026-12-12)

Added `tools/v5_artwork_gallery.py` and a CI artifact containing four different palettes/compositions and large two-line quotes. The existing amplitude-24 carrier was applied over the entire RGB artwork, including the quote region.

**Visual result: failed.** The 15x15-cell carrier remains plainly visible as a regular dotted matrix across both artwork and lettering. Richer backgrounds do not camouflage it. This confirms that simply decorating the background is not a solution; the carrier itself must change.

Gallery artifact: GitHub Actions run 10, artifact `bin2vid-v5-carrier-probe` (3-day retention). The images are diagnostic samples, not app output.

**Next direction:** stop using independently decoded 15x15 spatial cells. Investigate a non-grid global transform / spread-spectrum carrier with spatially distributed synchronization, and measure its rate/error trade-off before any app integration. The decoder must not depend on a separately supplied clean reference image. No throughput claim is made from this gallery.


## Blind DCT-QIM first local measurements (2026-12-12)

The first CI attempt exposed a literal escaped newline in the probe source; this syntax error was corrected. I then ran the same DCT-QIM implementation locally with FFmpeg (1920x1080, 4x4 blocks, one bit/block, coefficient (2,1)).

At quantization step 24:
- pristine decode: 0 errors
- H.264 1080p 2 Mbit/s: 63,436 / 129,600 bit errors (48.95%)
- H.264 720p 900 kbit/s followed by upscaling: 64,577 / 129,600 (49.83%)
- VP9 1080p 2 Mbit/s: 8,648 / 129,600 (6.67%)

A local step-size sweep showed:
- step 48: H.264 1080p 0 errors; VP9 0 errors; H.264 720p still 64,461 errors (49.74%).
- step 64: H.264 1080p 0; VP9 0; H.264 720p 61,007 (47.07%).
- step 80: H.264 1080p 36; VP9 0; H.264 720p 61,207 (47.22%).

The near-50% 720p result is a catastrophic loss of the 4x4 block lattice after non-integer spatial rescaling, not a small FEC problem. Increasing quantization strength does not fix that. The 48-step result also implies stronger visible coefficient distortion and is not accepted as an aesthetic solution.

**Decision:** reject this 4x4 block-DCT design as the main carrier. It demonstrates that a blind transform-domain carrier is possible at native resolution, but fails the required 720p resilience. A viable design must be scale-tolerant (multi-scale synchronization/carrier, larger spatial support, or resampling-aware detection) and must be visually evaluated before further capacity optimization. The nominal 388,800 B/s is raw uncoded capacity only and is not achieved application throughput.


## Blind 8x8 DCT-QIM measurements (2026-12-12)

The next CI run completed successfully with a blind 8x8 block-DCT carrier, two QIM bits per block in coefficients (2,1) and (1,2). There are 32,400 blocks per frame, giving a theoretical raw ceiling of 194,400 bytes/s at 24 fps before FEC, framing and synchronization.

Measured bit errors for one seeded synthetic grayscale frame:

| QIM step | Pristine | H.264 1080p 2 Mbit/s | H.264 720p 900 kbit/s | VP9 1080p 2 Mbit/s |
|---|---:|---:|---:|---:|
| 24 | 0 | 29,695 (45.83%) | 32,237 (49.75%) | 80 (0.12%) |
| 36 | 0 | 1,546 (2.39%) | 32,236 (49.75%) | 0 |
| 48 | 0 | 3,956 (6.10%) | 29,375 (45.33%) | 0 |

The 8x8 image is visibly smoother than the rejected 4x4 and 15x15-cell carriers; the sample does not show a strong regular dot grid. However, the candidate **fails** H.264 at 1080p except for a non-monotonic narrow parameter result, and fails H.264 720p at approximately random-bit level for every tested step. VP9 1080p is promising at steps 36 and 48, but a single codec profile is insufficient.

The 720p result is not a small correction problem: approximately half the bits are wrong, so ordinary FEC cannot rescue the stream. The current detector assumes the original 8x8 block lattice remains aligned after scaling. A 1920-to-1280 resize maps an 8-pixel block to 5.333 pixels, so the decoder's fixed 8x8 transform no longer measures the same coefficient basis. This is a synchronization/scale-estimation failure as well as a codec robustness issue.

**Decision:** do not integrate this candidate. Next experiment should explicitly estimate spatial scale and lattice phase from distributed pilots, or use a carrier whose detector is inherently scale-tolerant. No payload throughput has been demonstrated. The 194,400 bytes/s figure is raw theoretical capacity only.

 
## Scale-aware 24x24 macro-tile DCT probe (2026-12-12)

The next CI run completed successfully. The experiment encodes 16 QIM bits in each 24x24 source tile. For the 1280x720 profile, the decoder uses the corresponding 16x16 output tiles and upsamples each tile to 24x24 before coefficient detection. This removes the simple global 8x8 lattice mismatch, but it does not restore the lost coefficient energy or eliminate codec distortion.

| QIM step | H.264 1080p 2 Mbit/s | H.264 720p 900 kbit/s | VP9 1080p 2 Mbit/s |
|---|---:|---:|---:|
| 24 | 19.93% | 42.94% | 2.81% |
| 36 | 9.53% | 35.42% | 0.028% |
| 48 | 3.42% | 29.24% | 0.0017% |

Pristine decode had zero errors for all three steps. Nevertheless, every H.264 result is unusable, and even the 720p scale-aware decoder remains far from a recoverable error rate. This demonstrates that aligning macro-tile boundaries is not enough: H.264 quantization and 4:2:0 processing destroy or shift the individual coefficient parity information.

**Decision:** reject this 24x24 multi-coefficient DCT-QIM design as well. The 172,800 bytes/s figure is a raw theoretical ceiling, not usable throughput. No FEC can reasonably rescue error rates in the 29–43% range.

The current family of independent local-block QIM methods has now failed the H.264 acceptance profiles. The next direction should stop treating each local coefficient as an independent bit. Investigate robust global or overlapping spread-spectrum symbols, with pilot-assisted scale/rotation/phase estimation and a detector that correlates over larger areas. Before optimizing raw rate, prove a low uncoded error rate across actual multi-frame transcodes. 


## Overlapping 48px DCT-QIM probe (2026-12-12)

The CI run completed, but this experiment is **invalid at its own pristine baseline** and is rejected. It uses 48x48 patches at 24px stride (50% overlap), 16 bits per patch, for a nominal raw ceiling of 166,848 bytes/s. However, the encoder blends independently modified patch deltas with a Hann window, while the decoder performs independent unweighted DCT measurements on the resulting overlapping image. The patch constraints interfere with one another.

| QIM step | Pristine BER | H.264 1080p 2 Mbit/s | H.264 720p 900 kbit/s | VP9 1080p 2 Mbit/s |
|---|---:|---:|---:|---:|
| 24 | 48.21% | 49.13% | 49.96% | 48.94% |
| 36 | 48.10% | 49.06% | 50.05% | 48.64% |
| 48 | 48.12% | 48.81% | 49.76% | 48.56% |

Because the pristine decoder already fails at approximately random-guess level, these transcode numbers say nothing meaningful about codec robustness. The nominal 166,848 bytes/s is only a count of attempted raw bits and is not usable capacity.

**Decision:** do not tune the QIM step or add FEC to this implementation. The overlap-add encoder and independent patch decoder are mathematically inconsistent. A future overlapping design would need a jointly optimized embedding objective and a matched analysis/synthesis pair, then must pass a zero-error pristine golden-vector test before any codec test is considered. This probe is retained only as a failed experiment.

The next experiments must enforce a strict staged gate: (1) pristine exact decode, (2) controlled geometric transforms, (3) codec transcodes, (4) FEC and file round-trip. No expensive transcode sweep should run if stage 1 fails.


## Global Fourier QIM probe (2026-12-12)

A whole-frame Fourier-domain QIM experiment was added. It embeds one bit into each selected real Fourier coefficient while updating its conjugate partner, so the inverse transform remains real and the coefficient constraints do not overlap. The decoder uses only the received frame; no clean reference image is supplied. The probe uses 60,000 coefficient pairs (180,000 raw bytes/s at 24 fps), with three quantization steps.

All three pristine images decoded with zero bit errors. However, the codec results failed decisively:

| Step | H.264 1080p 2 Mbit/s | H.264 720p 900 kbit/s | VP9 1080p 2 Mbit/s |
|---:|---:|---:|---:|
| 12,000 | 49.76% | 50.03% | 49.80% |
| 18,000 | 49.66% | 50.03% | 47.63% |
| 24,000 | 49.36% | 50.04% | 29.70% |

These error rates are at or near random and are not recoverable by a practical FEC scheme. The candidate is rejected. Its 180,000 bytes/s is raw theoretical capacity only and does not approach the 100,000 bytes/s recovered-payload requirement. The test did prove pristine mathematical round-trip, but not codec survival. The next design must explicitly account for codec quantization and resampling, and must still reserve enough margin to deliver at least 100,000 application bytes/s after FEC and framing.


## 12px low-frequency tile carrier + end-to-end RS recovery (2026-12-12)

The corrected 12x12 tile carrier uses four low-frequency signed cosine projections per tile. At 1920x1080 this gives 14,400 tiles x 4 bits = 57,600 raw bits/frame, or 172,800 raw bytes/s at 24 fps.

A first end-to-end payload test now passes. It uses 28 independently decodable RS(255,223) codewords per frame (32 parity bytes/codeword), byte-interleaved before modulation. Each frame carries 6,244 payload bytes and 7,140 RS-coded bytes, leaving 480 carrier bits unused. The resulting theoretical application payload rate is **149,856 bytes/s before headers and other protocol overhead**.

Amplitude 52, single-frame transcode measurements:

| Profile | Raw bit errors | Max erroneous bytes in any RS word | RS words decoded | Payload SHA-256 |
|---|---:|---:|---:|---|
| Pristine | 0 | 0 | 28/28 | exact match |
| H.264 1080p, 2 Mbit/s | 1 | 1 | 28/28 | exact match |
| H.264 720p, 900 kbit/s | 157 | 10 | 28/28 | exact match |
| VP9 1080p, 2 Mbit/s | 0 | 0 | 28/28 | exact match |

All three transcoded profiles recovered the complete 6,244-byte payload and matched its SHA-256 exactly. This is the first measured result above the hard 100,000 recovered application bytes/s target, but only in a **single-frame synthetic test**. It is not yet a production acceptance result.

Important limitations still open:
- The source is a static artwork image encoded as a one-second video; this does not test changing data or changing artwork frame-to-frame.
- Only one seed/payload and one encode/transcode pass per profile were tested.
- No frame synchronization, robust header, packet loss recovery, or sustained multi-frame file framing is included in the measured payload rate.
- The current amplitude-52 image has a visible periodic carrier texture; final aesthetic integration with large quote typography and varied full-frame artwork remains unproven.
- The test profiles are local FFmpeg encodes, not actual YouTube/X/Twitter upload-and-download paths.

**Decision:** retain this as the first promising carrier/FEC prototype, but do not integrate into the Android app or label the 100,000 bytes/s requirement production-proven yet. Next gates: multi-frame moving-content encode/decode, repeated randomized payloads, frame loss/reordering tests, header and synchronization overhead, and visual quality review. The final measured recovered application throughput, after all overhead and FEC, must remain at least 100,000 bytes/s at 24 fps.



## Android integration status (2026-12-12)

The 12px low-frequency tile carrier is now implemented in the shared native production core used by both the Android JNI path and the Linux headless tests. The production carrier uses the same four cosine bases, 12x12 tile geometry, amplitude 52 and luma-difference sampler as the aesthetic carrier probe.

The Android packet format currently reserves 64 pilot cells and five copies of the 226-symbol header, then carries 25 RS(255,223) codewords per frame. That is 5,575 payload bytes/frame or **133,800 nominal payload bytes/s at 24 fps**, before any future framing/redundancy overhead. This is the app's current packet capacity; the separate 28-codeword/149,856-bytes/s probe does not include the production header layout and must not be reported as app throughput.

The Android app invokes a bundled static ARM64 FFmpeg executable through `FfmpegRunner`. `VideoPipeline` streams generated YUV420p frames to FFmpeg for H.264/MP4 encoding and streams decoded grayscale frames back from FFmpeg for native carrier sampling. The executable is packaged as `libffmpeg.so` solely to have Android extract it into the app-private native library directory; it is launched as a process and is not loaded as JNI.

Headless CI has passed the shared native carrier, Reed-Solomon and packet-codec tests, as well as native binary-video-binary recovery after H.264 720p CRF 22. The Android ARM64 APK build and 16 KiB LOAD-alignment verification also passed, and the `bin2vid-debug-apk` artifact was uploaded. The instrumentation round-trip test is built but is not executed by this emulator-free workflow; therefore direct execution on the Poco M5 remains unverified.

The new multi-frame probes now fail CI unless every frame's recovered payload matches exactly. They test changing payloads through H.264 1080p, H.264 720p and VP9, followed by higher-bitrate and aesthetic/quote-carrier profiles. These gates are still running; no production claim of 100,000 recovered bytes/s after social-platform recompression is made until the full multi-frame results pass. The local FFmpeg tests are not a substitute for YouTube/X/Twitter upload-and-download testing.


## Current native v5 prototype status (2026-12-12, supersedes earlier integration notes)

The Android artwork path is now native end-to-end. artwork_core.h renders the seeded gradient/glow/shape composition and rasterizes the large UTF-8 quote with stb_truetype; it also prepares the Y, remainder, U and V planes. NativeArtwork.java is only a JNI adapter. ArtFrameCodec.java is now a thin Android adapter for native artwork, native carrier writing and Android image interfaces; it no longer draws the composition or quote in Java.

The packed YUV base is passed as one byte array to the JNI frame writer. The native writer's JNI signatures now match the Java declarations, and the same packed layout is used for both raw FFmpeg frames and YUV_420_888 encoder images. The native artwork renderer constrains source luma to 60–195 to preserve headroom for the four signed carrier components.

A production carrier bug was fixed: the writer previously forced the absolute basis coefficient to a target, while the decoder correlates the difference between the observed frame and the reference artwork. It now writes the signed carrier delta directly relative to the reference. This makes the production writer and reader mathematically consistent on textured artwork.

Latest successful headless results on GitHub Actions:
- Native artwork is deterministic for the same quote/seed and changes when either the quote or seed changes.
- Artwork YUV planes have the expected dimensions; all 14,400 artwork-backed carrier cells round-trip exactly.
- Shared carrier writer/reader: 14,400/14,400 symbols exact.
- Reed–Solomon: 100 trials, each correcting 0–16 random byte errors per RS(255,223) codeword.
- Packet codec: 5,575 payload bytes/frame; correction through 16 byte errors per word.
- H.264 720p CRF 18 carrier test: 0 errors across 345,600 symbols.
- Full 24-frame binary → YUV video → H.264 720p CRF 22 → grayscale → binary round-trip: 133,800 bytes recovered, 133,800 bytes/s, 24/24 frames exact. This meets the 100,000 bytes/s minimum in this specific local FFmpeg profile.
- ARM64 debug APK built; APK zip alignment, extractNativeLibs, and all native ELF LOAD segments were checked for 16 KiB alignment. Artifact from this build: bin2vid-debug-apk, GitHub Actions run 49024190021, artifact ID 16637917384.

Still not established:
- Actual YouTube, X/Twitter or other social-platform upload/download recompression.
- Robustness across a broad multi-seed/multi-payload transcode matrix, frame-rate conversion, frame loss and cropping.
- Visual quality review across many quotes and seeds.
- Installation and execution on a physical Poco M5. The CI path is headless and does not use an emulator; the instrumentation APK is built but not run.

Do not describe the 133,800 bytes/s result as social-platform-proof or release-ready. It is an exact 24-frame local FFmpeg 720p CRF 22 result, not a platform upload/download result.
