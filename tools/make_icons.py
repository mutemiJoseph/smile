#!/usr/bin/env python3
"""Generate the Android launcher icon set for smile from art/body_matte.png.

Adaptive icon geometry: layers are 108dp; the system masks to the central 72dp.
A circular mask is a 72dp-diameter circle, so square artwork sized to the full
72dp would have its corners clipped. We therefore size the camera body to ~62dp
and verify against real masks with --preview.
"""
from PIL import Image, ImageDraw, ImageFilter
import numpy as np, os, sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT  = os.path.join(ROOT, "icon-build")
os.makedirs(OUT, exist_ok=True)

DP        = 432          # 108dp @ xxxhdpi (4x)
BODY_DP   = 57           # body extent in dp, inside the 72dp mask
BODY_PX   = round(DP * BODY_DP / 108)

BONE_IN   = (242, 235, 223)
BONE_OUT  = (206, 190, 167)
MONO      = (0, 0, 0)

def body():
    im = Image.open(os.path.join(ROOT, "art", "body_matte.png")).convert("RGBA")
    return im.crop(im.getbbox())

def foreground():
    b = body()
    s = BODY_PX / max(b.size)
    b = b.resize((max(1,round(b.width*s)), max(1,round(b.height*s))), Image.LANCZOS)
    fg = Image.new("RGBA", (DP, DP), (0,0,0,0))
    # optical centring: nudge up slightly, the body is visually bottom-heavy
    fg.paste(b, ((DP-b.width)//2, (DP-b.height)//2 - round(DP*0.012)), b)
    return fg

def background():
    y,x = np.mgrid[0:DP,0:DP].astype(float)
    cx=cy=(DP-1)/2.0
    r = np.sqrt((x-cx)**2 + (y-cy)**2) / (DP*0.72)
    t = np.clip(r,0,1)[...,None]
    g = np.array(BONE_IN)[None,None,:]*(1-t) + np.array(BONE_OUT)[None,None,:]*t
    return Image.fromarray(g.astype(np.uint8), "RGB").convert("RGBA")

def monochrome():
    """Purpose-drawn TLR silhouette. Auto-thresholding the leather texture
    produces noise, so this is drawn rather than derived."""
    S = DP*4
    im = Image.new("L",(S,S),0); d = ImageDraw.Draw(im)
    side = round(S*BODY_DP/108); x0=(S-side)//2; y0=(S-side)//2
    d.rounded_rectangle([x0,y0,x0+side,y0+side], radius=round(side*0.23), fill=255)

    def ring(cx, cy, r_out, r_in, r_dot=None):
        d.ellipse([cx-r_out,cy-r_out,cx+r_out,cy+r_out], fill=0)
        d.ellipse([cx-r_in, cy-r_in, cx+r_in, cy+r_in ], fill=255)
        if r_dot:
            d.ellipse([cx-r_dot,cy-r_dot,cx+r_dot,cy+r_dot], fill=0)

    cx = x0 + side*0.50
    # viewing lens (upper, smaller) and taking lens (lower, larger)
    ring(cx, y0+side*0.33, side*0.205, side*0.150)
    ring(cx, y0+side*0.69, side*0.255, side*0.195, side*0.085)
    # focus knobs at the waist - breaks the figure-8 read and says "camera"
    for sx in (-1, 1):
        kx = cx + sx*side*0.345
        d.ellipse([kx-side*0.055, y0+side*0.455, kx+side*0.055, y0+side*0.565], fill=0)
    im = im.resize((DP,DP), Image.LANCZOS)
    out = Image.new("RGBA",(DP,DP),(0,0,0,0))
    out.paste(Image.new("RGBA",(DP,DP),MONO+(255,)), (0,0), im)
    return out

def legacy(fg, bg, px):
    """Pre-API-26 launchers get a full-bleed square, so we apply our own
    squircle and a contact shadow."""
    c = Image.alpha_composite(bg, fg)
    m = Image.new("L",(DP*4,DP*4),0)
    ImageDraw.Draw(m).rounded_rectangle([0,0,DP*4-1,DP*4-1], radius=round(DP*4*0.22), fill=255)
    m = m.resize((DP,DP), Image.LANCZOS)
    out = Image.new("RGBA",(DP,DP),(0,0,0,0)); out.paste(c,(0,0),m)
    return out.resize((px,px), Image.LANCZOS)

def main():
    fg, bg, mono = foreground(), background(), monochrome()
    fg.save(f"{OUT}/ic_launcher_foreground.png")
    bg.convert("RGB").save(f"{OUT}/ic_launcher_background.png")
    mono.save(f"{OUT}/ic_launcher_monochrome.png")
    for name,px in [("mdpi",48),("hdpi",72),("xhdpi",96),("xxhdpi",144),("xxxhdpi",192)]:
        legacy(fg,bg,px).convert("RGB").save(f"{OUT}/ic_launcher_{name}.png")
    print("wrote adaptive layers + legacy ladder to", OUT)

    if "--preview" in sys.argv:
        comp = Image.alpha_composite(bg, fg)
        masks = {}
        for label, mk in [("circle","c"),("squircle","s"),("rounded","r"),("square","q")]:
            m = Image.new("L",(DP*4,DP*4),0); d=ImageDraw.Draw(m)
            inner = round(DP*4*72/108); off=(DP*4-inner)//2
            box=[off,off,off+inner-1,off+inner-1]
            if mk=="c": d.ellipse(box, fill=255)
            elif mk=="s": d.rounded_rectangle(box, radius=round(inner*0.42), fill=255)
            elif mk=="r": d.rounded_rectangle(box, radius=round(inner*0.18), fill=255)
            else: d.rectangle(box, fill=255)
            masks[label]=m.resize((DP,DP), Image.LANCZOS)
        sizes=[192,96,48]
        sheet=Image.new("RGB",(len(masks)*200+40, len(sizes)*210+40),(250,250,250))
        for ci,(label,m) in enumerate(masks.items()):
            masked=Image.new("RGBA",(DP,DP),(0,0,0,0)); masked.paste(comp,(0,0),m)
            yy=20
            for px in sizes:
                tile=masked.resize((px,px),Image.LANCZOS)
                sheet.paste(tile, (20+ci*200+(200-px)//2, yy+(210-px)//2), tile)
                yy+=210
        sheet.save(f"{OUT}/preview_masks.png")
        mono.resize((192,192),Image.LANCZOS).save(f"{OUT}/preview_mono.png")
        print("wrote preview_masks.png, preview_mono.png")

main()
