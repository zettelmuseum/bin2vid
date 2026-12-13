#!/usr/bin/env python3
"""End-to-end RS(255,223) test over the 12px tile carrier.

28 RS codewords are byte-interleaved before modulation.  The 60 unused
carrier bytes are reserved for future framing/pilots.  A passing result
requires every codeword to decode and the recovered payload SHA-256 to match.
"""
import hashlib, json, subprocess, tempfile
from pathlib import Path
import numpy as np
from PIL import Image
from reedsolo import RSCodec

W,H,T=1920,1080,12
CARRIERS=((0,1),(1,0),(1,1),(0,2))
AMP=52.0
NWORDS=28
K=223
N=255
PAYLOAD_BYTES=NWORDS*K
CODE_BYTES=NWORDS*N
BITS_USED=CODE_BYTES*8
TOTAL_BITS=(H//T)*(W//T)*len(CARRIERS)
assert BITS_USED <= TOTAL_BITS

def basis():
    yy,xx=np.mgrid[0:T,0:T]
    out=[]
    for u,v in CARRIERS:
        p=np.cos(np.pi*(xx+.5)*u/T)*np.cos(np.pi*(yy+.5)*v/T)
        out.append((p/np.sqrt(np.sum(p*p))).astype(np.float32))
    return np.stack(out)

def artwork(seed):
    y,x=np.mgrid[0:H,0:W]
    z=126+24*np.sin(x/210)+19*np.cos(y/175)+12*np.sin((x+y)/137)
    z+=np.random.default_rng(seed).normal(0,2.0,(H,W))
    return np.clip(z,24,232).astype(np.float32)

def make_bits(seed,rs):
    rng=np.random.default_rng(seed^0x12DCC)
    payload=rng.integers(0,256,PAYLOAD_BYTES,dtype=np.uint8).tobytes()
    code=np.frombuffer(b''.join(bytes(rs.encode(payload[i*K:(i+1)*K])) for i in range(NWORDS)),np.uint8).reshape(NWORDS,N)
    # Byte-level block interleaving: consecutive transmitted bytes belong to different RS words.
    tx=code.T.copy().reshape(-1)
    bits=np.unpackbits(tx)
    allbits=np.zeros(TOTAL_BITS,dtype=np.uint8);allbits[:BITS_USED]=bits
    return payload,code,allbits.reshape(H//T,W//T,len(CARRIERS))

def encode(base,bits,B):
    out=base.copy()
    for ty in range(H//T):
      for tx in range(W//T):
        sl=np.s_[ty*T:(ty+1)*T,tx*T:(tx+1)*T]
        tile=out[sl]
        for k,b in enumerate(bits[ty,tx]):
          p=B[k];cur=float(np.sum(tile*p));target=(1.0 if b else -1.0)*AMP
          tile+=(target-cur)*p
        out[sl]=tile
    return np.clip(np.rint(out),0,255).astype(np.uint8)

def decode(img,B,reference):
    if img.shape!=(H,W):
        img=np.asarray(Image.fromarray(img).resize((W,H),Image.Resampling.BICUBIC))
    a=(img.astype(np.float32)-reference.astype(np.float32)).reshape(H//T,T,W//T,T).transpose(0,2,1,3)
    vals=np.stack([np.einsum('ij,xyij->xy',p,a,optimize=True) for p in B],axis=-1)
    return np.asarray(vals>0,dtype=np.uint8).reshape(-1)

def ff(args): subprocess.run(args,check=True,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
def readgray(path):
    raw=subprocess.check_output(["ffmpeg","-v","error","-i",str(path),"-frames:v","1","-vf",f"scale={W}:{H}:flags=bicubic","-f","rawvideo","-pix_fmt","gray","-"])
    return np.frombuffer(raw,np.uint8).reshape(H,W)

def recover(bits,rs,expected):
    rx=np.packbits(bits[:BITS_USED]).reshape(N, NWORDS).T
    good=0;maxerr=0;fail=[]
    recovered=[]
    for i in range(NWORDS):
        word=bytes(rx[i])
        errors=sum(a!=b for a,b in zip(word,bytes(expected[i])))
        maxerr=max(maxerr,errors)
        try:
            dec=rs.decode(word)[0]
            recovered.append(bytes(dec));good+=1
        except Exception:
            fail.append(i);recovered.append(b'')
    data=b''.join(recovered)
    return {"decoded_codewords":good,"failed_codewords":fail,"max_byte_errors_in_codeword":maxerr,
            "payload_sha256":hashlib.sha256(data).hexdigest() if good==NWORDS else None,
            "payload_match":good==NWORDS and data==expected_payload}

def main():
    out=Path("v5-tile12-fec");out.mkdir(exist_ok=True)
    rs=RSCodec(32);seed=20261212
    global expected_payload
    expected_payload,code,bits=make_bits(seed,rs)
    base=artwork(seed);B=basis()
    coded=encode(base,bits, B)
    pristine=decode(coded,B,base)
    results={"scheme":"12px low-frequency tile carrier + byte-interleaved RS(255,223)",
      "amplitude":AMP,"raw_carrier_bytes_per_second":TOTAL_BITS/8*24,
      "rs_payload_bytes_per_frame":PAYLOAD_BYTES,"rs_code_bytes_per_frame":CODE_BYTES,
      "unused_carrier_bits":TOTAL_BITS-BITS_USED,
      "net_payload_bytes_per_second_before_header":PAYLOAD_BYTES*24,
      "payload_sha256":hashlib.sha256(expected_payload).hexdigest(),"profiles":{}}
    with tempfile.TemporaryDirectory() as td0:
      td=Path(td0);p=td/"master.png";Image.fromarray(coded).save(p)
      results["profiles"]["pristine"]={"bit_errors":int(np.count_nonzero(pristine!=bits.reshape(-1))),**recover(pristine,rs,code)}
      src=td/"src.mp4"
      ff(["ffmpeg","-y","-v","error","-loop","1","-i",str(p),"-t","1","-r","24","-c:v","libx264","-pix_fmt","yuv420p",str(src)])
      tests=[
       ("h264_1080p_2m",["-c:v","libx264","-b:v","2M","-pix_fmt","yuv420p"]),
       ("h264_720p_900k",["-vf","scale=1280:720:flags=lanczos","-c:v","libx264","-b:v","900k","-pix_fmt","yuv420p"]),
       ("vp9_1080p_2m",["-c:v","libvpx-vp9","-b:v","2M","-pix_fmt","yuv420p"])]
      for name,opts in tests:
        dst=td/(name+".mp4");ff(["ffmpeg","-y","-v","error","-i",str(src),*opts,"-frames:v","1",str(dst)])
        got=decode(readgray(dst),B,base)
        results["profiles"][name]={"bit_errors":int(np.count_nonzero(got!=bits.reshape(-1))),**recover(got,rs,code)}
    (out/"results.json").write_text(json.dumps(results,indent=2)+"\n")
    print(json.dumps(results,indent=2))
    failed=[name for name,data in results["profiles"].items() if not data["payload_match"]]
    if failed: raise SystemExit("Exact RS payload recovery failed for profiles: "+", ".join(failed))
if __name__=="__main__":main()
