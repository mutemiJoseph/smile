"""numpy port of FrameAlign.kt (estimate with levels)."""
import numpy as np
from PIL import Image
from scipy import ndimage as nd
BASE_W=48; LEVELS=3; COARSE=8; REFINE=2
def features(img, w):
    h=max(1,int(img.shape[0]*w/img.shape[1]))
    small=np.asarray(Image.fromarray(img).resize((w,h), Image.BILINEAR)).astype(np.float32)
    y=small@np.array([.2126,.7152,.0722],np.float32)
    hp=y-nd.uniform_filter(y,3,mode='nearest')
    hp=(hp-hp.mean())/max(hp.std(),1e-3)
    return hp,h
def score(a,b,w,h,dx,dy):
    m=2
    j0=max(m,-dy); j1=min(h-m,h-dy); i0=max(m,-dx); i1=min(w-m,w-dx)
    if j1<=j0 or i1<=i0: return -1
    A=a[j0:j1,i0:i1]; Bv=b[j0+dy:j1+dy,i0+dx:i1+dx]
    return float((A*Bv).mean())
def estimate(ref, mov, levels=6):
    bx=by=0; width=BASE_W; subx=suby=0.0; conf=0
    for lev in range(levels):
        a,h=features(ref,width); b,_=features(mov,width)
        rng=COARSE if lev==0 else REFINE; best=-1e9; cx,cy=bx,by
        for dy in range(by-rng,by+rng+1):
            for dx in range(bx-rng,bx+rng+1):
                if abs(dx)>width//3 or abs(dy)>h//3: continue
                s=score(a,b,width,h,dx,dy)
                if s>best: best=s; cx,cy=dx,dy
        bx,by,conf=cx,cy,best
        if lev==levels-1 and levels>LEVELS:
            def para(mv,c,p):
                d=mv-2*c+p
                return min(max(0.5*(mv-p)/d,-0.5),0.5) if d< -1e-6 else 0.0
            subx=para(score(a,b,width,h,bx-1,by),best,score(a,b,width,h,bx+1,by))
            suby=para(score(a,b,width,h,bx,by-1),best,score(a,b,width,h,bx,by+1))
        if lev<levels-1: bx*=2; by*=2; width*=2
    h=max(1,int(ref.shape[0]*width/ref.shape[1]))
    return (bx+subx)/width, (by+suby)/h, conf

def score_region(a,b,w,h,dx,dy,x0,x1,y0,y1):
    m=2; j0=max(y0,m,-dy); j1=min(y1,h-m,h-dy); i0=max(x0,m,-dx); i1=min(x1,w-m,w-dx)
    if j1<=j0 or i1<=i0: return -1.0
    return float((a[j0:j1,i0:i1]*b[j0+dy:j1+dy,i0+dx:i1+dx]).mean())
def estimate_field(ref, mov, g, levels=6, n=3):
    width=BASE_W*2**(levels-1)
    a,h=features(ref,width); b,_=features(mov,width)
    ix=int(round(g[0]*width)); iy=int(round(g[1]*h)); out=[]
    for tj in range(n):
        for ti in range(n):
            x0=ti*width//n; x1=(ti+1)*width//n; y0=tj*h//n; y1=(tj+1)*h//n
            best=-1e9; bx,by=ix,iy; tot=0; cnt=0
            for dy in range(iy-5,iy+6):
                for dx in range(ix-5,ix+6):
                    sc=score_region(a,b,width,h,dx,dy,x0,x1,y0,y1); tot+=sc; cnt+=1
                    if sc>best: best=sc; bx,by=dx,dy
            atg=score_region(a,b,width,h,ix,iy,x0,x1,y0,y1); mean=tot/cnt
            if not (best>0.05 and best-mean>0.04 and best>atg+0.01): out.append((g[0],g[1])); continue
            def para(mv,c,p):
                d=mv-2*c+p
                return min(max(0.5*(mv-p)/d,-0.5),0.5) if d< -1e-6 else 0.0
            sx=para(score_region(a,b,width,h,bx-1,by,x0,x1,y0,y1),best,score_region(a,b,width,h,bx+1,by,x0,x1,y0,y1))
            sy=para(score_region(a,b,width,h,bx,by-1,x0,x1,y0,y1),best,score_region(a,b,width,h,bx,by+1,x0,x1,y0,y1))
            out.append(((bx+sx)/width,(by+sy)/h))
    return out
