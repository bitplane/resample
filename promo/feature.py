"""The Play Store feature graphic (1024x500): the icon's waveform of "Ree-sample", made big.

Usage: python3 promo/feature.py [OUT_DIR]   (default promo/out/feature/)
Writes feature-a.png and feature-b.png, two layouts, rendered by headless Chromium.
"""
import importlib.util
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
spec = importlib.util.spec_from_file_location("icon", ROOT / "tools/icon.py")
icon = importlib.util.module_from_spec(spec)
spec.loader.exec_module(icon)

TAGLINE = "Record. Edit. Play with it."
W, H = 1024, 500


def waveform(x0, x1, cy, hmax, bars, selected_from, handles=True):
    """The word as bars from x0 to x1, "sample" (from bar selected_from) under the selection."""
    env = icon.envelope(bars)
    step = (x1 - x0) / bars
    w = step * 0.5
    s0 = x0 + step * selected_from
    pad = hmax * 0.08
    out = [f'<rect x="{s0:.1f}" y="{cy - hmax / 2 - pad:.1f}" width="{x1 - s0:.1f}" height="{hmax + 2 * pad:.1f}" rx="{hmax * 0.05:.1f}" fill="{icon.BLUE}" fill-opacity="0.26"/>']
    for k, e in enumerate(env):
        h = hmax * 0.1 + hmax * 0.9 * e
        c = icon.PALE if k >= selected_from else icon.TEAL
        out.append(f'<rect x="{x0 + k * step + (step - w) / 2:.1f}" y="{cy - h / 2:.1f}" width="{w:.1f}" height="{h:.1f}" rx="{w / 2:.1f}" fill="{c}"/>')
    if handles:
        r = hmax * 0.055
        for x in (s0, x1):
            out.append(f'<circle cx="{x:.1f}" cy="{cy + hmax / 2 + pad:.1f}" r="{r:.1f}" fill="{icon.BLUE}"/>')
    return "".join(out)


def page(body):
    return ("<!doctype html><meta charset=utf-8><style>"
            "body{margin:0;width:1024px;height:500px;overflow:hidden;font-family:'Noto Sans',sans-serif;"
            f"background:linear-gradient({icon.BG_TOP},{icon.BG_BOTTOM})}}"
            ".name{color:white;font-weight:700}.tag{color:#9AA5B1}</style>" + body)


def layout_a():
    """The icon and the name on the left; the word's waveform, big, on the right."""
    art = waveform(520, 970, 250, 300, 30, 9)
    icon_svg = icon.svg().replace('width="512" height="512"', 'width="120" height="120"')
    return page(
        f'<div style="position:absolute;left:64px;top:118px;width:120px;height:120px;border-radius:28px;overflow:hidden">{icon_svg}</div>'
        '<div class="name" style="position:absolute;left:62px;top:262px;font-size:76px;line-height:1">Resample</div>'
        f'<div class="tag" style="position:absolute;left:66px;top:356px;font-size:30px">{TAGLINE}</div>'
        f'<svg style="position:absolute;left:0;top:0" width="{W}" height="{H}">{art}</svg>')


def layout_b():
    """The waveform right across; the name big above it."""
    art = waveform(80, 944, 326, 186, 48, 14)
    return page(
        f'<svg style="position:absolute;left:0;top:0" width="{W}" height="{H}">{art}</svg>'
        '<div class="name" style="position:absolute;left:0;right:0;top:44px;text-align:center;font-size:84px;line-height:1">Resample</div>'
        f'<div class="tag" style="position:absolute;left:0;right:0;top:138px;text-align:center;font-size:28px">{TAGLINE}</div>')


def render(html, path):
    chromium = shutil.which("chromium-browser") or shutil.which("chromium") or shutil.which("google-chrome")
    with tempfile.TemporaryDirectory(dir=Path.home()) as tmp:
        p = Path(tmp) / "page.html"
        p.write_text(html)
        shot = Path(tmp) / "shot.png"
        subprocess.run([chromium, "--headless", "--disable-gpu", "--hide-scrollbars", f"--window-size={W},{H}",
                        f"--screenshot={shot}", p.as_uri()], check=True, capture_output=True)
        shutil.copy(shot, path)


def main():
    out = Path(sys.argv[1]) if len(sys.argv) > 1 else ROOT / "promo/out/feature"
    out.mkdir(parents=True, exist_ok=True)
    for name, html in (("a", layout_a()), ("b", layout_b())):
        render(html, out / f"feature-{name}.png")
        print(out / f"feature-{name}.png")


if __name__ == "__main__":
    main()
