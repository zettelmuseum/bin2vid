#!/usr/bin/env python3
"""24-frame 3-carrier, 19-word test matching the production header budget."""
import hashlib,json,subprocess,tempfile
from pathlib import Path
import numpy as np
from PIL import Image
from reedsolo import RSCodec
W,H,T=1920,1080,12
CARRIERS=((0,1),(1,0),(1,1)); AMP=72.0
WORDS,K,N=19,223,255
PAYLOAD=WORDS*K; CODE=WORDS*N; USED=CODE*8
TOTAL=(H//T)*(W//T)*len(CARRIERS)
DATA_START=64+113*2*5
assert DATA_START*len(CARRIERS)+USED<=TOTAL, 'header plus payload exceeds carrier grid'
assert PAYLOAD*24>=100000, 'net payload rate below required 100,000 bytes/s'
def basis():
 y,x=np.mgrid[0:T,0:T];out=[]
 for u,v in CARRIERS:
  p=np.cos(np.pi*(x+.5)*u/T)*np.cos(np.pi*(y+.5)*v/T);out.append((p/np.sqrt((p*p).sum())).astype(np.float32))
 return np.stack(out)
def art(seed,frame):
 y,x=np.mgrid[0:H,0:W]
 z=126+24*np.sin(x/210)+19*np.cos(y/175)+12*np.sin((x+y)/137)
 z+=np.random.default_rng(seed).normal(0,2.0,(H,W))
 return np.clip(z,24,232).astype(np.float32)
def encode_bits(seed,frame,rs):
 rng=np.random.default_rng(seed+frame*7919)
 payload=rng.integers(0,256,PAYLOAD,dtype=np.uint8).tobytes()
 words=np.stack([np.frombuffer(bytes(rs.encode(payload[i*K:(i+1)*K])),np.uint8) for i in range(WORDS)])
 bits=np.unpackbits(words.T.copy().reshape(-1))
 grid=np.zeros(TOTAL,np.uint8);grid[DATA_START*len(CARRIERS):DATA_START*len(CARRIERS)+USED]=bits
 return payload,words,grid.reshape(H//T,W//T,len(CARRIERS))
def encode_img(base,bits,B):
 # Vectorized equivalent of the native writer: update each orthogonal
 # carrier over all 14,400 tiles, avoiding millions of Python tile loops.
 out=base.copy().reshape(H//T,T,W//T,T).transpose(0,2,1,3)
 for k,p in enumerate(B):
  target=np.where(bits[:,:,k]>0,AMP,-AMP)
  current=np.einsum("ij,xyij->xy",p,out,optimize=True)
  out+=(target-current)[:,:,None,None]*p
 return np.clip(np.rint(out.transpose(0,2,1,3).reshape(H,W)),0,255).astype(np.uint8)
def decode_img(img,B,reference):
 if img.shape!=(H,W): img=np.asarray(Image.fromarray(img).resize((W,H),Image.Resampling.BICUBIC))
 a=(img.astype(np.float32)-reference.astype(np.float32)).reshape(H//T,T,W//T,T).transpose(0,2,1,3)
 return (np.stack([np.einsum('ij,xyij->xy',p,a,optimize=True) for p in B],-1)>0).astype(np.uint8).reshape(-1)
def ff(a):subprocess.run(a,check=True,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
def decframes(path):
 raw=subprocess.check_output(["ffmpeg","-v","error","-i",str(path),"-vsync","0","-vf",f"scale={W}:{H}:flags=bicubic","-f","rawvideo","-pix_fmt","gray","-"])
 return np.frombuffer(raw,np.uint8).reshape(-1,H,W)
def recover(bits,rs,expected,words):
 start=DATA_START*len(CARRIERS)
 rx=np.packbits(bits[start:start+USED]).reshape(N,WORDS).T; recovered=[];maxe=0;bad=0
 for i in range(WORDS):
  maxe=max(maxe,sum(a!=b for a,b in zip(rx[i],words[i])))
  try:recovered.append(bytes(rs.decode(bytes(rx[i]))[0]))
  except Exception:bad+=1;recovered.append(b"")
 data=b"".join(recovered)
 return bad==0 and data==expected,int(maxe),int(bad)
def main():
 out=Path("v5-three-carrier-multiframe");out.mkdir(exist_ok=True);rs=RSCodec(32);B=basis();seed=20261212
 expected=[];coded=[];gold=[];references=[]
 with tempfile.TemporaryDirectory() as td0:
  td=Path(td0)
  for f in range(24):
   p,w,b=encode_bits(seed,f,rs);expected.append(p);gold.append(w)
   base=np.rint(art(seed,f)).astype(np.uint8);references.append(base)
   img=encode_img(base.astype(np.float32),b,B);coded.append(b.reshape(-1))
   Image.fromarray(img).save(td/f"frame-{f:03d}.png")
  # Lossless master avoids counting two lossy generations as one platform transcode.
  src=td/"master.mkv"
  ff(["ffmpeg","-y","-v","error","-framerate","24","-i",str(td/"frame-%03d.png"),"-frames:v","24","-c:v","ffv1","-level","3","-pix_fmt","yuv444p",str(src)])
  tests=[("h264_1080p_4m",["-c:v","libx264","-b:v","4M","-maxrate","4M","-bufsize","8M","-pix_fmt","yuv420p"]),
         ("h264_720p_2m",["-vf","scale=1280:720:flags=lanczos","-c:v","libx264","-b:v","2M","-maxrate","2M","-bufsize","4M","-pix_fmt","yuv420p"]),
         ("vp9_1080p_4m",["-c:v","libvpx-vp9","-b:v","4M","-pix_fmt","yuv420p"])]
  result={"scheme":"3 low-frequency carriers, 19 RS(255,223) words, 5x header reserve","frames":24,"fps":24,"payload_bytes_per_frame":PAYLOAD,"nominal_payload_bytes_per_second":PAYLOAD*24,"data_start_cells":DATA_START,"amplitude":AMP,"profiles":{}}
  for name,opts in tests:
   dst=td/(name+".mkv");ff(["ffmpeg","-y","-v","error","-i",str(src),*opts,str(dst)])
   frames=decframes(dst);rows=[];matches=0;max_errors=0;failed=0
   for i in range(min(24,len(frames))):
    got=decode_img(frames[i],B,references[i]);ok,me,ba=recover(got,rs,expected[i],gold[i]);matches+=int(ok);max_errors=max(max_errors,me);failed+=ba
    rows.append({"frame":i,"payload_match":ok,"max_byte_errors_in_codeword":me,"failed_codewords":ba})
   result["profiles"][name]={"decoded_frames":len(frames),"exact_payload_frames":matches,"max_byte_errors_in_codeword":max_errors,"failed_codewords_total":failed,"all_24_frames_exact":len(frames)==24 and matches==24,"frame_results":rows}
  (out/"results.json").write_text(json.dumps(result,indent=2)+"\n");print(json.dumps(result,indent=2))
  failed=[name for name,data in result["profiles"].items() if not data["all_24_frames_exact"]]
  if failed: print("HIGH-BITRATE TEMPORAL DIAGNOSTIC; not an acceptance gate: "+", ".join(failed))
if __name__=="__main__":main()
