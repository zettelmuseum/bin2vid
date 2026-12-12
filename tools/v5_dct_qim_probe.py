#!/usr/bin/env python3
"""Blind 4x4 block-DCT QIM carrier experiment.

One bit is quantization-index-modulated into a mid/high-frequency luma DCT
coefficient per 4x4 block. Decoder needs no clean reference image. This is a
capacity/codec probe only; framing, FEC and temporal synchronization are absent.
"""
import argparse, json, subprocess, tempfile
from pathlib import Path
import numpy as np
from PIL import Image
W,H=1920,1080
B=4
GW,GH=W//B,H//B
N=GW*GH
STEP=24.0
# Orthonormal 4x4 DCT-II basis.
u=np.arange(B,dtype=np.float32)
D=np.empty((B,B),np.float32)
for k in range(B):
    alpha=np.sqrt(1/B) if k==0 else np.sqrt(2/B)
    D[k]=alpha*np.cos(np.pi*(2*u+1)*k/(2*B))
# Coefficient chosen away from DC and toward upper mid frequencies.
KY,KX=2,1

def base_art(seed):
    y,x=np.mgrid[0:H,0:W]
    z=112+28*np.sin(x/210)+19*np.cos(y/170)+13*np.sin((x+y)/95)
    z+=7*np.sin(x/17+y/23)+5*np.cos(x/31-y/19)
    return np.uint8(np.clip(z,25,225))

def bits(seed):
    return np.random.default_rng(seed).integers(0,2,N,dtype=np.uint8)

def blocks(a):
    return a.reshape(GH,B,GW,B).transpose(0,2,1,3).astype(np.float32)

def dct(a):
    q=blocks(a)
    return np.einsum("ij,...jk,lk->...il",D,q,D,optimize=True)

def idct(c):
    q=np.einsum("ji,...jk,kl->...il",D,c,D,optimize=True)
    return np.clip(q.transpose(0,2,1,3).reshape(H,W),0,255).astype(np.uint8)

def encode(a,b):
    c=dct(a)
    v=c[:,:,KY,KX]
    # QIM cosets: even/odd integer multiples of STEP.
    b2=b.reshape(GH,GW)\n    target=(2*np.rint(v/(2*STEP))+b2)*STEP
    c[:,:,KY,KX]=target
    return idct(c)

def decode(a):
    c=dct(a)
    return (np.rint(c[:,:,KY,KX]/STEP).astype(np.int64)&1).astype(np.uint8).ravel()

def run_ffmpeg(src,dst,opts):
    cmd=["ffmpeg","-y","-v","error","-i",str(src),*opts,"-frames:v","1",str(dst)]
    return subprocess.run(cmd,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL).returncode==0

def main():
    p=argparse.ArgumentParser(); p.add_argument("--out",default="v5-dct-probe"); p.add_argument("--seed",type=int,default=20261212); a=p.parse_args()
    out=Path(a.out); out.mkdir(parents=True,exist_ok=True)
    original=base_art(a.seed); payload=bits(a.seed); coded=encode(original,payload)
    Image.fromarray(original).save(out/"reference.png")
    Image.fromarray(coded).save(out/"dct-qim-master.png")
    # Verify pristine round trip first.
    results={"scheme":"blind 4x4 block DCT QIM, one bit/block",
      "blocks_per_frame":N,"raw_bytes_per_second_at_24fps":N/8*24,
      "step":STEP,"coefficient":[KY,KX],"profiles":{}}
    with tempfile.TemporaryDirectory() as td:
      td=Path(td); inp=td/"in.mp4"
      Image.fromarray(coded).save(td/"frame.png")
      subprocess.run(["ffmpeg","-y","-v","error","-loop","1","-i",str(td/"frame.png"),"-t","1","-r","24","-c:v","libx264","-pix_fmt","yuv420p",str(inp)],check=True)
      profiles={
       "jpeg_q70":["-frames:v","1","-q:v","5"],
       "h264_1080p_2m":["-c:v","libx264","-b:v","2M","-pix_fmt","yuv420p"],
       "h264_720p_900k":["-vf","scale=1280:720:flags=lanczos","-c:v","libx264","-b:v","900k","-pix_fmt","yuv420p"],
       "vp9_1080p_2m":["-c:v","libvpx-vp9","-b:v","2M","-pix_fmt","yuv420p"]}
      results["profiles"]["pristine"]={"bit_errors":int(np.count_nonzero(decode(coded)!=payload))}
      for name,opts in profiles.items():
       ext=".jpg" if name.startswith("jpeg") else ".mp4"; dest=td/(name+ext)
       ok=run_ffmpeg(inp,dest,opts)
       if not ok: results["profiles"][name]={"skipped":True}; continue
       if ext==".jpg": got=np.asarray(Image.open(dest).convert("L"))
       else:
        raw=subprocess.check_output(["ffmpeg","-v","error","-i",str(dest),"-frames:v","1","-vf","scale=1920:1080:flags=bicubic","-f","rawvideo","-pix_fmt","gray","-"])
        got=np.frombuffer(raw,np.uint8).reshape(H,W)
        if "720p" in name: got=np.asarray(Image.fromarray(got).resize((W,H),Image.Resampling.BICUBIC))
       dec=decode(got)
       errors=int(np.count_nonzero(dec!=payload))
       results["profiles"][name]={"bit_errors":errors,"bit_error_rate":errors/N}
    (out/"results.json").write_text(json.dumps(results,indent=2)+"\n")
    print(json.dumps(results,indent=2))
if __name__=="__main__": main()
