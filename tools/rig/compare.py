"""Before/after on a real KM5 frame, running the app's actual shaders on Mesa (llvmpipe).

  pip install moderngl numpy scipy pillow   (plus libegl1 libegl-mesa0 on Debian/Ubuntu)
  python3 tools/rig/compare.py OLD_REPO NEW_REPO probe/ab/v3-floor/raw.jpg floor [ev100 iso frames]

OLD_REPO and NEW_REPO are checkouts of this project (e.g. main and this branch). The input
is a passthrough still (the HAL JPEG the shader receives). A synthetic handheld burst is made
from it (half resolution, per-luma noise profile measured from the frame itself, random
sub-pixel shifts) and merged with BurstMerge's own shaders. Writes out/<tag>_before.jpg
(old code, one frame), _after1.jpg (new code, one frame) and _afterN.jpg (new code, merged).
"""
import os, sys, numpy as np
from PIL import Image
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import rig as R, burst as B
oldp, newp, inp, tag = sys.argv[1:5]
ev = float(sys.argv[5]) if len(sys.argv) > 5 else 6.0
iso = int(sys.argv[6]) if len(sys.argv) > 6 else 400
n = int(sys.argv[7]) if len(sys.argv) > 7 else 4
old = R.Rig(oldp); new = R.Rig(newp); M = B.Merger(new, newp)
# The pre-December defaults, for the old checkout.
OLD = dict(contrast=1.26, midOut=0.25, clarity=0.20, ltmShadow=0.45, definition=0.0, vibrance=0.0)
raw = np.array(Image.open(inp).convert('RGB'))
frames, shifts, clean = B.make_burst(raw, n, seed=7)
sigma = min(max(0.012 + 0.010 * np.log2(max(iso, 100) / 100), 0.012), 0.07)
merged = M.merge(frames, shifts, sigma)
os.makedirs('out', exist_ok=True)
for nm, (rg, fr, k, over) in {'before': (old, frames[0], 1, OLD), 'after1': (new, frames[0], 1, None),
                              'afterN': (new, merged, n, None)}.items():
    im, sc = R.process(rg, fr, ev, iso, k, over=over)
    Image.fromarray(im).save(f'out/{tag}_{nm}.jpg', quality=95)
print('wrote out/%s_{before,after1,afterN}.jpg' % tag)
