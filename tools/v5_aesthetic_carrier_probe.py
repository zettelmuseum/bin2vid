#!/usr/bin/env python3
"""Aesthetic full-frame carrier probe: saturated artwork + foreground quote + 12px data tiles."""
import json, subprocess, tempfile
from pathlib import Path
import numpy as np
from PIL import Image, ImageDraw, ImageFont
from reedsolo import RSCodec

W,H,T=1920,1080,12
CARRIERS=((0,1),(1,0),(1,1),(0,2)); AMP=52.0
WORDS,K,N=25,223,255
PAYLOAD=WORDS*K; USED=WORDS*N*8; TOTAL=(H//T)*(W//T)*4
FRAMES=24
DATA_START=64+(113*2*5)  # 64 pilots + 5 copies of 226 header symbols

def basis():
 y,x=np.mgrid[0:T,0:T]; out=[]
 for u,v in CARRIERS:
  p=np.cos(np.pi*(x+.5)*u/T)*np.cos(np.pi*(y+.5)*v/T)
  out.append((p/np.sqrt((p*p).sum())).astype(np.float32))
 return np.stack(out)

def artwork(seed):
 rng=np.random.default_rng(seed)
 y,x=np.mgrid[0:H,0:W]
 # Broad, smooth, full-bleed color fields; each seed creates a different composition.
 phase=rng.random()*6.28
 a=0.5+0.5*np.sin(x/260+y/410+phase)
 b=0.5+0.5*np.cos(x/510-y/230+phase*1.7)
 c=0.5+0.5*np.sin((x+y)/175+phase*2.1)
 rgb=np.empty((H,W,3),np.float32)
 palette=rng.uniform(35,220,(3,3))
 for ch in range(3): rgb[:,:,ch]=palette[0,ch]*a+palette[1,ch]*b+palette[2,ch]*c
 # Add a few broad flowing ribbons.
 im=Image.fromarray(np.uint8(np.clip(rgb,0,255)),"RGB")
 d=ImageDraw.Draw(im,"RGBA")
 for i in range(8):
  x0=int(rng.integers(-300,1500)); y0=int(rng.integers(0,H))
  x1=int(rng.integers(400,2200)); y1=int(rng.integers(0,H))
  col=tuple(int(v) for v in rng.integers(100,256,3))+(int(rng.integers(18,55)),)
  d.arc((min(x0,x1),min(y0,y1),max(x0,x1),max(y0,y1)),0,360,fill=col,width=int(rng.integers(12,65)))
 # High contrast, readable quote panel.
 d.rounded_rectangle((130,330,1790,750),radius=52,fill=(10,12,24,165),outline=(255,235,205,190),width=3)
 font_path="/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"
 font=ImageFont.truetype(font_path,86)
 quote="MAKE ROOM FOR THE UNKNOWN"
 box=d.textbbox((0,0),quote,font=font,stroke_width=2)
 d.text(((W-(box[2]-box[0]))//2,(H-(box[3]-box[1]))//2),quote,font=font,fill=(255,226,180,255),stroke_width=3,stroke_fill=(25,18,35,255))
 return np.asarray(im).astype(np.float32)

def embed(rgb, bits, B):
 # Modulate luma with four orthogonal low-frequency carriers per 12px tile.
 lum=0.299*rgb[:,:,0]+0.587*rgb[:,:,1]+0.114*rgb[:,:,2]
 tiles=lum.reshape(H//T,T,W//T,T).transpose(0,2,1,3)
 grid=np.zeros(TOTAL,np.uint8)
 start=DATA_START*4
 grid[start:start+USED]=bits
 syms=grid.reshape(H//T,W//T,4)
 for k,p in enumerate(B):
  target=np.where(syms[:,:,k]>0,AMP,-AMP)
  cur=np.einsum("ij,xyij->xy",p,tiles,optimize=True)
  tiles+=(target-cur)[:,:,None,None]*p
 delta=tiles.transpose(0,2,1,3).reshape(H,W)-lum
 out=np.clip(rgb+delta[:,:,None],0,255).astype(np.uint8)
 return out

def native_luma(rgb):
 # Exact integer luma expression used by frame_writer.cpp/nativeSample.
 a=np.asarray(rgb,dtype=np.uint16)
 return ((77*a[:,:,0]+150*a[:,:,1]+29*a[:,:,2])>>8).astype(np.float32)

def decode(img,reference,B):
 # Match NativeFrameReader: Android bilinear bitmap normalization, then
 # integer RGB luma difference against the exact per-video reference.
 normalized=np.asarray(Image.fromarray(img).resize((W,H),Image.Resampling.BILINEAR))
 gray=native_luma(normalized)
 ref=native_luma(reference)
 residual=gray-ref
 a=residual.reshape(H//T,T,W//T,T).transpose(0,2,1,3)
 recovered=(np.stack([np.einsum("ij,xyij->xy",p,a,optimize=True) for p in B],-1)>0).astype(np.uint8).reshape(-1)
 start=DATA_START*4
 return recovered[start:start+USED]

def ff(args): subprocess.run(args,check=True,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
def recover(bits,rs,expected):
 nibble_values=np.sum(bits.reshape(-1,4)*(1<<np.arange(4)),axis=1).reshape(N*2,WORDS)
 codewords=((nibble_values[0::2]<<4)|nibble_values[1::2]).T
 rx=codewords; out=[]
 for i in range(WORDS):
  try: out.append(bytes(rs.decode(bytes(rx[i]))[0]))
  except Exception: return False
 return b"".join(out)==expected

def main():
 out=Path("v5-aesthetic-carrier"); out.mkdir(exist_ok=True)
 rs=RSCodec(32); B=basis(); seed=20261212; payloads=[]
 with tempfile.TemporaryDirectory() as td0:
  td=Path(td0)
  reference=artwork(seed).astype(np.uint8)
  for f in range(FRAMES):
   rng=np.random.default_rng(seed+f*7919)
   payload=rng.integers(0,256,PAYLOAD,dtype=np.uint8).tobytes(); payloads.append(payload)
   code=np.stack([np.frombuffer(bytes(rs.encode(payload[i*K:(i+1)*K])),np.uint8) for i in range(WORDS)])
   # Match FramePacketCodec: high/low nibble index first, then word index.
   nibbles=np.empty((N*2,WORDS),dtype=np.uint8)
   nibbles[0::2]=code.T>>4
   nibbles[1::2]=code.T&15
   # NativeFrameWriter maps carrier k to symbol bit (1 << k): LSB first.
   bits=((nibbles.reshape(-1,1)>>np.arange(4))&1).astype(np.uint8).reshape(-1)
   rgb=reference.astype(np.float32)
   frame=embed(rgb,bits,B)
   Image.fromarray(frame).save(td/f"f-{f:03d}.png")
  master=td/"master.mkv"
  ff(["ffmpeg","-y","-v","error","-framerate","24","-i",str(td/"f-%03d.png"),"-frames:v",str(FRAMES),"-c:v","ffv1","-level","3","-pix_fmt","yuv444p",str(master)])
  profiles={
   "h264_12m_ip":["-c:v","libx264","-b:v","12M","-maxrate","12M","-bufsize","24M","-g","48","-pix_fmt","yuv420p"],
   "vp9_8m_all_i":["-c:v","libvpx-vp9","-b:v","8M","-g","1","-pix_fmt","yuv420p"],
   "h264_12m_ip_720p":["-vf","scale=1280:720:flags=lanczos","-c:v","libx264","-b:v","12M","-maxrate","12M","-bufsize","24M","-g","48","-pix_fmt","yuv420p"],
   "vp9_8m_all_i_720p":["-vf","scale=1280:720:flags=lanczos","-c:v","libvpx-vp9","-b:v","8M","-g","1","-pix_fmt","yuv420p"]}
  result={"payload_bytes_per_frame":PAYLOAD,"nominal_bytes_per_second":PAYLOAD*24,"matches_android_packet_layout":True,"android_words_per_frame":WORDS,"android_data_start_cells":DATA_START,"nibble_order":"high/low nibble index, then word index; each symbol uses 4 LSB-first carrier bits","quote_overlay":"large centered foreground panel","downscale_test":"720p 1280x720 encode, then decoder-style upscale to 1920x1080 before tile correlation","profiles":{}}
  for name,opts in profiles.items():
   dst=td/(name+".mkv"); ff(["ffmpeg","-y","-v","error","-i",str(master),*opts,str(dst)])
   raw=subprocess.check_output(["ffmpeg","-v","error","-i",str(dst),"-vsync","0","-vf",f"scale={W}:{H}:flags=bicubic","-f","rawvideo","-pix_fmt","rgb24","-"])
   frames=np.frombuffer(raw,np.uint8).reshape(-1,H,W,3)
   good=0
   for i,fr in enumerate(frames[:FRAMES]): good+=int(recover(decode(fr,artwork(seed).astype(np.uint8),B),rs,payloads[i]))
   result["profiles"][name]={"decoded_frames":len(frames),"exact_frames":good,"all_exact":good==FRAMES}
  Image.fromarray(frame).save(out/"sample.png")
  (out/"results.json").write_text(json.dumps(result,indent=2)+"\n")
  print(json.dumps(result,indent=2))
  failed=[name for name,data in result["profiles"].items() if not data["all_exact"]]
  if failed: raise SystemExit("Aesthetic carrier exact recovery failed for profiles: "+", ".join(failed))
if __name__=="__main__": main()
