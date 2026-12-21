"""Synthetic handheld burst from a real frame, merged with smile's BurstMerge shaders."""
import sys, re, math, numpy as np
from PIL import Image
from scipy import ndimage as nd
sys.path.insert(0, __import__('os').path.dirname(__import__('os').path.abspath(__file__)))
import rig as R

def noise_profile(rgb):
    y = (rgb/255.0) @ np.array([.2126,.7152,.0722])
    hp = y - nd.uniform_filter(y, 3)
    bins = np.clip((nd.uniform_filter(y,9)*10).astype(int),0,9)
    # flat-ish pixels only
    grad = np.hypot(nd.sobel(nd.uniform_filter(y,5),0), nd.sobel(nd.uniform_filter(y,5),1))
    flat = grad < np.quantile(grad, 0.4)
    prof = []
    for b in range(10):
        m = flat & (bins==b)
        prof.append(hp[m].std()*1.12 if m.sum()>500 else np.nan)   # 3x3 high-pass removes ~1/9 var
    return np.array(prof)

def make_burst(raw, n, sigma_scale=1.0, seed=0, rot_deg=0.0):
    rng = np.random.default_rng(seed)
    f = raw.astype(np.float32)/255.0
    clean = f.reshape(f.shape[0]//2,2,f.shape[1]//2,2,3).mean((1,3))
    y = clean @ np.array([.2126,.7152,.0722])
    prof = noise_profile(raw)
    xs = (np.arange(10)+0.5)/10; ok = ~np.isnan(prof)
    sig_y = np.interp(y, xs[ok], prof[ok]) * sigma_scale
    frames, shifts = [], []
    for i in range(n):
        dx, dy = (0.0,0.0) if i==0 else (rng.uniform(-3,3), rng.uniform(-3,3))
        ang = 0.0 if i==0 else rng.uniform(-rot_deg, rot_deg)
        if ang:
            H,W = clean.shape[:2]; th=np.deg2rad(ang); cs,sn=np.cos(th),np.sin(th)
            # content(x) = clean(R^-1 (x - c - d) + c): rotation about the centre plus shift
            m=np.array([[cs,sn],[-sn,cs]]); cen=np.array([H/2,W/2]); off=cen-m@(cen+np.array([dy,dx]))
            moved=np.stack([nd.affine_transform(clean[...,c], m, offset=off, order=3, mode='nearest') for c in range(3)],-1)
        else:
            moved = np.stack([nd.shift(clean[...,c], (dy,dx), order=3, mode='nearest') for c in range(3)],-1)
        nz = rng.normal(0,1,clean.shape).astype(np.float32)
        nz = nd.gaussian_filter(nz,(0.6,0.6,0))*1.9          # demosaic-correlated grain
        nz[...,0] += rng.normal(0,0.35,y.shape); nz[...,2] += rng.normal(0,0.45,y.shape)
        fr = np.clip(moved + nz*sig_y[...,None], 0, 1)
        frames.append((fr*255+0.5).astype(np.uint8)); shifts.append((dx,dy))
    return frames, shifts, (clean*255+0.5).astype(np.uint8)

class Merger:
    def __init__(self, rig, repo):
        src = open(repo + '/app/src/main/java/io/giktek/smile/gl/BurstMerge.kt').read()
        c = R.kt_consts(src); self.c = c; self.rig = rig
    def merge(self, frames, shifts, sigma):
        rig = self.rig; h, w = frames[0].shape[:2]
        up = lambda a: np.concatenate([a, np.full((h,w,1),255,np.uint8)],2).tobytes()
        ref = rig.tex(w,h,up(frames[0])); acc = [rig.tex(w,h), rig.tex(w,h)]
        pi = rig.prog(self.c['VERTEX'], self.c['INIT']); pa = rig.prog(self.c['VERTEX'], self.c['ACCUM'])
        pf = rig.prog(self.c['VERTEX'], self.c['FINAL'])
        rig.run(pi, acc[0], uRef=ref); cur = 0
        for fr,sh in zip(frames[1:], shifts[1:]):
            dx,dy = sh if not isinstance(sh, list) else (sh, None)
            t = rig.tex(w,h,up(fr)); dst = 1-cur
            # shift that maps reference coords onto the moving frame (content moved by +dx)
            fld = [(dx/w, dy/h)]*9 if not isinstance(dx, list) else dx
            if 'uField' in pa: rig.run(pa, acc[dst], uRef=ref, uCur=t, uAcc=acc[cur], uField=fld, uTexel=(1/w,1/h), uSigma=sigma)
            else: rig.run(pa, acc[dst], uRef=ref, uCur=t, uAcc=acc[cur], uShift=fld[4], uTexel=(1/w,1/h), uSigma=sigma)
            t.release(); cur = dst
        out = rig.tex(w,h); rig.run(pf, out, uAcc=acc[cur])
        r = np.frombuffer(out.read(), np.uint8).reshape(h,w,4)[...,:3].copy()
        for t in (ref, acc[0], acc[1], out): t.release()
        return r
