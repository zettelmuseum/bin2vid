#!/usr/bin/env python3
"""Scale-aware 24x24 macro-tile DCT-QIM probe.

A 24px source tile maps exactly to 16px at 1280x720 (2/3 scaling).
The decoder therefore extracts 16x16 output tiles and resizes each tile back
to 24x24 before measuring its DCT coefficients. This explicitly tests a
scale-aware lattice rather than incorrectly applying a fixed 8x8 grid.
No FEC, packet framing, temporal synchronization or payload recovery yet.
"""
import argparse, json, subprocess, tempfile
from pathlib import Path
import numpy as np
from PIL import Image

W,H,T = 1920,1080,24
GW,GH = W//T,H//T
N = GW*GH
COEFFS = [(0,3),(3,0),(1,3),(3,1),(2,2),(0,4),(4,0),(2,3),
          (3,2),(1,4),(4,1),(2,4),(4,2),(3,3),(0,5),(5,0)]
STEPS = (24.0,36.0,48.0)

u=np.arange(T,dtype=np.float32)
D=np.empty((T,T),np.float32)
for k in range(T):
    alpha=np.sqrt(1/T) if k==0 else np.sqrt(2/T)
    D[k]=alpha*np.cos(np.pi*(2*u+1)*k/(2*T))

def art(seed):
    y,x=np.mgrid[0:H,0:W]
    z=118+23*np.sin(x/230)+17*np.cos(y/180)+10*np.sin((x+y)/105)
    z+=4*np.sin(x/19+y/27)+3*np.cos(x/37-y/23)
    return np.uint8(np.clip(z,28,228))

def blocks(a):
    return a.reshape(GH,T,GW,T).transpose(0,2,1,3).astype(np.float32)

def dct(a):
    return np.einsum("ij,...jk,lk->...il",D,blocks(a),D,optimize=True)

def idct(c):
    q=np.einsum("ji,...jk,kl->...il",D,c,D,optimize=True)
    return np.clip(q.transpose(0,2,1,3).reshape(H,W),0,255).astype(np.uint8)

def make_bits(seed):
    return np.random.default_rng(seed).integers(0,2,(len(COEFFS),GH,GW),dtype=np.uint8)

def encode(a,bits,step):
    c=dct(a)
    for n,(ky,kx) in enumerate(COEFFS):
        v=c[:,:,ky,kx]
        c[:,:,ky,kx]=(2*np.rint(v/(2*step))+bits[n])*step
    return idct(c)

def decode(a,step):
    c=dct(a)
    return np.stack([(np.rint(c[:,:,ky,kx]/step).astype(np.int64)&1).astype(np.uint8)
                     for ky,kx in COEFFS])

def run(cmd):
    return subprocess.run(cmd,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL).returncode==0

def main():
    p=argparse.ArgumentParser();p.add_argument("--out",default="v5-macrotile-probe");p.add_argument("--seed",type=int,default=20261212);args=p.parse_args()
    out=Path(args.out);out.mkdir(parents=True,exist_ok=True)
    base=art(args.seed);bits=make_bits(args.seed)
    result={"scheme":"24x24 macro-tile DCT-QIM, 16 bits/tile","tile_count":N,
            "raw_bytes_per_second_at_24fps":N*len(COEFFS)/8*24,
            "coefficients":[list(x) for x in COEFFS],"steps":{}}
    with tempfile.TemporaryDirectory() as td0:
        td=Path(td0)
        for step in STEPS:
            coded=encode(base,bits,step)
            if step==36:
                Image.fromarray(base).save(out/"reference.png")
                Image.fromarray(coded).save(out/"macrotile-master.png")
            frame=td/"frame.png";Image.fromarray(coded).save(frame)
            inp=td/"input.mp4"
            if not run(["ffmpeg","-y","-v","error","-loop","1","-i",str(frame),"-t","1","-r","24","-c:v","libx264","-pix_fmt","yuv420p",str(inp)]):
                raise RuntimeError("source clip creation failed")
            prof={"pristine":int(np.count_nonzero(decode(coded,step)!=bits))}
            for name,opts,sz in [
              ("h264_1080p_2m",["-c:v","libx264","-b:v","2M","-pix_fmt","yuv420p"],(W,H)),
              ("h264_720p_900k",["-vf","scale=1280:720:flags=lanczos","-c:v","libx264","-b:v","900k","-pix_fmt","yuv420p"],(1280,720)),
              ("vp9_1080p_2m",["-c:v","libvpx-vp9","-b:v","2M","-pix_fmt","yuv420p"],(W,H))]:
                dst=td/(name+".mp4")
                if not run(["ffmpeg","-y","-v","error","-i",str(inp),*opts,"-frames:v","1",str(dst)]):
                    prof[name]={"skipped":True};continue
                raw=subprocess.check_output(["ffmpeg","-v","error","-i",str(dst),"-frames:v","1","-f","rawvideo","-pix_fmt","gray","-"])
                got=np.frombuffer(raw,np.uint8).reshape(sz[1],sz[0])
                if sz==(1280,720):
                    # 24 source pixels map exactly to 16 output pixels.
                    tiles=got.reshape(GH,16,GW,16).transpose(0,2,1,3)
                    up=np.asarray([[np.asarray(Image.fromarray(tile).resize((T,T),Image.Resampling.BICUBIC))
                                    for tile in row] for row in tiles],dtype=np.uint8)
                    sample=up.transpose(0,2,1,3).reshape(H,W)
                else: sample=got
                dec=decode(sample,step)
                errors=int(np.count_nonzero(dec!=bits))
                prof[name]={"bit_errors":errors,"bit_error_rate":errors/(len(COEFFS)*N)}
            result["steps"][str(int(step))]=prof
    (out/"results.json").write_text(json.dumps(result,indent=2)+"\n")
    print(json.dumps(result,indent=2))
if __name__=="__main__":main()
