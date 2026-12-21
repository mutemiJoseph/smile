"""Compare an output against the iPhone target on the bedroom scene (same framing as stock)."""
import sys, numpy as np
from PIL import Image
S=(1086,1448)
def L(p): return np.asarray(Image.open(p).convert('RGB').resize(S, Image.LANCZOS)).astype(float)/255
Yw=np.array([.2126,.7152,.0722])
regs={'wall_up':(330,60,480,500),'wall_l':(20,380,180,520),'dark':(310,650,480,900),'jacket':(540,150,640,600),'wood':(0,180,260,300),'carpet':(780,1050,1080,1400),'red':(690,250,740,550)}
t=L(__import__('sys').argv.pop(1))
def stats(a):
    y=a@Yw; out=[np.percentile(y,q)*255 for q in (1,50,99)]
    r={}
    for k,(x0,y0,x1,y1) in regs.items():
        p=a[y0:y1,x0:x1].reshape(-1,3); m=p.mean(0); r[k]=(m@Yw*255, m[0]/m[2], (p.max(1)-p.min(1)).mean()*255)
    return out, r
tt=stats(t)
for p in sys.argv[1:]:
    a=L(p); o,r=stats(a)
    err=np.mean([abs(r[k][0]-tt[1][k][0]) for k in regs])
    cerr=np.mean([abs(np.log(r[k][1]/tt[1][k][1])) for k in regs])*100
    serr=np.mean([abs(r[k][2]-tt[1][k][2]) for k in regs])
    print(f"{p.split('/')[-1]:28s} p1/50/99 {o[0]:5.1f} {o[1]:5.1f} {o[2]:5.1f} | region luma err {err:5.1f}  R/B err {cerr:5.1f}%  chroma err {serr:5.1f} | " +
          ' '.join(f"{k}:{r[k][0]:.0f}/{r[k][1]:.2f}" for k in regs))
o,r=tt; print('TARGET', ' '.join(f"{k}:{r[k][0]:.0f}/{r[k][1]:.2f}" for k in regs), [round(x) for x in o])
