from PIL import Image
import numpy as np
from scipy import ndimage as ndi

im=Image.open("camicon2_smile.png").convert("RGB")
a=np.asarray(im).astype(float); lum=a.mean(axis=2)

hp=np.abs(lum-ndi.gaussian_filter(lum,2.0))
energy=ndi.uniform_filter(hp,15)

m=energy>3.0
m=ndi.binary_closing(m,np.ones((11,11)))
m=ndi.binary_fill_holes(m)
lab,n=ndi.label(m); sizes=ndi.sum(m,lab,range(1,n+1))
m=(lab==(np.argmax(sizes)+1))
m=ndi.binary_erosion(m,np.ones((7,7)))            # undo uniform_filter dilation

# 1) opening with a tall SE removes the thin contact-shadow smear
m=ndi.binary_opening(m,np.ones((23,5)))
# 2) closing fills the notch bitten out of the bottom-right
m=ndi.binary_closing(m,np.ones((45,45)))
m=ndi.binary_fill_holes(m)
lab,n=ndi.label(m); sizes=ndi.sum(m,lab,range(1,n+1))
m=(lab==(np.argmax(sizes)+1))

# smooth the lower envelope: the real body bottom is a continuous curve,
# so replace the stepped/shadow-contaminated boundary with a filtered one
H,W=m.shape
cols=np.nonzero(m.any(axis=0))[0]
bottom=np.full(W,-1.0)
for x in cols:
    bottom[x]=np.nonzero(m[:,x])[0].max()
valid=bottom>=0
b=bottom.copy()
# low percentile rejects the downward contact-shadow bump while still
# following the genuine rise of the right-hand panel
b[valid]=ndi.median_filter(bottom[valid],size=61,mode='nearest')
b[valid]=ndi.gaussian_filter1d(b[valid],6.0,mode='nearest')
yy=np.arange(H)[:,None]
m=m & (yy<=b[None,:])

alpha=ndi.gaussian_filter(m.astype(float),1.2)
alpha=np.clip((alpha-0.35)/0.45,0,1)

ys,xs=np.nonzero(alpha>0.5)
print("body bbox: x",xs.min(),"-",xs.max()," y",ys.min(),"-",ys.max(),
      " w,h =",xs.max()-xs.min()+1, ys.max()-ys.min()+1)

Image.fromarray(np.dstack([a,alpha*255]).astype(np.uint8),"RGBA").save("body_rgba.png")
Image.composite(im,Image.new("RGB",im.size,(20,140,90)),
                Image.fromarray((alpha*255).astype(np.uint8))).save("prev_green.png")
