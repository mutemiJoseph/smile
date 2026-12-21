"""
Side-by-side comparison sheet: full frames on the top row, 100% centre crops
underneath. The crops matter most - grain, colour noise and blocking are
invisible at screen size, which is how they survived earlier tuning.

    python3 tools/sim/sheet.py out.jpg smile.jpg stock.jpg [iphone.jpg]
"""
import sys
from PIL import Image, ImageDraw


def main(out, paths):
    ims = [Image.open(p).convert("RGB") for p in paths]
    H, C = 560, 420
    tops = [i.resize((round(i.width * H / i.height), H), Image.LANCZOS) for i in ims]
    crops = []
    for i in ims:
        w, h = i.size
        crops.append(i.crop((w // 2 - C // 2, h // 2 - C // 2, w // 2 + C // 2, h // 2 + C // 2)))
    colw = [max(t.width, C) for t in tops]
    W = sum(colw) + 10 * (len(ims) - 1)
    sheet = Image.new("RGB", (W, 24 + H + 24 + C), (12, 12, 16))
    d = ImageDraw.Draw(sheet)
    x = 0
    for p, t, c, cw in zip(paths, tops, crops, colw):
        d.text((x + 4, 6), p.split("/")[-1], fill=(235, 235, 235))
        sheet.paste(t, (x, 24))
        d.text((x + 4, 24 + H + 6), "100% centre", fill=(170, 170, 170))
        sheet.paste(c, (x, 24 + H + 24))
        x += cw + 10
    sheet.save(out, quality=92)


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2:])
