#!/usr/bin/env python3
"""Generate a visual stress gallery: seeded artwork + large quote + full-frame carrier."""
import argparse, random
from pathlib import Path
import numpy as np
from PIL import Image, ImageDraw, ImageFont, ImageFilter
from v5_carrier_probe import W, H, N, AMP, make_symbols, encode

PALETTES = [
    ((9, 20, 42), (22, 126, 145), (240, 178, 91), (244, 225, 190)),
    ((35, 15, 54), (119, 53, 117), (237, 105, 89), (255, 207, 142)),
    ((7, 45, 37), (38, 119, 91), (193, 174, 101), (229, 224, 185)),
    ((27, 35, 72), (65, 92, 155), (173, 119, 161), (238, 210, 194)),
]

def font(size, bold=False):
    paths = ["/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf" if bold else
             "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf"]
    for p in paths:
        try: return ImageFont.truetype(p, size)
        except OSError: pass
    return ImageFont.load_default()

def make_art(seed, quote):
    rng = random.Random(seed)
    c0,c1,c2,c3 = PALETTES[seed % len(PALETTES)]
    y,x = np.mgrid[0:H,0:W]
    t = (0.5 + 0.22*np.sin(x/(190+rng.randrange(100)) + y/310)
         + 0.18*np.cos(y/(130+rng.randrange(100)) - x/430)
         + 0.10*np.sin((x+y)/95))
    t = np.clip(t,0,1)
    a=np.array(c0,dtype=np.float32); b=np.array(c1,dtype=np.float32)
    rgb=a[None,None,:]*(1-t[:,:,None])+b[None,None,:]*t[:,:,None]
    im=Image.fromarray(np.uint8(np.clip(rgb,0,255)),"RGB")
    d=ImageDraw.Draw(im,"RGBA")
    # Large overlapping organic forms, varied per seed.
    for i in range(34):
        cx=rng.randrange(-250,W+250); cy=rng.randrange(-180,H+180)
        rx=rng.randrange(90,470); ry=rng.randrange(45,260)
        col=(*rng.choice([c1,c2,c3]),rng.randrange(18,68))
        d.ellipse((cx-rx,cy-ry,cx+rx,cy+ry),fill=col)
    # Fine, flowing contour strokes rather than a regular grid.
    for i in range(95):
        y0=rng.randrange(-100,H+100); phase=rng.random()*6.28
        pts=[]
        for xx in range(-20,W+40,24):
            yy=y0+int(35*np.sin(xx/170+phase)+18*np.sin(xx/61+phase*1.7))
            pts.append((xx,yy))
        d.line(pts,fill=(*c3,rng.randrange(12,48)),width=rng.randrange(1,4))
    im=im.filter(ImageFilter.GaussianBlur(2.2))
    # Add a fine organic grain; it is part of the known reference artwork.
    arr=np.asarray(im).astype(np.int16)
    noise=np.random.default_rng(seed).normal(0,3.2,(H,W,1))
    arr=np.clip(arr+noise,0,255).astype(np.uint8)
    im=Image.fromarray(arr,"RGB")
    # Translucent dark/light backing helps quote contrast without reserving data area.
    overlay=Image.new("RGBA",(W,H),(0,0,0,0)); od=ImageDraw.Draw(overlay)
    od.rounded_rectangle((145,345,1775,735),radius=58,fill=(4,9,20,105),outline=(*c3,110),width=3)
    im=Image.alpha_composite(im.convert("RGBA"),overlay)
    draw=ImageDraw.Draw(im)
    lines=quote.split("\\n")
    fs=112 if max(map(len,lines))<25 else 88
    f=font(fs,True)
    while fs>54 and max(draw.textbbox((0,0),s,font=f)[2] for s in lines)>1450:
        fs-=4; f=font(fs,True)
    heights=[draw.textbbox((0,0),s,font=f)[3] for s in lines]
    yy=(H-sum(heights)-28*(len(lines)-1))//2
    for line,hh in zip(lines,heights):
        box=draw.textbbox((0,0),line,font=f,stroke_width=2)
        xx=(W-(box[2]-box[0]))//2
        draw.text((xx,yy),line,font=f,fill=(*c3,255),stroke_width=2,stroke_fill=(8,12,25,220))
        yy+=hh+28
    return im.convert("RGB")

def main():
    ap=argparse.ArgumentParser()
    ap.add_argument("--out",default="v5-art-gallery")
    args=ap.parse_args()
    out=Path(args.out); out.mkdir(parents=True,exist_ok=True)
    quotes=["MAKE ROOM FOR\nTHE UNKNOWN","STAY CURIOUS\nKEEP MOVING","BREATHE DEEP\nBEGIN AGAIN","NOTHING IS\nEVER FINISHED"]
    for seed,quote in enumerate(quotes,101):
        art=make_art(seed,quote)
        rgb=np.asarray(art).astype(np.int16)
        lum=np.asarray(art.convert("L"),dtype=np.float32)
        sym=make_symbols(seed)
        coded=encode(lum,sym).astype(np.int16)
        delta=(coded-lum.astype(np.int16))[:,:,None]
        result=np.uint8(np.clip(rgb+delta,0,255))
        Image.fromarray(result,"RGB").save(out/f"art-{seed}.jpg",quality=95,subsampling=0)
        art.save(out/f"reference-{seed}.png")
    print(f"Generated {len(quotes)} seeded artwork/quote samples at carrier amplitude {AMP}.")
if __name__=="__main__": main()
