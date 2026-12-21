import os
from PIL import Image, ImageDraw

OUT = 'D:/日迹/app/www/icons'


def draw_icon(px):
    k = 4
    S = px * k
    s = S / 108.0
    img = Image.new('RGB', (S, S), '#F3E9DB')
    d = ImageDraw.Draw(img)
    # 圆角方块
    d.rounded_rectangle([30 * s, 30 * s, 78 * s, 78 * s], radius=9.6 * s, fill='#C0533A')
    # 勾
    w = 5 * s
    pts = [(42.6 * s, 54.6 * s), (50.4 * s, 62.4 * s), (66 * s, 45 * s)]
    d.line(pts, fill='#FFF8F0', width=int(round(w)), joint='curve')
    r = w / 2.0
    for x, y in pts:
        d.ellipse([x - r, y - r, x + r, y + r], fill='#FFF8F0')
    # 右上角小圆点
    cx, cy, rr = 79.2 * s, 28.8 * s, 3.6 * s
    d.ellipse([cx - rr, cy - rr, cx + rr, cy + rr], fill='#E3B566')
    return img.resize((px, px), Image.LANCZOS)


os.makedirs(OUT, exist_ok=True)
for size, name in [(180, 'apple-touch-icon.png'), (192, 'icon-192.png'), (512, 'icon-512.png')]:
    im = draw_icon(size)
    path = os.path.join(OUT, name)
    im.save(path, 'PNG', optimize=True)
    print(name, size, os.path.getsize(path), 'bytes')
