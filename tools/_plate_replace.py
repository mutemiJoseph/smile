from PIL import Image, ImageDraw, ImageFont, ImageFilter
import numpy as np

SRC="/home/papabear/Documents/projects/smile/camicon2.webp"
im=Image.open(SRC).convert("RGB")
a=np.asarray(im).astype(np.float64).copy()

# Plate interior geometry (measured)
Y0,Y1 = 73,114          # interior rows
LM0,LM1 = 202,214       # left text-free margin
RM0,RM1 = 348,361       # right text-free margin
TX0,TX1 = 213,349       # text bbox to rebuild

def row_median(y, x0, x1):
    seg = a[y, x0:x1, :]
    lum = seg.mean(axis=1)
    keep = seg[lum <= np.percentile(lum, 70)]      # drop any stray highlights
    return keep.mean(axis=0) if len(keep) else seg.mean(axis=0)

# measure grain sigma from the margins
marg = a[Y0:Y1, LM0:LM1, :]
from scipy import ndimage as _ndi
sigma = float((marg-_ndi.uniform_filter(marg,size=(3,3,1))).mean(axis=2).std())
print(f"grain sigma = {sigma:.2f}")

rng=np.random.default_rng(7)
for y in range(Y0,Y1):
    cL=row_median(y,LM0,LM1); cR=row_median(y,RM0,RM1)
    xs=np.arange(TX0,TX1)
    t=(xs-TX0)/max(1,(TX1-1-TX0))
    base=cL[None,:]*(1-t)[:,None] + cR[None,:]*t[:,None]
    n=rng.normal(0,sigma,(base.shape[0],1))
    base=base+n
    # vertical feather so the rebuilt box blends into the rim shading
    d=min(y-Y0, Y1-1-y)
    w=min(1.0, d/3.0)
    a[y,TX0:TX1,:] = a[y,TX0:TX1,:]*(1-w) + base*w

im2=Image.fromarray(np.clip(a,0,255).astype(np.uint8))
im2.save("plate_cleared.png")

# ---- render "smile" ----
S=4                                    # supersample
FONT="/usr/share/fonts/truetype/lato/Lato-Medium.ttf"
TRACK=5                                # letter-spacing in final px
SIZE=37
f=ImageFont.truetype(FONT, SIZE*S)

word="smile"
# measure with tracking
widths=[f.getbbox(ch)[2]-f.getbbox(ch)[0] for ch in word]
advs=[f.getlength(ch) for ch in word]
total=sum(advs)+TRACK*S*(len(word)-1)

cx=(TX0+TX1)/2.0
baseline=104.0                          # matches original text baseline

layer=Image.new("L",(im2.width*S,im2.height*S),0)
d=ImageDraw.Draw(layer)
pen=cx*S-total/2.0
for ch in word:
    d.text((pen, baseline*S), ch, font=f, fill=255, anchor="ls")
    pen += f.getlength(ch)+TRACK*S

mask=layer.resize(im2.size, Image.LANCZOS)
mask=mask.filter(ImageFilter.GaussianBlur(0.45))

# soft dark shadow beneath, then the white face
shadow=mask.filter(ImageFilter.GaussianBlur(1.3)).point(lambda v:int(v*0.55))
shadow=Image.fromarray(np.roll(np.asarray(shadow),1,axis=0))

out=im2.copy()
out=Image.composite(Image.new("RGB",out.size,(8,6,10)), out, shadow)
out=Image.composite(Image.new("RGB",out.size,(242,239,234)), out, mask)
out.save("camicon2_smile.png")
print("wrote camicon2_smile.png ; text span px =", total/S)
