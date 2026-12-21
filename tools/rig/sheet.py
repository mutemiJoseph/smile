import sys
from PIL import Image, ImageDraw
# usage: sheet.py out.jpg label1=img1 label2=img2 ...  (full view + 100% centre crop)
out = sys.argv[1]; items = [a.split('=',1) for a in sys.argv[2:]]
W = 420; tiles = []
for lab, p in items:
    im = Image.open(p).convert('RGB')
    full = im.resize((W, int(im.height*W/im.width)))
    cx, cy = im.width//2, im.height//2; c = 210
    crop = im.crop((cx-c, cy-c, cx+c, cy+c))
    t = Image.new('RGB', (W, full.height + W + 40), (12,12,16)); d = ImageDraw.Draw(t)
    d.text((4,2), lab, fill=(255,255,255)); t.paste(full, (0,18)); t.paste(crop, (0, full.height+38))
    d.text((4, full.height+22), '100% centre', fill=(200,200,200)); tiles.append(t)
H = max(t.height for t in tiles); s = Image.new('RGB', (W*len(tiles)+6*(len(tiles)-1), H), (12,12,16))
for i,t in enumerate(tiles): s.paste(t, (i*(W+6), 0))
s.save(out, quality=90)
