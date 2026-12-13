#!/usr/bin/env python3
"""Blind 8x8 DCT-QIM probe: two bits per block in mid-frequency coefficients.

This is an experiment only: no FEC, packet framing, temporal sync or file recovery.
The 8x8 grid is deliberately larger than the rejected 4x4 grid; two coefficients
retain a raw theoretical rate above 100 kB/s at 24 fps.
"""
import argparse, json, subprocess, tempfile
from pathlib import Path
import numpy as np
from PIL import Image

W, H, B = 1920, 1080, 8
GW, GH = W // B, H // B
N = GW * GH
COEFFS = ((2, 1), (1, 2))
STEPS = (24.0, 36.0, 48.0)

u = np.arange(B, dtype=np.float32)
D = np.empty((B, B), np.float32)
for k in range(B):
    alpha = np.sqrt(1 / B) if k == 0 else np.sqrt(2 / B)
    D[k] = alpha * np.cos(np.pi * (2 * u + 1) * k / (2 * B))

def make_art(seed):
    y, x = np.mgrid[0:H, 0:W]
    z = 120 + 25*np.sin(x/230) + 18*np.cos(y/180) + 12*np.sin((x+y)/105)
    z += 5*np.sin(x/19+y/27) + 4*np.cos(x/37-y/23)
    return np.uint8(np.clip(z, 24, 232))

def block_view(a):
    return a.reshape(GH, B, GW, B).transpose(0, 2, 1, 3).astype(np.float32)

def dct(a):
    return np.einsum("ij,...jk,lk->...il", D, block_view(a), D, optimize=True)

def idct(c):
    q = np.einsum("ji,...jk,kl->...il", D, c, D, optimize=True)
    return np.clip(q.transpose(0, 2, 1, 3).reshape(H, W), 0, 255).astype(np.uint8)

def make_bits(seed):
    return np.random.default_rng(seed).integers(0, 2, (2, GH, GW), dtype=np.uint8)

def encode(a, bits, step):
    c = dct(a)
    for plane, (ky, kx) in enumerate(COEFFS):
        v = c[:, :, ky, kx]
        c[:, :, ky, kx] = (2*np.rint(v/(2*step)) + bits[plane])*step
    return idct(c)

def decode(a, step):
    c = dct(a)
    return np.stack([(np.rint(c[:, :, ky, kx]/step).astype(np.int64) & 1).astype(np.uint8)
                     for ky, kx in COEFFS])

def run(cmd):
    return subprocess.run(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode == 0

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default="v5-dct8-probe")
    ap.add_argument("--seed", type=int, default=20261212)
    args = ap.parse_args()
    out = Path(args.out); out.mkdir(parents=True, exist_ok=True)
    base = make_art(args.seed); bits = make_bits(args.seed)
    results = {
        "scheme": "blind 8x8 DCT-QIM, two bits/block",
        "blocks_per_frame": N,
        "raw_bytes_per_second_at_24fps": N*2/8*24,
        "coefficients": [list(x) for x in COEFFS],
        "step_sweep": {}
    }
    with tempfile.TemporaryDirectory() as td0:
        td = Path(td0)
        for step in STEPS:
            coded = encode(base, bits, step)
            if step == STEPS[-1]:
                Image.fromarray(base).save(out/"reference.png")
                Image.fromarray(coded).save(out/"dct8-qim-master.png")
            frame = td/"frame.png"; Image.fromarray(coded).save(frame)
            inp = td/"input.mp4"
            if not run(["ffmpeg","-y","-v","error","-loop","1","-i",str(frame),"-t","1","-r","24","-c:v","libx264","-pix_fmt","yuv420p",str(inp)]):
                raise RuntimeError("Could not create source clip")
            prof = {}
            prof["pristine"] = int(np.count_nonzero(decode(coded, step) != bits))
            for name, opts, size in [
                ("h264_1080p_2m", ["-c:v","libx264","-b:v","2M","-pix_fmt","yuv420p"], (W,H)),
                ("h264_720p_900k", ["-vf","scale=1280:720:flags=lanczos","-c:v","libx264","-b:v","900k","-pix_fmt","yuv420p"], (1280,720)),
                ("vp9_1080p_2m", ["-c:v","libvpx-vp9","-b:v","2M","-pix_fmt","yuv420p"], (W,H))
            ]:
                dst = td/(name+".mp4")
                if not run(["ffmpeg","-y","-v","error","-i",str(inp),*opts,"-frames:v","1",str(dst)]):
                    prof[name] = {"skipped": True}; continue
                raw = subprocess.check_output(["ffmpeg","-v","error","-i",str(dst),"-frames:v","1","-f","rawvideo","-pix_fmt","gray","-"])
                got = np.frombuffer(raw,np.uint8).reshape(size[1],size[0])
                if size != (W,H):
                    got = np.asarray(Image.fromarray(got).resize((W,H),Image.Resampling.BICUBIC))
                decoded = decode(got, step)
                errors = int(np.count_nonzero(decoded != bits))
                prof[name] = {"bit_errors": errors, "bit_error_rate": errors/(2*N)}
            results["step_sweep"][str(int(step))] = prof
    (out/"results.json").write_text(json.dumps(results,indent=2)+"\n")
    print(json.dumps(results,indent=2))

if __name__ == "__main__":
    main()
