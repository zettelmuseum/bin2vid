#!/usr/bin/env python3
"""24-frame lossless-master probe: isolate temporal prediction from source loss."""
import json,subprocess,tempfile
from pathlib import Path
import numpy as np
from PIL import Image
from reedsolo import RSCodec
W,H,T=1920,1080,12
CARRIERS=((0,1),(1,0),(1,1),(0,2)); AMP=52.0
WORDS,K,N=28,223,255
PAYLOAD=WORDS*K; USED=WORDS*N*8; TOTAL=(H//T)*(W//T)*4
def basis():
 y,x=np.mgrid[0:T,0:T]; out=[]
 for u,v in CARRIERS:
  p=np.cos(np.pi*(x+.5)*u/T)*np.cos(np.pi*(y+.5)*v/T)
  out.append((p/np.sqrt((p*p).sum())).astype(np.float32))
 return np.stack(out)
def art(seed):
 y,x=np.mgrid[0:H,0:W]
 z=126+24*np.sin(x/210)+19*np.cos(y/175)+12*np.sin((x+y)/137)
 z+=np.random.default_rng(seed).normal(0,2.0,(H,W))
 return np.clip(z,24,232).astype(np.float32)
def encode(seed,f,rs,B):
 rng=np.random.default_rng(seed+f*7919)
 payload=rng.integers(0,256,PAYLOAD,dtype=np.uint8).tobytes()
 words=np.stack([np.frombuffer(bytes(rs.encode(payload[i*K:(i+1)*K])),np.uint8) for i in range(WORDS)])
 bits=np.unpackbits(words.T.copy().reshape(-1))
 grid=np.zeros(TOTAL,np.uint8);grid[:USED]=bits
 out=art(seed).copy().reshape(H//T,T,W//T,T).transpose(0,2,1,3)
 for k,p in enumerate(B):
  target=np.where(grid.reshape(H//T,W//T,4)[:,:,k]>0,AMP,-AMP)
  cur=np.einsum('ij,xyij->xy',p,out,optimize=True)
  out+=(target-cur)[:,:,None,None]*p
 img=out.transpose(0,2,1,3).reshape(H,W)
 return payload,words,np.clip(np.rint(img),0,255).astype(np.uint8)
def decode(img,B):
 if img.shape!=(H,W): img=np.asarray(Image.fromarray(img).resize((W,H),Image.Resampling.BICUBIC))
 a=img.astype(np.float32).reshape(H//T,T,W//T,T).transpose(0,2,1,3)
 return (np.stack([np.einsum('ij,xyij->xy',p,a,optimize=True) for p in B],-1)>0).astype(np.uint8).reshape(-1)
def ff(a): subprocess.run(a,check=True,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
def frames(path):
 raw=subprocess.check_output(["ffmpeg","-v","error","-i",str(path),"-vsync","0","-vf",f"scale={W}:{H}:flags=bicubic","-f","rawvideo","-pix_fmt","gray","-"])
 return np.frombuffer(raw,np.uint8).reshape(-1,H,W)
def recover(bits,rs,expected,words):
 rx=np.packbits(bits[:USED]).reshape(N,WORDS).T; recovered=[]; bad=0; maxe=0
 for i in range(WORDS):
  maxe=max(maxe,sum(a!=b for a,b in zip(rx[i],words[i])))
  try: recovered.append(bytes(rs.decode(bytes(rx[i]))[0]))
  except Exception: bad+=1; recovered.append(b"")
 return bad==0 and b"".join(recovered)==expected,maxe,bad
def main():
 out=Path("v5-tile12-multiframe-v4");out.mkdir(exist_ok=True)
 rs=RSCodec(32); B=basis(); seed=20261212; expected=[]; words=[]
 with tempfile.TemporaryDirectory() as td0:
  td=Path(td0)
  for f in range(48):
   p,w,img=encode(seed,f,rs,B); expected.append(p); words.append(w)
   Image.fromarray(img).save(td/f"f-{f:03d}.png")
  master=td/"master.mkv"
  ff(["ffmpeg","-y","-v","error","-framerate","24","-i",str(td/"f-%03d.png"),"-frames:v","48","-c:v","ffv1","-level","3","-pix_fmt","yuv444p",str(master)])
  profiles=[
   ("h264_8m_all_i",["-c:v","libx264","-b:v","8M","-maxrate","8M","-bufsize","16M","-g","1","-pix_fmt","yuv420p"]),
   ("h264_10m_all_i",["-c:v","libx264","-b:v","10M","-maxrate","10M","-bufsize","20M","-g","1","-pix_fmt","yuv420p"]),
   ("h264_12m_all_i",["-c:v","libx264","-b:v","12M","-maxrate","12M","-bufsize","24M","-g","1","-pix_fmt","yuv420p"]),
   ("h264_12m_ip",["-c:v","libx264","-b:v","12M","-maxrate","12M","-bufsize","24M","-g","48","-pix_fmt","yuv420p"]),
   ("h264_16m_ip",["-c:v","libx264","-b:v","16M","-maxrate","16M","-bufsize","32M","-g","48","-pix_fmt","yuv420p"]),
   ("vp9_8m_all_i",["-c:v","libvpx-vp9","-b:v","8M","-g","1","-pix_fmt","yuv420p"]),
   ("vp9_8m_ip",["-c:v","libvpx-vp9","-b:v","8M","-g","240","-pix_fmt","yuv420p"])]
  result={"frames":48,"fps":24,"payload_bytes_per_frame":PAYLOAD,"nominal_payload_bytes_per_second":PAYLOAD*24,"master":"FFV1 lossless yuv444p","profiles":{}}
  for name,opts in profiles:
   dst=td/(name+".mkv"); ff(["ffmpeg","-y","-v","error","-i",str(master),*opts,str(dst)])
   decoded=frames(dst); rows=[]; good=0; maxe=0; badtotal=0
   for i in range(min(48,len(decoded))):
    ok,me,ba=recover(decode(decoded[i],B),rs,expected[i],words[i])
    good+=int(ok);maxe=max(maxe,int(me));badtotal+=int(ba)
    rows.append({"frame":i,"payload_match":ok,"max_byte_errors":int(me),"failed_codewords":int(ba)})
   result["profiles"][name]={"decoded_frames":len(decoded),"exact_payload_frames":good,"max_byte_errors":maxe,"failed_codewords_total":badtotal,"all_48_exact":len(decoded)==48 and good==48,"frame_results":rows}
  (out/"results.json").write_text(json.dumps(result,indent=2)+"\n")
  print(json.dumps(result,indent=2))
if __name__=="__main__": main()
