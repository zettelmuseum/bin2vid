# Bin2Vid v5 research: robust high-rate video data channels

Date: 2026-12-12

## Non-negotiable acceptance criterion

The decoder must recover at least 100,000 application bytes per second from the transcoded video, after framing, synchronization, interleaving, and all error-correction overhead. A raw carrier rate or a one-frame success is not sufficient. The target transformations include H.264/HEVC/VP9 recompression and common platform resizing; any claimed support must be measured end-to-end.

## Findings from relevant literature

1. **Fan, Zhang & Zhao (2022), “Robust video steganography for social media sharing based on principal component analysis”**  
   https://doi.org/10.1186/s13635-022-00130-z  
   The method selects robust blocks with PCA, sends side information for locating them, combines luminance and chrominance carriers, and uses BCH coding. The paper explicitly distinguishes robust spatial/transform-domain embedding from compressed-domain syntax hiding: motion vectors, prediction modes, and quantized codec coefficients are altered unpredictably by platform transcoding. Their reported complete-message success after YouTube transcoding is 67% (Vimeo 100%); this is a useful baseline, not a sufficient guarantee. Their embedding-capacity experiment measures post-BCH payload rate, which is the correct kind of metric.

2. **Yang et al. (2024), “An adaptive video watermarking robust to social platform transcoding and hybrid attacks”**  
   https://doi.org/10.1016/j.sigpro.2024.109588  
   The key transferable idea is to model both intra-frame and inter-frame distortion drift jointly with texture features, then adapt quantization strength. It adds multiple synchronization anchors to survive cropping and temporal edits. This directly addresses the current prototype's failure mode: assuming that a per-frame carrier behaves independently while the video codec applies temporal prediction and drift.

3. **Zhang et al. (2026), “Robust video steganography against recompression and arbitrary cropping via dual-layer pseudo-noise synchronization”**  
   https://doi.org/10.1007/s44443-026-01374-2  
   It combines adaptive QIM in DWT-SVD chroma coefficients, STC, RS(127,63), and two PN synchronization layers in luma. It reports 96.5–98.25% synchronization success for tested crop offsets and robustness under H.264/H.265/VP9, but its face-ROI payload capacity is only about 126–1008 bytes per 30-frame segment at 1080p. That is far below Bin2Vid's 100 kB/s requirement. It is valuable for synchronization and channel coding, not as a drop-in high-throughput solution.

4. **VideoSeal / ChunkySeal (2024–2025), open-source neural watermarking**  
   https://github.com/facebookresearch/videoseal  
   The project exposes a trainable embedder/extractor and codec-aware training. ChunkySeal increases image watermark capacity to 1024 bits (0.0052 bits/pixel), but requires very large neural networks. Even extrapolated linearly to 1080p at 24 fps, 0.0052 bpp is only about 32 kB/s before any video temporal overhead. This is a useful reference for learned robustness, but it does not meet our throughput or Android-resource constraints.

## Consequences for Bin2Vid

- Do not embed in H.264 motion vectors, prediction modes, or compressed bitstream syntax: social platforms re-encode and rewrite these.
- Do not trust a single-frame result. Validate complete files over long sequences and report exact payload recovery per frame and in aggregate.
- Separate three subsystems: (a) spatial carrier and synchronization, (b) temporal scheduling/interleaving, and (c) FEC/framing. Measure each separately, then test the combined chain.
- Use codec-aware, content-adaptive transform-domain modulation rather than a fixed phase decision per tile. The most relevant ideas are adaptive QIM, PCA/texture-based carrier selection, STC plus RS, inter-frame distortion-drift compensation, and PN synchronization.
- The 2026 face-ROI approach is not suitable for our capacity target. Since Bin2Vid generates the whole image itself, use the full frame as a designed carrier and preserve the requested artwork/text as the visible composition; do not constrain payload to faces or natural-video ROIs.
- Keep a hard gate: only integrate a design if complete payload recovery after the test transcodes is at least 100,000 bytes/s. If it fails, do not call it v5 and do not produce a misleading APK.

## Current prototype diagnosis

The 12 px carrier prototype has a nominal RS-protected rate of 149,856 bytes/s (28 RS(255,223) codewords per frame at 24 fps), leaving only about 33% headroom above the required floor. A previous 24-frame changing-payload test recovered only 3/24 complete frames in some H.264/VP9 profiles. The next controlled diagnostic uses an FFV1 lossless master and compares H.264/VP9 inter-predicted versus all-I-frame encodes at 8–20 Mbit/s. This isolates whether the loss is introduced by the master generation or by temporal prediction/recompression.

## Next implementation experiment

If the controlled test shows that all-I frames recover while inter-predicted frames fail, test an encoder schedule that deliberately creates stable intra refresh / scene-cut boundaries and then add inter-frame drift compensation. If both fail, abandon the current phase-carrier decision rule and implement an adaptive transform-domain QIM carrier with PN synchronization and STC/RS, then benchmark full-frame capacity before Android integration. In either case, add long-sequence tests (at least 120 frames), multiple random payloads, and multiple transcode profiles before accepting the codec.
