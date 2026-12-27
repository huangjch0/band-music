#!/usr/bin/env python3
"""Generate preview.png (336x480 RGB) for probe/ and carrier/ watchfaces.

Pure PIL shapes + text; the packer (scripts/package_lua_watchface.py)
requires an 8-bit RGB/RGBA PNG of exactly the watchface size.
Re-run after changing artwork:  python3 watchface/make_previews.py
"""
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont

W, H = 336, 480
HERE = Path(__file__).resolve().parent
CJK = "/usr/share/fonts/opentype/noto/NotoSerifCJK-Bold.ttc"
SANS = "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"


def font(path, size):
    try:
        return ImageFont.truetype(path, size)
    except OSError:
        return ImageFont.load_default()


def centered(draw, y, text, fnt, fill):
    box = draw.textbbox((0, 0), text, font=fnt)
    draw.text(((W - (box[2] - box[0])) / 2 - box[0], y), text, font=fnt, fill=fill)


def base():
    img = Image.new("RGB", (W, H), (7, 17, 31))  # 0x07111F, matches main.lua bg
    return img, ImageDraw.Draw(img)


def probe():
    img, d = base()
    # magnifier: ring + handle
    d.ellipse([88, 90, 248, 250], outline=(95, 184, 255), width=14)
    d.line([228, 228, 292, 292], fill=(95, 184, 255), width=22)
    d.ellipse([140, 142, 196, 198], fill=(191, 217, 255))
    centered(d, 320, "BandMusic", font(SANS, 40), (255, 255, 255))
    centered(d, 375, "探针 PROBE", font(CJK, 36), (143, 240, 164))
    centered(d, 430, "点按翻页 · 拍照反馈", font(CJK, 22), (143, 163, 191))
    return img


def carrier():
    img, d = base()
    # music note: head ellipse + stem + beam
    d.ellipse([96, 210, 176, 268], fill=(95, 184, 255))
    d.rectangle([162, 92, 178, 238], fill=(95, 184, 255))
    d.polygon([(162, 92), (248, 116), (248, 160), (162, 136)], fill=(143, 240, 164))
    d.ellipse([196, 196, 268, 248], fill=(143, 240, 164))
    d.rectangle([254, 116, 268, 222], fill=(143, 240, 164))
    centered(d, 300, "BandMusic", font(SANS, 40), (255, 255, 255))
    centered(d, 355, "载歌表盘", font(CJK, 38), (191, 217, 255))
    centered(d, 420, "打开自动释放歌曲", font(CJK, 22), (143, 163, 191))
    return img


def main():
    for name, make in (("probe", probe), ("carrier", carrier)):
        out = HERE / name / "preview.png"
        make().save(out, "PNG")
        print(f"{out}: {W}x{H} RGB")


if __name__ == "__main__":
    main()
