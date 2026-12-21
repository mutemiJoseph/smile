"""Numpy port of the smile GPU pipeline (SmileShader + ToneCurve + LocalToneMap +
ChromaDenoise), for tuning offline: a passthrough still is the exact shader input."""
import numpy as np
from PIL import Image
from scipy import ndimage as nd
L = np.array([.2126,.7152,.0722]); KB=1.8556; KR=1.5748; GB=.0722*KB/.7152; GR=.2126*KR/.7152

def s2l(c): return np.where(c<=0.04045, c/12.92, ((c+0.055)/1.055)**2.4)
def l2s(c): return np.where(c<=0.0031308, c*12.92, 1.055*np.power(np.maximum(c,0),1/2.4)-0.055)

def lut(contrast=1.05, shoulder=0.93, midOut=0.275, ev=0.0, gains=(1,1,1), n=1024, black=0.0, white=None):
    MI=0.18
    H=white if white is not None else 1.0
    ha=H**contrast; hda=H**(contrast*shoulder)
    ia=MI**contrast; ida=MI**(contrast*shoulder); denom=(hda-ida)*midOut
    b=(-ia+ha*midOut)/denom; c=(hda*ia-ha*ida*midOut)/denom
    d=np.linspace(0,1,n); out=[]
    for g in gains:
        x=np.maximum((s2l(d)-black)/(1-black),0)*2**ev*g
        x=np.maximum(x,1e-6)
        t=x**contrast/(x**(contrast*shoulder)*b+c)
        out.append(np.clip(l2s(np.clip(t,0,1)),0,1))
    return np.stack(out,1)

def box_down(x,f):
    h,w=x.shape[:2]; h2,w2=h//f,w//f
    return x[:h2*f,:w2*f].reshape(h2,f,w2,f,*x.shape[2:]).mean((1,3))
def up(x,shape):
    zy=shape[0]/x.shape[0]; zx=shape[1]/x.shape[1]
    if x.ndim==2: return nd.zoom(x,(zy,zx),order=1,mode='nearest')[:shape[0],:shape[1]]
    return np.stack([up(x[...,i],shape) for i in range(x.shape[2])],-1)

def guided_ab(luma, scale=8, eps=0.0025):
    lo=box_down(luma,scale)
    m=nd.uniform_filter(lo,7,mode='nearest'); m2=nd.uniform_filter(lo*lo,7,mode='nearest')
    v=np.maximum(m2-m*m,0); a=v/(v+eps); b=m*(1-a)
    a=nd.uniform_filter(a,5,mode='nearest'); b=nd.uniform_filter(b,5,mode='nearest')
    return a,b

def chroma_dn(c):
    lo=box_down(c,4); y=lo@L
    cc=np.stack([(lo[...,2]-y)/KB,(lo[...,0]-y)/KR],-1)
    cc=nd.gaussian_filter(cc,(2,2,0),mode='nearest',truncate=2.0)
    return up(cc,c.shape[:2])

def luma_nr(c, base, amt_k, sig_lo=9., sig_hi=34.):
    y=c@L
    dark=1-np.clip((base-0.10)/0.5,0,1); dark=dark*dark*(3-2*dark)
    amt=amt_k*dark
    sigma=sig_lo+(sig_hi-sig_lo)*base
    s=y.copy(); ws=np.ones_like(y)
    for dy,dx,k in [(0,1,1),(0,-1,1),(1,0,1),(-1,0,1),(1,1,.7),(-1,1,.7),(1,-1,.7),(-1,-1,.7)]:
        n=np.roll(np.roll(y,dy,0),dx,1); w=np.exp(-np.abs(n-y)*sigma)*k; s+=n*w; ws+=w
    return y+(s/ws-y)*amt

def smoothstep(a,b,x): t=np.clip((x-a)/(b-a),0,1); return t*t*(3-2*t)

def current(c, p):
    """Exact port of current BODY shader."""
    luma=c@L; a,b=guided_ab(luma); A=up(a,luma.shape); B=up(b,luma.shape)
    base=np.clip(A*luma+B,0,1)
    y=luma_nr(c,base,p['lumaNr'])
    cc=np.stack([(c[...,2]-luma)/KB,(c[...,0]-luma)/KR],-1)
    cc=cc+(chroma_dn(c)-cc)*p['chromaNr']
    c=np.clip(np.stack([y+KR*cc[...,1], y-GR*cc[...,1]-GB*cc[...,0], y+KB*cc[...,0]],-1),0,1)
    luma=c@L
    sh=1-smoothstep(0,.4,base); hi=smoothstep(.65,1,base)
    g=np.clip(1+p['ltm']*(p['ltmShadow']*sh-p['ltmHigh']*hi),.7,1.75)
    c=np.clip(c*g[...,None],0,1)
    det=luma-base; room=1-np.abs(base*2-1)
    c=np.clip(c+(det*p['clarity']*room)[...,None],0,1)
    T=lut(**p['tone']); idx=np.clip((c*1023).round().astype(int),0,1023)
    t=np.stack([T[idx[...,i],i] for i in range(3)],-1)
    y=t@L; mx=t.max(2); mn=t.min(2); cur=(mx-mn)/np.maximum(mx,1e-4)
    s=1+(p['sat']-1)*(1-cur*.75)
    return np.clip(y[...,None]+(t-y[...,None])*s[...,None],0,1)

CUR=dict(lumaNr=.75,chromaNr=.85,ltm=.62,ltmShadow=.72,ltmHigh=.16,clarity=.38,sat=1.34,
         tone=dict(contrast=1.05,shoulder=.93,midOut=.275))

def load(path, maxdim=None):
    im=Image.open(path).convert('RGB')
    if maxdim: im.thumbnail((maxdim,maxdim),Image.LANCZOS)
    return np.asarray(im).astype(np.float32)/255
def save(x,path): Image.fromarray((np.clip(x,0,1)*255+.5).astype(np.uint8)).save(path,quality=92)

# ---- v2 look (auto-key, linear WB, gated detail): what shipped 2026-10-26 ----
def auto_ev(c, target=0.20, lo=0.0, hi=2.2):
    """Scene key from a coarse grid, in linear light. Robust: geometric mean of the
    middle 90% so a window or a black monitor can't drag it."""
    g=box_down(c,max(1,c.shape[0]//32))@L
    lin=np.clip(s2l(g),1e-4,1).ravel(); lin.sort()
    n=len(lin); mid=lin[int(n*.05):int(n*.95)]
    key=np.exp(np.log(mid).mean())
    # brightest regions cap the push: never drive p98 past ~0.9 linear pre-curve
    p98=lin[int(n*.98)]
    ev=np.log2(target/key)
    ev=min(ev, np.log2(2.4/max(p98,1e-3)))  # the shoulder absorbs up to ~2.4x
    return float(np.clip(ev,lo,hi)), key

def wb_linear(c, strength=0.5, warm=0.03):
    g=box_down(c,max(1,c.shape[0]//32)).reshape(-1,3); lin=s2l(g)
    y=lin@L; mx=lin.max(1); mn=lin.min(1); sat=(mx-mn)/np.maximum(mx,1e-4)
    ok=(y>0.01)&(y<np.percentile(y,92))&(sat<0.5)&(mx<0.9)
    e=(lin[ok]**4).mean(0)**.25
    r=e[1]/e[0]; b=e[1]/e[2]
    r=1+(np.clip(r,.8,1.25)-1)*strength; b=1+(np.clip(b,.8,1.25)-1)*strength
    return r*(1+warm), b*(1-warm*.8)

def new(c, p, iso_noise=0.5):
    luma=c@L; a,b=guided_ab(luma,eps=p.get('eps',.0025)); A=up(a,luma.shape); B=up(b,luma.shape)
    base=np.clip(A*luma+B,0,1)
    y=luma_nr(c,base,p['lumaNr'])
    cc=np.stack([(c[...,2]-luma)/KB,(c[...,0]-luma)/KR],-1)
    cc=cc+(chroma_dn(c)-cc)*p['chromaNr']
    c=np.clip(np.stack([y+KR*cc[...,1], y-GR*cc[...,1]-GB*cc[...,0], y+KB*cc[...,0]],-1),0,1)
    luma=c@L
    sh=1-smoothstep(0,.45,base); hi=smoothstep(.65,1,base)
    g=np.clip(1+p['ltm']*(p['ltmShadow']*sh-p['ltmHigh']*hi),.7,2.0)
    c=np.clip(c*g[...,None],0,1)
    det=luma-base; room=1-np.abs(base*2-1)
    # noise-gated clarity: ignore detail below the noise floor
    gate=smoothstep(p['nfloor'],p['nfloor']*3,np.abs(det))
    c=np.clip(c+(det*p['clarity']*room*gate)[...,None],0,1)
    # fine sharpening on luma, gated
    if p['sharp']>0:
        y0=c@L; bl=nd.gaussian_filter(y0,1.0); hf=y0-bl
        gs=smoothstep(p['nfloor']*.6,p['nfloor']*2,np.abs(hf))
        c=np.clip(c+(np.clip(hf,-.08,.08)*p['sharp']*gs)[...,None],0,1)
    T=lut(**p['tone']); idx=np.clip((c*1023).round().astype(int),0,1023)
    t=np.stack([T[idx[...,i],i] for i in range(3)],-1)
    y=t@L; mx=t.max(2); mn=t.min(2); cur=(mx-mn)/np.maximum(mx,1e-4)
    s=1+(p['sat']-1)*(1-cur*.75)
    return np.clip(y[...,None]+(t-y[...,None])*s[...,None],0,1)

