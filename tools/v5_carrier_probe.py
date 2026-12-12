#!/usr/bin/env python3
"""Exploratory v5 carrier test. This is a capacity/robustness probe, not the app codec.

Each 15x15 cell carries two 8-PSK phases (6 raw bits/cell). A known reference
image is subtracted before correlation. The script runs image/video impairment
profiles and reports raw symbol recovery; FEC and metadata are not included.
"""
import argparse
import json
import os
import subprocess
import tempfile
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw, ImageFont

W, H, TILE = 1920, 1080, 15
GW, GH = W // TILE, H // TILE
N = GW * GH
AMP = 18.0
PHASES = 8
_T = (np.arange(TILE) + .5) * (2*np.pi/TILE)
_W = np.outer(np.hanning(TILE), np.hanning(TILE)).astype(np.float32)
_BASIS = np.stack([
    _W * np.cos(_T)[None, :],
    _W * np.sin(_T)[None, :],
    _W * np.cos(_T)[:, None],
    _W * np.sin(_T)[:, None],
], axis=-1).reshape(TILE*TILE, 4)
_PROJECTION = np.linalg.pinv(_BASIS.T)


def artwork(seed: int) -> np.ndarray:
    yy, xx = np.mgrid[0:H, 0:W]
    # Smooth low-frequency artwork surrogate; no artificial tile texture.
    a = 92 + 25 * xx / W + 13 * np.sin(yy / 190) + 9 * np.cos((xx + yy) / 270)
    a += 6 * np.sin(xx / 330 + yy / 410) + 4 * np.cos(xx / 510 - yy / 370)
    return np.clip(a, 16, 235).astype(np.float32)


def make_symbols(seed: int) -> np.ndarray:
    rng = np.random.default_rng(seed ^ 0x5A17)
    return rng.integers(0, 64, size=N, dtype=np.uint8)


def encode(base: np.ndarray, symbols: np.ndarray) -> np.ndarray:
    out = base.copy()
    window = np.outer(np.hanning(TILE), np.hanning(TILE)).astype(np.float32)
    cx = np.cos(2 * np.pi * (np.arange(TILE) + .5) / TILE)
    sx = np.sin(2 * np.pi * (np.arange(TILE) + .5) / TILE)
    for cy in range(GH):
        for cx_i in range(GW):
            k = cy * GW + cx_i
            px, py = int(symbols[k] & 7), int(symbols[k] >> 3)
            # Phase-shifted one-cycle carriers, orthogonal in x and y.
            xwave = np.cos(2 * np.pi * (np.arange(TILE) + .5) / TILE + px * 2*np.pi/8)
            ywave = np.cos(2 * np.pi * (np.arange(TILE) + .5) / TILE + py * 2*np.pi/8)
            y0, x0 = cy*TILE, cx_i*TILE
            out[y0:y0+TILE, x0:x0+TILE] += AMP * (ywave[:, None] + xwave[None, :]) * window
    return np.clip(out, 16, 235).astype(np.uint8)


def decode(base: np.ndarray, observed: np.ndarray) -> tuple[float, int]:
    # Cellwise correlation; remove the known art, then estimate each phase.
    err = 0
    total = 0
    t = (np.arange(TILE) + .5) * (2*np.pi/TILE)
    c, s = np.cos(t), np.sin(t)
    for cy in range(GH):
        for cx in range(GW):
            ys, xs = slice(cy*TILE, (cy+1)*TILE), slice(cx*TILE, (cx+1)*TILE)
            d = observed[ys, xs].astype(np.float32) - base[ys, xs]
            xc = float((d * c[None, :]).sum())
            xs_ = float((d * np.sin(t)[None, :]).sum())
            yc = float((d * c[:, None]).sum())
            ys_ = float((d * np.sin(t)[:, None]).sum())
            px = int(np.round((np.arctan2(-xs_, xc) % (2*np.pi)) * 8/(2*np.pi))) & 7
            py = int(np.round((np.arctan2(-ys_, yc) % (2*np.pi)) * 8/(2*np.pi))) & 7
            total += 1
    return 0.0, total


def recover(base: np.ndarray, original: np.ndarray, received: np.ndarray) -> dict:
    errors = 0
    cells = 0
    for cy in range(GH):
        for cx in range(GW):
            ys, xs = slice(cy*TILE, (cy+1)*TILE), slice(cx*TILE, (cx+1)*TILE)
            d = (received[ys, xs].astype(np.float32) - base[ys, xs]).reshape(-1)
            coeff = _PROJECTION @ d
            px = int(np.round((np.arctan2(-coeff[1], coeff[0]) % (2*np.pi)) * 8/(2*np.pi))) & 7
            py = int(np.round((np.arctan2(-coeff[3], coeff[2]) % (2*np.pi)) * 8/(2*np.pi))) & 7
            got = px | (py << 3)
            errors += got != int(original[cy*GW+cx])
            cells += 1
    return {"cells": cells, "symbol_errors": errors,
            "symbol_error_rate": errors / cells,
            "raw_bits_per_frame": cells * 6,
            "raw_bytes_per_second_at_24fps": cells * 6 / 8 * 24}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default="v5-probe-results")
    ap.add_argument("--seed", type=int, default=20261212)
    args = ap.parse_args()
    outdir = Path(args.out); outdir.mkdir(parents=True, exist_ok=True)
    base = artwork(args.seed)
    symbols = make_symbols(args.seed)
    encoded = encode(base, symbols)
    Image.fromarray(encoded).save(outdir / "carrier-master.png")
    Image.fromarray(base.astype(np.uint8)).save(outdir / "reference.png")
    results = {"note": "Exploratory uncoded 6-bit/cell carrier with raised-cosine tile window; not application payload.",
               "profiles": {}}
    profiles = {
        "jpeg_q70": ["-frames:v", "1", "-q:v", "5"],
        "h264_1080p_2m": ["-c:v", "libx264", "-preset", "medium", "-b:v", "2M", "-pix_fmt", "yuv420p"],
        "h264_720p_900k": ["-vf", "scale=1280:720:flags=lanczos", "-c:v", "libx264", "-preset", "medium", "-b:v", "900k", "-pix_fmt", "yuv420p"],
        "h264_720p_900k_30fps": ["-vf", "scale=1280:720:flags=lanczos,fps=30", "-c:v", "libx264", "-preset", "medium", "-b:v", "900k", "-pix_fmt", "yuv420p"],
        "vp9_1080p_2m": ["-c:v", "libvpx-vp9", "-b:v", "2M", "-pix_fmt", "yuv420p"],
    }
    with tempfile.TemporaryDirectory() as td:
        source = Path(td) / "in.mp4"
        Image.fromarray(encoded).save(Path(td) / "frame.png")
        subprocess.run(["ffmpeg", "-y", "-loop", "1", "-i", str(Path(td)/"frame.png"),
                        "-t", "1", "-r", "24", "-c:v", "libx264", "-pix_fmt", "yuv420p",
                        str(source)], check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        for name, opts in profiles.items():
            dest = Path(td) / (name + (".jpg" if name == "jpeg_q70" else ".mp4"))
            cmd = ["ffmpeg", "-y", "-i", str(source), "-an"]
            if name == "jpeg_q70":
                # Decode a frame to JPEG to model a severe still-image round trip.
                cmd = ["ffmpeg", "-y", "-i", str(source), "-frames:v", "1", "-q:v", "5", str(dest)]
                run = subprocess.run(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                if run.returncode != 0:
                    continue
                received = np.asarray(Image.open(dest).convert("L"), dtype=np.uint8)
            else:
                cmd += opts + ["-frames:v", "24", dest.as_posix()]
                run = subprocess.run(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                if run.returncode != 0:
                    results["profiles"][name] = {"skipped": "encoder unavailable or FFmpeg failed"}
                    continue
                raw = subprocess.check_output(["ffmpeg", "-v", "error", "-i", str(dest),
                    "-frames:v", "1", "-vf", "scale=1920:1080:flags=bicubic", "-f", "rawvideo", "-pix_fmt", "gray", "-"])
                received = np.frombuffer(raw, dtype=np.uint8).reshape(H, W)
                if "720p" in name:
                    # Mimic decoder normalization to the master canvas.
                    received = np.asarray(Image.fromarray(received).resize((W, H), Image.Resampling.BICUBIC))
            results["profiles"][name] = recover(base, symbols, received)
    (outdir / "results.json").write_text(json.dumps(results, indent=2) + "\n")
    print(json.dumps(results, indent=2))


if __name__ == "__main__":
    main()
