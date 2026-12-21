"""Runs smile's actual GLSL (extracted from the Kotlin sources) on a still, replicating
GlPassthroughProcessor.processStill, on Mesa llvmpipe. Usage:
  python3 -I rig.py REPO IN.jpg OUT.jpg [ev100] [iso] [frames]"""
import re, sys, math, numpy as np, moderngl
from PIL import Image

def raw_strings(path):
    return open(path).read()

def block_after(src, marker):
    i = src.index(marker); i = src.index('"""', i) + 3; j = src.index('"""', i)
    return src[i:j]

def kt_consts(src):
    out = {}
    for m in re.finditer(r'(?:private )?const val (\w+) = """(.*?)"""', src, re.S): out[m.group(1)] = m.group(2)
    for m in re.finditer(r'private val (\w+) = """(.*?)"""', src, re.S): out[m.group(1)] = m.group(2)
    return out

def es(src): return "#version 100\n" + src

class Rig:
    def __init__(self, repo):
        g = repo + "/app/src/main/java/io/giktek/smile/gl/"
        self.ctx = moderngl.create_standalone_context(backend='egl')
        ss = raw_strings(g + "SmileShader.kt"); c = kt_consts(ss)
        self.vert = c["VERTEX"]; body = c["BODY"]
        self.main_frag = "uniform sampler2D uTex;\n" + body
        ltm = raw_strings(g + "LocalToneMap.kt"); lc = kt_consts(ltm)
        luma = "const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);"
        self.ltm_vert = lc["VERTEX"]
        self.ltm_down = "precision highp float;\nuniform sampler2D uTex;\n" + block_after(ltm, "private fun downsampleSrc").replace("$LUMA", luma)
        self.ltm_model = lc["MODEL"]; self.ltm_smooth = lc["SMOOTH"]
        cd = raw_strings(g + "ChromaDenoise.kt"); cc = kt_consts(cd)
        self.cd_vert = cc["VERTEX"]
        self.cd_extract = "precision highp float;\nuniform sampler2D uTex;\n" + block_after(cd, "private fun extract").replace("$COLOUR", cc["COLOUR"])
        self.cd_blur = cc["BLUR"]
        m = re.search(r'return tex\[(\d)\]\s*\n\s*}\s*\n\s*private fun releaseTargets', cd)
        self.cd_ret = int(m.group(1))
        wb = raw_strings(g + "WhiteBalance.kt"); wc = kt_consts(wb)
        self.wb_vert = wc["VERTEX"]
        self.wb_red1 = "precision highp float;\nuniform sampler2D uTex;\n" + block_after(wb, "private fun reduceSrc")
        self.wb_red2 = wc["REDUCE2"]
        self.quad = self.ctx.buffer(np.array([-1,-1,0,0, 1,-1,1,0, -1,1,0,1, 1,1,1,1], 'f4').tobytes())

    def prog(self, v, f):
        return self.ctx.program(vertex_shader=es(v), fragment_shader=es(f))

    def tex(self, w, h, data=None):
        t = self.ctx.texture((w, h), 4, data)
        t.filter = (moderngl.LINEAR, moderngl.LINEAR); t.repeat_x = False; t.repeat_y = False
        return t

    def run(self, p, dst, **u):
        fbo = self.ctx.framebuffer([dst]); fbo.use()
        self.ctx.viewport = (0, 0, dst.width, dst.height)
        unit = 0
        for k, v in u.items():
            if k not in p: continue
            if isinstance(v, moderngl.Texture):
                v.use(unit); p[k].value = unit; unit += 1
            else:
                p[k].value = v
        vao = self.ctx.vertex_array(p, [(self.quad, '2f 2f', 'aPos', 'aTex')])
        vao.render(moderngl.TRIANGLE_STRIP); vao.release(); fbo.release()

IDENT = tuple(float(x) for x in np.eye(4).flatten())

def s2l(c): return c/12.92 if c <= 0.04045 else ((c+0.055)/1.055)**2.4
def ss(a,b,x):
    t = min(max((x-a)/(b-a),0.0),1.0); return t*t*(3-2*t)

def nightness(ev, dark): return ss(5.0,1.5,ev)*ss(0.15,0.45,dark)

def wb_estimate(grid, ev100, blackk=0.30, P=6.0, STRENGTH=0.25, WARM_KEEP=0.3, MAX_LIFT=1.4, warmth=0.01):
    px = grid.reshape(-1,4)[:,:3]/255.0; total = len(px)
    y = px@np.array([.2126,.7152,.0722])
    clipped = np.mean(px.max(1) > 0.96); dark = np.mean(y < 0.06)
    darkMean = px.min(1).mean()
    mx = px.max(1); mn = px.min(1); csat = np.where(mx>0,(mx-mn)/np.maximum(mx,1e-9),0)
    bw = y**4; brightSat = (csat*bw).sum()/bw.sum() if bw.sum()>0 else 0
    cand = np.where(csat < 0.25)[0]
    brightY=-1; A=(1,1,1)
    if len(cand): k=cand[np.argmax(y[cand])]; brightY=y[k]; A=px[k]
    hz = min(max((darkMean-0.16)/0.14,0),1); veil=min(max((0.22-brightSat)/0.18,0),1)
    od = min(max((ev100-7)/3,0),1); outdoor=od*od*(3-2*od)
    haze = hz*hz*(3-2*hz)*veil*outdoor
    la = .2126*A[0]+.7152*A[1]+.0722*A[2]
    hazeA = tuple(a*0.35+la*0.65 for a in A) if brightY>0 else (1,1,1)
    lin = np.vectorize(s2l)(px); ly = lin@np.array([.2126,.7152,.0722]); ls = np.sort(ly)
    key = math.exp(np.log(np.maximum(ls[int(total*.05):int(total*.95)],1e-4)).mean())
    p98 = max(ls[int(total*.98)],1e-3)
    n = nightness(ev100, dark)
    target = 0.16-(0.16-0.055)*n
    ev = math.log2(target/key); ev = min(ev, math.log2(2.4/p98))
    ev = min(max(ev,-1.0), MAX_LIFT*(1-n)+0.8*n)
    black = min(max(ls[int(total*(0.005+0.025*n))]*(blackk+0.5*n),0.0),0.02+0.02*n)
    hi = min(max((ls[min(int(total*0.995),total-1)]-black)/(1-black),0.02),1.0)
    yCap = ls[int(total*.92)]
    sel = (ly>=0.004)&(ly<=yCap)
    lmx = lin.max(1); lmn = lin.min(1)
    sel &= ~((lmx>0.9)|((lmx>0)&((lmx-lmn)/np.maximum(lmx,1e-9)>0.5)))
    r=b=1.0
    if sel.sum()>=40:
        e = (lin[sel]**P).mean(0)**(1/P)
        rr = min(max(e[1]/e[0],0.8),1.25); bb=min(max(e[1]/e[2],0.8),1.25)
        r = 1+(rr-1)*STRENGTH*(WARM_KEEP if rr<1 else 1)
        b = 1+(bb-1)*STRENGTH*(WARM_KEEP if bb>1 else 1)
        meanY = ls[total//2]
        warm = warmth*(1-min(max(meanY-0.10,0),0.25)/0.25*0.5)
        r*=1+warm; b*=1-warm*0.8
    return dict(gainR=r, gainB=b, ev=ev, black=black, hi=hi, clip=clipped, dark=dark, haze=haze, hazeA=hazeA, key=key)

BASE = dict(contrast=1.25, shoulder=0.86, midOut=0.225, gainR=1.015, gainG=1.0, gainB=0.95,
            saturation=1.12, satShadow=0.70, satHigh=1.0, dehaze=1.0, vegVibrance=0.6,
            fade=0.0, vignette=0.0, grain=0.0, clarity=0.16, sharpen=0.32, chromaNr=0.85, lumaNr=1.0,
            ltmStrength=0.48, ltmShadow=0.65, ltmHighlight=0.40, definition=0.35, vibrance=0.35)

def film(contrast, shoulder, midOut, ev, white_lin=0.0):
    full = max(2.0**ev, 1.0)
    white = min(max(white_lin,0.45),full) if white_lin > 0 else full; MI=0.18
    ia=MI**contrast; ida=MI**(contrast*shoulder); ha=white**contrast; hda=white**(contrast*shoulder)
    denom=(hda-ida)*midOut; b=(-ia+ha*midOut)/denom; c=(hda*ia-ha*ida*midOut)/denom
    return (contrast, contrast*shoulder, b, c)

def noise_floor(iso):
    stops = min(max(math.log(max(iso,100)/100)/math.log(2),0),5)
    return 0.008+0.016*stops/5

def process(rig, rgb, ev100=6.0, iso=400, frames=1, vendor_nr=None, over=None, extra=None):
    """rgb: HxWx3 uint8. Returns uint8 output and the scene dict."""
    p = dict(BASE); p.update(over or {})
    h, w = rgb.shape[:2]
    rgba = np.concatenate([rgb, np.full((h,w,1),255,np.uint8)], 2)
    src = rig.tex(w, h, rgba.tobytes())
    # white balance / scene stats
    midW, midH = max(32, w//8), max(32, h//8)
    t1 = rig.tex(midW, midH); t2 = rig.tex(32, 32)
    rig.run(rig.prog(rig.wb_vert, rig.wb_red1), t1, uTex=src, uTexMatrix=IDENT, uTexel=(1/w,1/h))
    rig.run(rig.prog(rig.wb_vert, rig.wb_red2), t2, uTex=t1, uTexel=(1/midW,1/midH))
    grid = np.frombuffer(t2.read(), np.uint8).reshape(32,32,4)
    sc = wb_estimate(grid, ev100, p.get('blackk',0.30))
    # effective()
    if vendor_nr is None: vendor_nr = iso > 160
    if vendor_nr: p['lumaNr'] *= 0.35
    n = nightness(ev100, sc['dark'])
    if n > 0:
        p['ltmShadow'] *= 1-0.85*n; p['ltmHighlight'] += 0.25*n; p['clarity'] *= 1-0.7*n
        p['sharpen'] *= 1-0.6*n; p['saturation'] *= 1+0.10*n; p['shoulder'] -= 0.06*n
    q = lambda v,s: round(v/s)*s
    gainR = p['gainR']*q(sc['gainR'],0.004); gainB = p['gainB']*q(sc['gainB'],0.004)
    ev = q(sc['ev'],0.05); black = q(sc['black'],0.0005)
    # LTM
    lw, lh = max(1,w//8), max(1,h//8)
    a0, a1, a2 = rig.tex(lw,lh), rig.tex(lw,lh), rig.tex(lw,lh)
    rig.run(rig.prog(rig.ltm_vert, rig.ltm_down), a0, uTex=src, uTexMatrix=IDENT, uTexel=(1/w,1/h))
    rig.run(rig.prog(rig.ltm_vert, rig.ltm_model), a1, uLow=a0, uTexel=(1/lw,1/lh), uEps=0.0025)
    rig.run(rig.prog(rig.ltm_vert, rig.ltm_smooth), a2, uAb=a1, uTexel=(1/lw,1/lh))
    # chroma
    cw, ch = max(1,w//4), max(1,h//4)
    c0, c1 = rig.tex(cw,ch), rig.tex(cw,ch)
    rig.run(rig.prog(rig.cd_vert, rig.cd_extract), c0, uTex=src, uTexMatrix=IDENT, uTexel=(1/w,1/h))
    bp = rig.prog(rig.cd_vert, rig.cd_blur)
    rig.run(bp, c1, uChroma=c0, uTexel=(1/cw,1/ch), uDir=(1.0,0.0))
    rig.run(bp, c0, uChroma=c1, uTexel=(1/cw,1/ch), uDir=(0.0,1.0))
    chroma = c1 if rig.cd_ret == 1 else c0
    # main
    dst = rig.tex(w, h)
    mp = rig.prog(rig.vert, rig.main_frag)
    disp = lambda g: g**(1/2.4)
    k = p['saturation']
    u = dict(uTex=src, uAb=a2, uChroma=chroma, uTexMatrix=IDENT, uEnabled=1.0,
        uLtmStrength=p['ltmStrength'], uLtmShadow=p['ltmShadow'], uLtmHighlight=p['ltmHighlight'],
        uClarity=p['clarity'], uSharpen=p['sharpen']*(1.0 if frames>=2 else 0.6), uDefinition=p['definition']*(1.0 if frames>=3 else 0.8 if frames==2 else 0.35), uVibrance=p['vibrance'], uNoise=noise_floor(iso)*(max(1/math.sqrt(frames),0.6) if frames>1 else 1.0), uChromaNr=p['chromaNr'],
        uLumaNr=p['lumaNr'], uSrcTexel=(1/w,1/h), uChromaTexel=(1/cw,1/ch),
        uFilm=film(p['contrast'], p['shoulder'], p['midOut'], ev, (round(sc['hi']*2**ev*p.get('headroom',1.18)/0.01)*0.01) if p.get('autowhite',1) else 0.0), uExposure=2.0**ev,
        uBlack=min(max(black,0),0.2), uWb=(disp(gainR), disp(p['gainG']), disp(gainB)),
        uSat=(p['satShadow']*k, p['saturation'], p['satHigh']*k), uHaze=sc['haze']*p['dehaze'],
        uHazeA=tuple(float(x) for x in sc['hazeA']), uVeg=p['vegVibrance'], uSink=0.0, uMono=(.2126,.7152,.0722),
        uShadowTint=(1.,1.,1.), uHighTint=(1.,1.,1.), uFade=p['fade'], uVignette=p['vignette'],
        uGrain=p['grain'], uPeaking=0.0, uFrames=float(frames))
    u.update(extra or {})
    rig.run(mp, dst, **u)
    out = np.frombuffer(dst.read(), np.uint8).reshape(h,w,4)[...,:3].copy()
    for t in (src,t1,t2,a0,a1,a2,c0,c1,dst): t.release()
    sc.update(ev_used=ev, night=n, gainR_used=gainR, gainB_used=gainB)
    return out, sc

if __name__ == "__main__":
    repo, inp, outp = sys.argv[1:4]
    ev100 = float(sys.argv[4]) if len(sys.argv) > 4 else 6.0
    iso = int(sys.argv[5]) if len(sys.argv) > 5 else 400
    rig = Rig(repo)
    rgb = np.array(Image.open(inp).convert("RGB"))
    out, sc = process(rig, rgb, ev100, iso)
    Image.fromarray(out).save(outp, quality=95)
    print({k:(round(v,4) if isinstance(v,float) else v) for k,v in sc.items()})
