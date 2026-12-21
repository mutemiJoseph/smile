"""
Image-quality metrics for the A/B rig, matching the acceptance criteria in
docs/imaging-plan.md section 3.

Everything is measured at a common scale (long edge 1500 px) except the
noise and pixel-level measures, which need native resolution and use a
centre crop instead. Comparing high-frequency energy between a 12 MP file and
a downsampled screenshot is meaningless, so the two are never mixed.

    python3 tools/sim/metrics.py a.jpg b.jpg ...
"""
import sys
import numpy as np
from PIL import Image
from scipy import ndimage as nd

L = np.array([.2126, .7152, .0722])


def load(path, long_edge=None):
    im = Image.open(path).convert("RGB")
    if long_edge and max(im.size) > long_edge:
        s = long_edge / max(im.size)
        im = im.resize((round(im.width * s), round(im.height * s)), Image.LANCZOS)
    return np.asarray(im).astype(np.float32) / 255


def centre_crop(path, size=1024):
    im = Image.open(path).convert("RGB")
    w, h = im.size
    box = (w // 2 - size // 2, h // 2 - size // 2, w // 2 + size // 2, h // 2 + size // 2)
    return np.asarray(im.crop(box)).astype(np.float32) / 255


def flat_mask(y, q=0.30):
    """Pixels in the flattest 30% by local gradient: where noise is visible
    and real texture is least likely to be counted as noise."""
    g = nd.gaussian_filter(np.hypot(nd.sobel(y, 0), nd.sobel(y, 1)), 2)
    return g < np.quantile(g, q)


def measure(path):
    c = load(path, 1500)
    y = c @ L
    mx, mn = c.max(2), c.min(2)
    sat = (mx - mn) / np.maximum(mx, 1e-3)
    neutral = (y > .2) & (y < .8) & (sat < .35)
    r = {
        "p1": np.percentile(y, 1) * 255, "p50": np.percentile(y, 50) * 255,
        "p99": np.percentile(y, 99) * 255,
        "clip%": (mx > .98).mean() * 100,
        "sat": sat.mean(),
        "R/B": c[..., 0][neutral].mean() / max(c[..., 2][neutral].mean(), 1e-3),
        # Fine-detail energy at common scale: texture plus noise.
        "hf": np.abs(nd.laplace(y)).mean() * 1000,
    }

    # Native-resolution measures on a centre crop.
    n = centre_crop(path)
    ny = n @ L
    fm = flat_mask(ny)
    hp = ny - nd.gaussian_filter(ny, 1.5)
    r["noiseY"] = hp[fm].std() * 1000
    cb = (n[..., 2] - ny) / 1.8556
    cr = (n[..., 0] - ny) / 1.5748
    chp = np.hypot(cb - nd.gaussian_filter(cb, 3), cr - nd.gaussian_filter(cr, 3))
    r["noiseC"] = chp[fm].mean() * 1000
    # Blockiness: energy on 8-px grid boundaries relative to elsewhere. ~1.0 is
    # clean; JPEG blocking or texel-duplication pushes it up.
    d = np.abs(np.diff(ny, axis=1))
    cols = np.arange(d.shape[1])
    r["block"] = d[:, cols % 8 == 7].mean() / max(d[:, cols % 8 != 7].mean(), 1e-6)
    # Halo / overshoot: at strong edges, how far the high-pass swings beyond
    # the edge step (approximated by the local range).
    edge = np.hypot(nd.sobel(ny, 0), nd.sobel(ny, 1))
    em = edge > np.quantile(edge, .99)
    hp4 = ny - nd.gaussian_filter(ny, 4)
    rng = nd.maximum_filter(ny, 9) - nd.minimum_filter(ny, 9)
    r["halo"] = float(np.median(np.abs(hp4[em]) / np.maximum(rng[em], 1e-3)))
    return r


COLS = ["p1", "p50", "p99", "clip%", "sat", "R/B", "hf", "noiseY", "noiseC", "block", "halo"]


def table(paths):
    head = f"{'file':28s}" + "".join(f"{c:>8s}" for c in COLS)
    lines = [head]
    for p in paths:
        m = measure(p)
        lines.append(f"{p.split('/')[-1][:28]:28s}" + "".join(
            f"{m[c]:8.1f}" if abs(m[c]) >= 10 else f"{m[c]:8.3f}" for c in COLS))
    return "\n".join(lines)


if __name__ == "__main__":
    print(table(sys.argv[1:]))
