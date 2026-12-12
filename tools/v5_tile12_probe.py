#!/usr/bin/env python3
"""Scale-aware 12px tile, four low-frequency signed DCT carriers per tile.

Diagnostic only. A 12px source tile maps to 8px at 720p (2/3 scale).
Four low-frequency orthogonal cosine carriers encode four raw bits/tile.
Pristine exact decode gates all transcode measurements.
"""
import argparse, json, subprocess, tempfile
from pathlib import Path
import numpy as np
from PIL import Image

W,H=1920,1080
T=12
CARRIERS=((0,1),(1,0),(1,1),(0,2))
AMPLITUDES=(12.0,18.0,24.0,30.0,36.0,44.0,52.0)

def basis():
    yy,xx=np.mgrid[0:T,0:T]
    out=[]
    for u,v in CARRIERS:
        a=np.cos(np.pi*(xx+0.5)*u/T)*np.cos(np.pi*(yy+0.5)*v/T)
        a=a/np.sqrt(np.sum(a*a))
        out.append(a.astype(np.float32))
    return np.stack(out)

def artwork(seed):
    y,x=np.mgrid[0:H,0:W]
    z=126+24*np.sin(x/210)+19*np.cos(y/175)+12*np.sin((x+y)/137)
    z+=np.random.default_rng(seed).normal(0,2.0,(H,W))
    return np.clip(z,24,232).astype(np.float32)

def payload(seed):
    rng=np.random.default_rng(seed^0x12DCC)
    return rng.integers(0,2,(H//T,W//T,len(CARRIERS)),dtype=np.uint8)

def encode(base,bits,amp,B):
    out=base.copy()
    for ty in range(H//T):
      for tx in range(W//T):
        sl=np.s_[ty*T:(ty+1)*T,tx*T:(tx+1)*T]
        tile=out[sl]
        for k,b in enumerate(bits[ty,tx]):
          p=B[k]; cur=float(np.sum(tile*p))
          target=(1.0 if b else -1.0)*amp
          tile += (target-cur)*p
        out[sl]=tile
    return np.clip(np.rint(out),0,255).astype(np.uint8)

def decode(img,B):
    h,w=img.shape
    if (h,w)!=(H,W):
      img=np.asarray(Image.fromarray(img).resize((W,H),Image.Resampling.BICUBIC))
    a=img.astype(np.float32).reshape(H//T,T,W//T,T).transpose(0,2,1,3)
    vals=[]
    for p in B:
      vals.append(np.einsum('ij,ayxij->ayx',p,a,optimize=True))
    return (np.stack(vals,axis=-1)>0).astype(np.uint8)

def ffmpeg(args):
    subprocess.run(args,check=True,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)

def readgray(path):
    raw=subprocess.check_output(["ffmpeg","-v","error","-i",str(path),"-frames:v","1","-vf",f"scale={W}:{H}:flags=bicubic","-f","rawvideo","-pix_fmt","gray","-"])
    return np.frombuffer(raw,np.uint8).reshape(H,W)

def main():
    ap=argparse.ArgumentParser();ap.add_argument("--out",default="v5-tile12");ap.add_argument("--seed",type=int,default=20261212);a=ap.parse_args()
    out=Path(a.out);out.mkdir(parents=True,exist_ok=True)
    B=basis();bits=payload(a.seed);base=artwork(a.seed)
    total=bits.size
    results={"scheme":"12x12 tiles, four low-frequency signed DCT carriers/tile","tile_px":T,"bits_per_tile":len(CARRIERS),"raw_bytes_per_second_at_24fps":total/8*24,"amplitudes":{}}
    with tempfile.TemporaryDirectory() as td0:
      td=Path(td0)
      for amp in AMPLITUDES:
        coded=encode(base,bits,amp,B);pe=int(np.count_nonzero(decode(coded,B)!=bits))
        p=td/"master.png";Image.fromarray(coded).save(p)
        prof={"pristine_bit_errors":pe,"pristine_ber":pe/total}
        if pe==0:
          src=td/"src.mp4"
          ffmpeg(["ffmpeg","-y","-v","error","-loop","1","-i",str(p),"-t","1","-r","24","-c:v","libx264","-pix_fmt","yuv420p",str(src)])
          tests=[
            ("h264_1080p_2m",["-c:v","libx264","-b:v","2M","-pix_fmt","yuv420p"]),
            ("h264_720p_900k",["-vf","scale=1280:720:flags=lanczos","-c:v","libx264","-b:v","900k","-pix_fmt","yuv420p"]),
            ("vp9_1080p_2m",["-c:v","libvpx-vp9","-b:v","2M","-pix_fmt","yuv420p"])]
          for name,opts in tests:
            dst=td/(name+".mp4")
            ffmpeg(["ffmpeg","-y","-v","error","-i",str(src),*opts,"-frames:v","1",str(dst)])
            got=readgray(dst);err=int(np.count_nonzero(decode(got,B)!=bits))
            prof[name]={"bit_errors":err,"bit_error_rate":err/total}
          if amp==36: Image.fromarray(coded).save(out/"tile12-master.png")
        results["amplitudes"][str(int(amp))]=prof
        print(json.dumps({"amp":amp,**prof}),flush=True)
    (out/"results.json").write_text(json.dumps(results,indent=2)+"\n")
    print(json.dumps(results,indent=2))
if __name__=="__main__":main()
