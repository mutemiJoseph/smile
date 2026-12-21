#!/usr/bin/env python3
"""Install generated icon layers into app/src/main/res.

Background and monochrome are emitted as VECTOR drawables (a few hundred bytes,
resolution independent). Only the photographic foreground needs to be raster,
and that ships as WebP.
"""
from PIL import Image, ImageDraw
import os

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC  = os.path.join(ROOT, "icon-build")
RES  = os.path.join(ROOT, "app/src/main/res")

ADAPTIVE = {"mdpi":108, "hdpi":162, "xhdpi":216, "xxhdpi":324, "xxxhdpi":432}
LEGACY   = {"mdpi":48,  "hdpi":72,  "xhdpi":96,  "xxhdpi":144, "xxxhdpi":192}
BODY_DP  = 57.0

def d(p):
    os.makedirs(p, exist_ok=True); return p

def circle(cx, cy, r):
    return (f"M{cx-r:.2f},{cy:.2f} a{r:.2f},{r:.2f} 0 1,0 {2*r:.2f},0 "
            f"a{r:.2f},{r:.2f} 0 1,0 {-2*r:.2f},0 Z")

def rounded_rect(x, y, w, h, r):
    return (f"M{x+r:.2f},{y:.2f} H{x+w-r:.2f} A{r:.2f},{r:.2f} 0 0,1 {x+w:.2f},{y+r:.2f} "
            f"V{y+h-r:.2f} A{r:.2f},{r:.2f} 0 0,1 {x+w-r:.2f},{y+h:.2f} "
            f"H{x+r:.2f} A{r:.2f},{r:.2f} 0 0,1 {x:.2f},{y+h-r:.2f} "
            f"V{y+r:.2f} A{r:.2f},{r:.2f} 0 0,1 {x+r:.2f},{y:.2f} Z")

def monochrome_vector():
    s = BODY_DP; x0 = y0 = (108 - s) / 2
    cx = x0 + s*0.50
    parts = [rounded_rect(x0, y0, s, s, s*0.23)]
    parts += [circle(cx, y0+s*0.33, s*0.205), circle(cx, y0+s*0.33, s*0.150)]
    parts += [circle(cx, y0+s*0.69, s*0.255), circle(cx, y0+s*0.69, s*0.195),
              circle(cx, y0+s*0.69, s*0.085)]
    for sx in (-1, 1):
        parts.append(circle(cx + sx*s*0.345, y0+s*0.51, s*0.055))
    return f'''<?xml version="1.0" encoding="utf-8"?>
<!-- Purpose-drawn TLR silhouette. Auto-thresholding the leather texture of the
     source render produces noise, so the themed-icon layer is drawn instead. -->
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="108dp" android:height="108dp"
    android:viewportWidth="108" android:viewportHeight="108">
    <path
        android:fillColor="#FFFFFF"
        android:fillType="evenOdd"
        android:pathData="{' '.join(parts)}" />
</vector>
'''

BACKGROUND = '''<?xml version="1.0" encoding="utf-8"?>
<!-- Warm bone radial. The source camera body is near-black, so a light ground
     keeps the icon from vanishing on dark wallpapers and dark launchers. -->
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="108dp" android:height="108dp"
    android:viewportWidth="108" android:viewportHeight="108">
    <path android:pathData="M0,0h108v108h-108z">
        <aapt:attr xmlns:aapt="http://schemas.android.com/aapt" name="android:fillColor">
            <gradient
                android:type="radial"
                android:centerX="54" android:centerY="50" android:gradientRadius="78"
                android:startColor="#F6F0E6"
                android:centerColor="#F0E7D8"
                android:endColor="#CEBEA7" />
        </aapt:attr>
    </path>
</vector>
'''

ADAPTIVE_XML = '''<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@drawable/ic_launcher_background" />
    <foreground android:drawable="@mipmap/ic_launcher_foreground" />
    <monochrome android:drawable="@drawable/ic_launcher_monochrome" />
</adaptive-icon>
'''

def main():
    d(os.path.join(RES, "drawable"))
    open(os.path.join(RES,"drawable/ic_launcher_monochrome.xml"),"w").write(monochrome_vector())
    open(os.path.join(RES,"drawable/ic_launcher_background.xml"),"w").write(BACKGROUND)

    d(os.path.join(RES,"mipmap-anydpi-v26"))
    for n in ("ic_launcher.xml","ic_launcher_round.xml"):
        open(os.path.join(RES,"mipmap-anydpi-v26",n),"w").write(ADAPTIVE_XML)

    fg  = Image.open(os.path.join(SRC,"ic_launcher_foreground.png")).convert("RGBA")
    leg = Image.open(os.path.join(SRC,"ic_launcher_xxxhdpi.png")).convert("RGB")

    total = 0
    for dens, px in ADAPTIVE.items():
        p = os.path.join(d(os.path.join(RES, f"mipmap-{dens}")), "ic_launcher_foreground.webp")
        fg.resize((px,px), Image.LANCZOS).save(p, "WEBP", quality=92, method=6)
        total += os.path.getsize(p)

    for dens, px in LEGACY.items():
        out = os.path.join(RES, f"mipmap-{dens}")
        sq = leg.resize((px,px), Image.LANCZOS)
        p1 = os.path.join(out,"ic_launcher.webp"); sq.save(p1,"WEBP",quality=90,method=6)
        m = Image.new("L",(px*4,px*4),0)
        ImageDraw.Draw(m).ellipse([0,0,px*4-1,px*4-1], fill=255)
        rnd = Image.new("RGBA",(px,px),(0,0,0,0))
        rnd.paste(sq, (0,0), m.resize((px,px), Image.LANCZOS))
        p2 = os.path.join(out,"ic_launcher_round.webp"); rnd.save(p2,"WEBP",quality=90,method=6)
        total += os.path.getsize(p1) + os.path.getsize(p2)

    print(f"installed into {RES}")
    print(f"total raster icon payload: {total/1024:.1f} KB")

main()
