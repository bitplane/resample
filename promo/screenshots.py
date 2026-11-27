"""Frames the store screenshots: a headline over each screen from the PromoStills device task.

Usage: python3 promo/screenshots.py [OUT_DIR]
Reads promo/out/stills/NAME.png (1080x1920), writes OUT_DIR/NN-NAME.png (1080x1920, 9:16), by
default promo/out/screenshots/.
"""
import sys
from pathlib import Path

from PIL import Image, ImageDraw, ImageFilter, ImageFont

ROOT = Path(__file__).resolve().parent.parent
STILLS = ROOT / "promo/out/stills"
BOLD = "/usr/share/fonts/truetype/noto/NotoSans-Bold.ttf"
REGULAR = "/usr/share/fonts/truetype/noto/NotoSans-Regular.ttf"
W, H = 1080, 1920
TOP, BOTTOM = (0x1E, 0x23, 0x2A), (0x11, 0x13, 0x16)
DIM = (0x9A, 0xA5, 0xB1)
TEAL = (0x45, 0xC9, 0xBC)

SHOTS = [
    ("record", "Record anything", "It keeps going with the screen off"),
    ("equalizer", "Shape your sound", "50+ effects, easy to find"),
    ("reverb", "Hear it before you apply it", "Effects play live as you move the sliders"),
    ("spectrogram", "See your sound", "Waveform or spectrogram, zoom right in"),
]


def background():
    bg = Image.new("RGB", (W, H))
    d = ImageDraw.Draw(bg)
    for y in range(H):
        t = y / (H - 1)
        d.line([(0, y), (W, y)], fill=tuple(round(a + (b - a) * t) for a, b in zip(TOP, BOTTOM)))
    return bg


def rounded(img, radius):
    mask = Image.new("L", img.size, 0)
    ImageDraw.Draw(mask).rounded_rectangle([0, 0, img.width - 1, img.height - 1], radius, fill=255)
    return mask


def frame(name, headline, line):
    shot = Image.open(STILLS / f"{name}.png").convert("RGB")
    img = background()
    d = ImageDraw.Draw(img)
    big = ImageFont.truetype(BOLD, 84)
    small = ImageFont.truetype(REGULAR, 42)
    d.text((W / 2, 150), headline, font=big, fill="white", anchor="mm")
    d.rounded_rectangle([W / 2 - 40, 214, W / 2 + 40, 222], 4, fill=TEAL)
    d.text((W / 2, 278), line, font=small, fill=DIM, anchor="mm")

    h = 1500
    w = round(shot.width * h / shot.height)
    shot = shot.resize((w, h), Image.LANCZOS)
    x, y = (W - w) // 2, 370
    mask = rounded(shot, 46)
    shadow = Image.new("L", (W, H), 0)
    shadow.paste(mask, (x, y + 18))
    shadow = shadow.filter(ImageFilter.GaussianBlur(28))
    img.paste(Image.new("RGB", (W, H), (0, 0, 0)), (0, 0), shadow.point(lambda v: v * 0.6))
    img.paste(shot, (x, y), mask)
    ImageDraw.Draw(img).rounded_rectangle([x - 1, y - 1, x + w, y + h], 47, outline=(0x2A, 0x30, 0x38), width=2)
    return img


def main():
    out = Path(sys.argv[1]) if len(sys.argv) > 1 else ROOT / "promo/out/screenshots"
    out.mkdir(parents=True, exist_ok=True)
    for i, (name, headline, line) in enumerate(SHOTS, 1):
        path = out / f"{i:02d}-{name}.png"
        frame(name, headline, line).save(path, optimize=True)
        print(path)


if __name__ == "__main__":
    main()
