#!/usr/bin/env python3
"""Overlapping 48px DCT-QIM spread probe (diagnostic, not a codec).

48px source patches with 24px stride overlap by 50%. At 720p, each patch
maps to 32px and each stride to 16px, so patch geometry is scale-aware.
Bits are embedded as small windowed coefficient corrections and decoded
from overlapping patches. No FEC, packet framing, temporal sync or payload
recovery. This tests whether overlap averaging helps codec damage.
"""
import argparse, json, subprocess, tempfile
from pathlib import Path
import numpy as np
from PIL import Image

W,H,P,S = 1920,1080,48,24
GW,GH = (W-P)//S+1,(H-P)//S+1
COEFFS = [(0,3),(3,0),(1,3),(3,1),(2,2),(0,4),(4,0),(2,3),
          (3,2),(1,4),(4,1),(2,4),(4,2),(3,3),(0,5),(5,0)]
STEPS = (24.0,36.0,48.0)
u=np.arange(P,dtype=np.float32)
D=np.stack([(np.sqrt(1/P) if k==0 else np.sqrt(2/P))*np.cos(np.pi*(2*u+1)*k/(2*P)) for k in range(P)])
win=np.outer(np.hanning(P).astype(np.float32),np.hanning(P).astype(np.float32))
ys=list(range(0,H-P+1,S)); xs=list(range(0,W-P+1,S))

def art():
    y,x=np.mgrid[0:H,0:W]
    z=118+23*np.sin(x/230)+17*np.cos(y/180)+10*np.sin((x+y)/105)
    z+=4*np.sin(x/19+y/27)+3*np.cos(x/37-y/23)
    return np.uint8(np.clip(z,28,228))

def dct(a): return D@a.astype(np.float32)@D.T
def idct(c): return D.T@c@D

def encode(base,bits,step):
    accum=np.zeros((H,W),np.float32); weight=np.zeros((H,W),np.float32)
    for iy,y in enumerate(ys):
      for ix,x in enumerate(xs):
        tile=base[y:y+P,x:x+P].astype(np.float32)
        c=dct(tile); target=c.copy()
        for k,(ky,kx) in enumerate(COEFFS):
          v=c[ky,kx]; b=bits[iy,ix,k]
          target[ky,kx]=(2*np.rint(v/(2*step))+b)*step
        delta=(idct(target)-tile)*win
        accum[y:y+P,x:x+P]+=delta
        weight[y:y+P,x:x+P]+=win
    return np.uint8(np.clip(base.astype(np.float32)+accum/np.maximum(weight,1e-5),0,255))

def decode(img,step):
    out=np.empty((GH,GW,len(COEFFS)),np.uint8)
    for iy,y in enumerate(ys):
      for ix,x in enumerate(xs):
        c=dct(img[y:y+P,x:x+P])
        out[iy,ix]=[(int(np.rint(c[ky,kx]/step))&1) for ky,kx in COEFFS]
    return out

def run(cmd): return subprocess.run(cmd,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL).returncode==0
def main():
  ap=argparse.ArgumentParser();ap.add_argument("--out",default="v5-overlap-probe");ap.add_argument("--seed",type=int,default=20261212);a=ap.parse_args()
  out=Path(a.out);out.mkdir(parents=True,exist_ok=True)
  rng=np.random.default_rng(a.seed); bits=rng.integers(0,2,(GH,GW,len(COEFFS)),dtype=np.uint8); base=art()
  result={"scheme":"48px overlapping DCT-QIM patches, 50% overlap, 16 bits/patch","patches_per_frame":GW*GH,
          "raw_bytes_per_second_at_24fps":GW*GH*len(COEFFS)/8*24,"steps":{}}
  with tempfile.TemporaryDirectory() as td0:
    td=Path(td0)
    for step in STEPS:
      coded=encode(base,bits,step)
      if step==36: Image.fromarray(coded).save(out/"overlap-master.png")
      frame=td/"frame.png";Image.fromarray(coded).save(frame);inp=td/"input.mp4"
      if not run(["ffmpeg","-y","-v","error","-loop","1","-i",str(frame),"-t","1","-r","24","-c:v","libx264","-pix_fmt","yuv420p",str(inp)]): raise RuntimeError("source encode failed")
      prof={"pristine":int(np.count_nonzero(decode(coded,step)!=bits))}
      for name,opts,sz,patch,stride in [
        ("h264_1080p_2m",["-c:v","libx264","-b:v","2M","-pix_fmt","yuv420p"],(W,H),P,S),
        ("h264_720p_900k",["-vf","scale=1280:720:flags=lanczos","-c:v","libx264","-b:v","900k","-pix_fmt","yuv420p"],(1280,720),32,16),
        ("vp9_1080p_2m",["-c:v","libvpx-vp9","-b:v","2M","-pix_fmt","yuv420p"],(W,H),P,S)]:
        dst=td/(name+".mp4")
        if not run(["ffmpeg","-y","-v","error","-i",str(inp),*opts,"-frames:v","1",str(dst)]):
          prof[name]={"skipped":True};continue
        raw=subprocess.check_output(["ffmpeg","-v","error","-i",str(dst),"-frames:v","1","-f","rawvideo","-pix_fmt","gray","-"])
        got=np.frombuffer(raw,np.uint8).reshape(sz[1],sz[0])
        if sz[0]==1280: got=np.asarray(Image.fromarray(got).resize((W,H),Image.Resampling.BICUBIC))
        dec=decode(got,step); errors=int(np.count_nonzero(dec!=bits))
        prof[name]={"bit_errors":errors,"bit_error_rate":errors/bits.size}
      result["steps"][str(int(step))]=prof
  (out/"results.json").write_text(json.dumps(result,indent=2)+"\n");print(json.dumps(result,indent=2))
if __name__=="__main__": main()
