#!/usr/bin/env python3
"""Pomiar przesuniecia kreski z FOTOGRAFII ekranu tabletu (bug #1).

Szuka wypelnionego bloku znaku kalibracyjnego (duza, zwarta plama czerni)
i raportuje jego srodek. Dla kazdej pary (znak natywny + wypchnieta kopia)
roznica srodkow = przesuniecie w pikselach zdjecia.

Uzycie:
    python measure_offset.py zdjecie.jpg [--scale 0.25] [--min-px 400]

Wynik: lista plamek posortowana po Y, potem po X, oraz sugerowane pary.
"""
import sys
from collections import deque
from PIL import Image

def load(path, scale):
    im = Image.open(path).convert("L")
    w, h = im.size
    if scale != 1.0:
        resample = getattr(getattr(Image, "Resampling", Image), "LANCZOS", 1)
        im = im.resize((int(w * scale), int(h * scale)), resample)
    return im

def blobs(im, thresh=90, min_px=400):
    w, h = im.size
    px = im.load()
    seen = bytearray(w * h)
    out = []
    for y in range(h):
        for x in range(w):
            i = y * w + x
            if seen[i] or px[x, y] > thresh:
                continue
            q = deque([(x, y)])
            seen[i] = 1
            n = 0; sx = 0; sy = 0
            minx = maxx = x; miny = maxy = y
            while q:
                cx, cy = q.popleft()
                n += 1; sx += cx; sy += cy
                if cx < minx: minx = cx
                if cx > maxx: maxx = cx
                if cy < miny: miny = cy
                if cy > maxy: maxy = cy
                for dx, dy in ((1, 0), (-1, 0), (0, 1), (0, -1)):
                    nx, ny = cx + dx, cy + dy
                    if 0 <= nx < w and 0 <= ny < h:
                        j = ny * w + nx
                        if not seen[j] and px[nx, ny] <= thresh:
                            seen[j] = 1
                            q.append((nx, ny))
            if n >= min_px:
                bw = maxx - minx + 1; bh = maxy - miny + 1
                fill = n / float(bw * bh)
                out.append(dict(n=n, cx=sx / n, cy=sy / n, x0=minx, y0=miny,
                                w=bw, h=bh, fill=fill))
    return out

def main():
    if len(sys.argv) < 2:
        print(__doc__); return 1
    path = sys.argv[1]
    scale = 0.25
    min_px = 400
    args = sys.argv[2:]
    for i, a in enumerate(args):
        if a == "--scale": scale = float(args[i + 1])
        if a == "--min-px": min_px = int(args[i + 1])

    im = load(path, scale)
    bs = blobs(im, min_px=min_px)
    # blok znaku: zwarty, kwadratowy, duzy
    blocks = [b for b in bs if b["fill"] > 0.55 and 0.6 < b["w"] / max(1, b["h"]) < 1.7]
    blocks.sort(key=lambda b: (round(b["cy"] / 40), b["cx"]))
    print(f"zdjecie {im.size[0]}x{im.size[1]} (skala {scale}), plamek: {len(bs)}, blokow: {len(blocks)}")
    for i, b in enumerate(blocks):
        print(f"  B{i:02d}  srodek=({b['cx']:.1f},{b['cy']:.1f})  rozmiar={b['w']}x{b['h']}  px={b['n']}")
    # pary: kolejne bloki blisko siebie (ta sama para znak+kopia)
    print("\npary (najblizszy sasiad) -> przesuniecie w px zdjecia:")
    used = set()
    for i, a in enumerate(blocks):
        if i in used: continue
        best = None; bd = 1e9
        for j, b in enumerate(blocks):
            if i == j or j in used: continue
            d = ((a["cx"] - b["cx"]) ** 2 + (a["cy"] - b["cy"]) ** 2) ** 0.5
            if d < bd: bd = d; best = j
        if best is not None and bd < 400:
            b = blocks[best]
            print(f"  para ({i},{best}): dx={b['cx']-a['cx']:+.1f} dy={b['cy']-a['cy']:+.1f} (d={bd:.0f})")
            used.add(i); used.add(best)
    return 0

if __name__ == "__main__":
    sys.exit(main())
