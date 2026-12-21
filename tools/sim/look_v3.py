"""
v3 look, prototyped here before it is ported to SmileShader.

Calibrated against iPhone 13 Pro Max samples (GSMArena daylight/night set, and the
user's indoor reference pair). What changed from v2, and why:

  * Tone is mapped on LUMINANCE, then RGB is scaled by the ratio. v2 ran the curve
    per channel, which raises saturation wherever the curve is steep (shadows and
    lower mids) and shifts hue - wood went orange. Measured: shadow chroma 3-5x
    the iPhone's.
  * Colour falls off in shadows and highlights and peaks in the mids - the iPhone's
    measured chroma-by-band profile (shadows ~0.02-0.03, mids ~0.10).
  * Exposure target depends on how bright the scene actually is (EV100), so a
    night scene stays a night scene (iPhone night median ~25/255).
  * Deeper blacks and a real S-curve: iPhone tonal spread (luma sd) is 60-68,
    v2 was ~51.

    python3 tools/sim/look_v3.py raw.jpg out.jpg [ev100]
"""
import sys
import numpy as np
from scipy import ndimage as nd
sys.path.insert(0, __file__.rsplit('/', 1)[0])
from sim import L, KB, KR, GB, GR, s2l, l2s, box_down, up, guided_ab, chroma_dn, luma_nr, smoothstep, load, save


def filmic(x, contrast, shoulder, mid_out, white):
    """Lottes curve on linear luminance, anchored 0.18 -> mid_out and white -> 1."""
    MI = 0.18
    ha, hda = white ** contrast, white ** (contrast * shoulder)
    ia, ida = MI ** contrast, MI ** (contrast * shoulder)
    den = (hda - ida) * mid_out
    b = (-ia + ha * mid_out) / den
    c = (hda * ia - ha * ida * mid_out) / den
    x = np.maximum(x, 1e-7)
    return np.clip(x ** contrast / (x ** (contrast * shoulder) * b + c), 0, 1)


def key_target(ev100):
    """Linear scene key to aim for, by absolute scene brightness.
    Calibrated to iPhone medians: daylight ~130/255, indoor ~117, night ~25-60.
    Indoors (EV ~4-7) the iPhone still renders near daylight brightness; only real
    night (EV <= 2) is allowed to stay dark."""
    t = np.clip((ev100 - 1.0) / 5.0, 0, 1)
    t = t * t * (3 - 2 * t)
    return 0.04 + (0.15 - 0.04) * t


def scene_stats(c):
    g = box_down(c, max(1, c.shape[0] // 32))
    lin = s2l(g)
    y = np.sort((lin @ L).ravel())
    n = len(y)
    key = np.exp(np.log(np.clip(y[int(n * .05):int(n * .95)], 1e-4, 1)).mean())
    p98 = y[int(n * .98)]
    black = float(np.clip(y[int(n * .005)] * 0.85, 0, 0.02))
    return key, p98, black


def wb_gains(c, strength=0.25, warm=0.01, warm_keep=0.3):
    g = box_down(c, max(1, c.shape[0] // 32)).reshape(-1, 3)
    lin = s2l(g); y = lin @ L
    mx, mn = lin.max(1), lin.min(1); sat = (mx - mn) / np.maximum(mx, 1e-4)
    ok = (y > .004) & (y < np.percentile(y, 92)) & (sat < .5) & (mx < .9)
    e = (lin[ok] ** 6).mean(0) ** (1 / 6)
    rr = np.clip(e[1] / e[0], .8, 1.25); bb = np.clip(e[1] / e[2], .8, 1.25)
    r = 1 + (rr - 1) * strength * (warm_keep if rr < 1 else 1)
    b = 1 + (bb - 1) * strength * (warm_keep if bb > 1 else 1)
    return r * (1 + warm), b * (1 - warm * .8)


P = dict(
    lumaNr=.75 * .35, chromaNr=.9,
    ltm=.55, ltmShadow=.45, ltmHigh=.30,
    clarity=.30, sharp=.45, nfloor=.010,
    contrast=1.32, shoulder=.86, midOut=.25,
    satShadow=.55, satMid=1.06, satHigh=1.0,
    maxLift=1.4,
)


def look(c, p=P, ev100=6.0):
    key, p98, black = scene_stats(c)
    ev = np.log2(key_target(ev100) / key)
    ev = min(ev, np.log2(2.4 / max(p98, 1e-3)))
    ev = float(np.clip(ev, -1.0, p['maxLift']))
    gr, gb = wb_gains(c)

    # --- detail layers, in display space (unchanged from v2) ---
    luma = c @ L
    a, b = guided_ab(luma); base = np.clip(up(a, luma.shape) * luma + up(b, luma.shape), 0, 1)
    y = luma_nr(c, base, p['lumaNr'])
    cc = np.stack([(c[..., 2] - luma) / KB, (c[..., 0] - luma) / KR], -1)
    cc = cc + (chroma_dn(c) - cc) * p['chromaNr']
    c = np.clip(np.stack([y + KR * cc[..., 1], y - GR * cc[..., 1] - GB * cc[..., 0], y + KB * cc[..., 0]], -1), 0, 1)
    luma = c @ L
    sh = 1 - smoothstep(0, .45, base); hi = smoothstep(.65, 1, base)
    g = np.clip(1 + p['ltm'] * (p['ltmShadow'] * sh - p['ltmHigh'] * hi), .7, 2.0)
    c = np.clip(c * g[..., None], 0, 1)
    det = luma - base; room = 1 - np.abs(base * 2 - 1)
    gate = smoothstep(p['nfloor'], p['nfloor'] * 3, np.abs(det))
    c = np.clip(c + (det * p['clarity'] * room * gate)[..., None], 0, 1)

    # --- tone on luminance; colour scaled by the ratio in DISPLAY space ---
    # A linear-light ratio preserves linear chromaticity, but brightening a colour
    # that way raises its display saturation (floor: HLS sat 0.33 in -> 0.46 out,
    # stock 0.28). Scaling the display-encoded colour keeps (max-min)/max - the
    # perceived saturation - and hue exactly; band factors then set the look.
    # House yellow lean (BASELINE gains) on top of the estimate, as the device does.
    wbd = (np.array([gr, 1, gb]) * np.array(p.get('gains', (1.015, 1.0, 0.91)))) ** (1 / 2.4)
    cw = c * wbd
    Yd = np.maximum(cw @ L, 1e-4)
    Y = np.maximum((s2l(Yd) - black) / (1 - black), 0) * (2 ** ev)
    Yt = filmic(Y, p['contrast'], p['shoulder'], p['midOut'], max(1.0, 2 ** ev))
    Ydo = l2s(Yt)
    scale = Ydo / Yd
    # Colour grows slower than brightness when lifting: scale^p, p<1.
    kc = np.where(scale > 1, scale ** p.get('chromaPow', 1.0), scale ** p.get('chromaPowDown', 1.0))
    out = Ydo[..., None] + (cw - Yd[..., None]) * kc[..., None]
    # Soft knee on the largest channel instead of pinning it at 1.
    knee = p.get('knee', 1.0)
    mx = out.max(-1)
    if knee < 1.0:
        mt = np.where(mx > knee, knee + (1 - knee) * np.tanh((mx - knee) / (1 - knee)), mx)
    else:
        mt = np.minimum(mx, 1.0)
    k = np.where(mx > mt, (mt - Ydo) / np.maximum(mx - Ydo, 1e-6), 1.0)
    out = np.clip(Ydo[..., None] + (out - Ydo[..., None]) * np.clip(k, 0, 1)[..., None], 0, 1)
    # Skin / red-orange nudge toward warm brown.
    sk = p.get('skin', 0.0)
    if sk > 0:
        R, G, B = out[..., 0], out[..., 1], out[..., 2]
        rng = np.maximum(R - B, 1e-4)
        hh = np.clip((G - B) / rng, 0, 1)
        sat = (R - B) / np.maximum(R, 1e-4)
        w = (R >= G) * (G >= B) * (1 - smoothstep(0.25, 0.45, hh)) * smoothstep(0.08, 0.25, sat) * (1 - smoothstep(0.88, 1.0, R))
        out[..., 1] = G + rng * sk * w

    # --- colour by tonal band: neutral shadows, rich mids, clean highlights ---
    yo = out @ L
    f = (p['satShadow'] + (p['satMid'] - p['satShadow']) * smoothstep(.04, .35, yo))
    f = f + (p['satHigh'] - p['satMid']) * smoothstep(.70, .95, yo)
    out = np.clip(yo[..., None] + (out - yo[..., None]) * f[..., None], 0, 1)

    # --- one sharpen, at the end, gated by the noise floor ---
    if p['sharp'] > 0:
        y0 = out @ L
        hf = y0 - nd.gaussian_filter(y0, 1.0)
        gs = smoothstep(p['nfloor'] * .6, p['nfloor'] * 2, np.abs(hf))
        out = np.clip(out + (np.clip(hf, -.06, .06) * p['sharp'] * gs)[..., None], 0, 1)
    return out, dict(ev=ev, key=key, black=black, wb=(gr, gb))


if __name__ == '__main__':
    c = load(sys.argv[1], int(sys.argv[4]) if len(sys.argv) > 4 else None)
    ev100 = float(sys.argv[3]) if len(sys.argv) > 3 else 6.0
    out, info = look(c, P, ev100)
    print({k: (round(v, 3) if isinstance(v, float) else v) for k, v in info.items()})
    save(out, sys.argv[2])
