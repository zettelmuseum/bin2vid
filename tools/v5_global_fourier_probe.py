#!/usr/bin/env python3
"""Global Fourier-domain QIM probe with conjugate-pair symmetry.

This is a diagnostic only: one bit per selected Fourier coefficient pair.
The transform is global and orthogonal, so embedding constraints do not
overlap. The pristine decode is a hard gate; codec tests run only if it passes.
"""
import argparse, json, subprocess, tempfile
from pathlib import Path
import numpy as np
from PIL import Image

W,H=1920,1080
PAIR_COUNT=60000
STEPS=(12000.0,18000.0,24000.0)

def artwork(seed):
    y,x=np.mgrid[0:H,0:W]
    z=118+27*np.sin(x/260)+19*np.cos(y/210)+13*np.sin((x+y)/155)
    z+=7*np.sin(x/43+y/61)+5*np.cos(x/73-y/57)
    rng=np.random.default_rng(seed)
    z+=rng.normal(0,1.5,(H,W))
    return np.clip(z,20,235).astype(np.float32)

def pairs(seed):
    fy=np.fft.fftfreq(H)[:,None]
    fx=np.fft.fftfreq(W)[None,:]
    radius=np.sqrt(fx*fx+fy*fy)
    mask=(radius>=0.035)&(radius<=0.32)
    yy,xx=np.nonzero(mask)
    cy=(-yy)%H; cx=(-xx)%W
    a=yy.astype(np.int64)*W+xx
    b=cy.astype(np.int64)*W+cx
    keep=a<b
    cand=np.stack([yy[keep],xx[keep],cy[keep],cx[keep]],axis=1)
    rng=np.random.default_rng(seed^0x6F757269)
    rng.shuffle(cand)
    if len(cand)<PAIR_COUNT: raise RuntimeError(f"not enough Fourier pairs: {len(cand)}")
    return cand[:PAIR_COUNT]

def encode(base, locations, bits, step):
    f=np.fft.fft2(base)
    for (y,x,cy,cx),bit in zip(locations,bits):
        v=f[y,x].real
        target=(2*np.rint(v/(2*step))+int(bit))*step
        delta=target-v
        f[y,x]+=delta
        f[cy,cx]+=delta
    out=np.fft.ifft2(f).real
    return np.clip(np.rint(out),0,255).astype(np.uint8)

def decode(img,locations,step):
    f=np.fft.fft2(img.astype(np.float32))
    vals=np.array([f[y,x].real for y,x,cy,cx in locations])
    return (np.rint(vals/step).astype(np.int64)&1).astype(np.uint8)

def transcode(src,dst,opts):
    p=subprocess.run(["ffmpeg","-y","-v","error","-i",str(src),*opts,"-frames:v","1",str(dst)],
                     stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
    return p.returncode==0

def readgray(path):
    raw=subprocess.check_output(["ffmpeg","-v","error","-i",str(path),"-frames:v","1","-vf",f"scale={W}:{H}:flags=bicubic",
                                  "-f","rawvideo","-pix_fmt","gray","-"])
    return np.frombuffer(raw,np.uint8).reshape(H,W)

def main():
    ap=argparse.ArgumentParser();ap.add_argument("--out",default="v5-global-fourier");ap.add_argument("--seed",type=int,default=20261212);a=ap.parse_args()
    out=Path(a.out);out.mkdir(parents=True,exist_ok=True)
    loc=pairs(a.seed);rng=np.random.default_rng(a.seed^0xB17);bits=rng.integers(0,2,PAIR_COUNT,dtype=np.uint8)
    base=artwork(a.seed);results={"scheme":"global FFT real-part QIM on conjugate coefficient pairs",
        "pairs_per_frame":PAIR_COUNT,"raw_bytes_per_second_at_24fps":PAIR_COUNT/8*24,"steps":{}}
    with tempfile.TemporaryDirectory() as td0:
      td=Path(td0)
      for step in STEPS:
        coded=encode(base,loc,bits,step)
        pristine=decode(coded,loc,step);pe=int(np.count_nonzero(pristine!=bits))
        if pe==0 and step==18000: Image.fromarray(coded).save(out/"global-fourier-master.png")
        prof={"pristine":{"bit_errors":pe,"bit_error_rate":pe/PAIR_COUNT}}
        if pe==0:
          src=td/"source.mp4";png=td/"frame.png";Image.fromarray(coded).save(png)
          subprocess.run(["ffmpeg","-y","-v","error","-loop","1","-i",str(png),"-t","1","-r","24","-c:v","libx264","-pix_fmt","yuv420p",str(src)],check=True)
          tests=[
            ("h264_1080p_2m",["-c:v","libx264","-b:v","2M","-pix_fmt","yuv420p"]),
            ("h264_720p_900k",["-vf","scale=1280:720:flags=lanczos","-c:v","libx264","-b:v","900k","-pix_fmt","yuv420p"]),
            ("vp9_1080p_2m",["-c:v","libvpx-vp9","-b:v","2M","-pix_fmt","yuv420p"])]
          for name,opts in tests:
            dst=td/(name+".mp4")
            if not transcode(src,dst,opts): prof[name]={"skipped":True};continue
            got=readgray(dst)
            dec=decode(got,loc,step);err=int(np.count_nonzero(dec!=bits))
            prof[name]={"bit_errors":err,"bit_error_rate":err/PAIR_COUNT}
        else: prof["codec_tests"]={"skipped":"pristine gate failed"}
        results["steps"][str(int(step))]=prof
    (out/"results.json").write_text(json.dumps(results,indent=2)+"\n")
    print(json.dumps(results,indent=2))
if __name__=="__main__":main()
