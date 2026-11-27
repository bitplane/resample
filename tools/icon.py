"""Makes Resample's icon: the waveform of the word "Ree-sample", with "sample" selected.

The bars are the real recording's envelope (promo/voices/kokoro/emma_resample.wav), split into
"re" and "sample" where the editor would select them, under the editor's own blue selection with
its two handles, in the app's colours.

    python3 tools/icon.py

writes the adaptive icon's layers to app/src/main/res/drawable/ (ic_launcher_background,
ic_launcher_foreground, ic_launcher_monochrome) and promo/icon/icon.svg, from which the Play
Store's 512 px icon is rendered (promo/icon/play-icon.png, by headless Chromium).
"""
import math
import shutil
import struct
import subprocess
import tempfile
import wave
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
VOICE = ROOT / "promo/voices/kokoro/emma_resample.wav"
RES = ROOT / "app/src/main/res/drawable"
PROMO = ROOT / "promo/icon"

TEAL, PALE, BLUE, BG_TOP, BG_BOTTOM = "#45C9BC", "#E4FFFB", "#4DA3FF", "#1E232A", "#111316"
BARS = 17
SELECTED_FROM = 5  # the bar where "sample" starts
SCALE = 0.8  # of the art about the centre, to sit well inside the safe zone


def envelope(bars):
    """Peak of each of [bars] stretches of the voiced part of the word, 0 to 1."""
    w = wave.open(str(VOICE))
    r, n = w.getframerate(), w.getnframes()
    x = struct.unpack(f"<{n}h", w.readframes(n))
    hop = r // 200
    rms = [math.sqrt(sum(v * v for v in x[i:i + hop]) / hop) for i in range(0, n - hop, hop)]
    m = max(rms)
    on = next(i for i, v in enumerate(rms) if v > m * 0.05)
    off = len(rms) - 1 - next(i for i, v in enumerate(reversed(rms)) if v > m * 0.05)
    a, b = on * hop, (off + 1) * hop
    seg = (b - a) / bars
    env = [max(abs(v) for v in x[int(a + k * seg):int(a + (k + 1) * seg)]) for k in range(bars)]
    return [v / max(env) for v in env]


def shapes():
    """The art on the 108-unit canvas, before scaling: (kind, colour, alpha, geometry)."""
    x0, x1, cy, hmax, hmin = 22.0, 86.0, 54.0, 46.0, 5.0
    step = (x1 - x0) / BARS
    w = step * 0.5
    s0 = x0 + step * SELECTED_FROM
    out = [("rect", BLUE, 0.28, (s0, 26.0, x1 - s0, 56.0, 3.0))]
    for k, e in enumerate(envelope(BARS)):
        h = hmin + (hmax - hmin) * e
        out.append(("rect", PALE if k >= SELECTED_FROM else TEAL, 1.0, (x0 + k * step + (step - w) / 2, cy - h / 2, w, h, w / 2)))
    out += [("circle", BLUE, 1.0, (s0, 82.0, 3.2)), ("circle", BLUE, 1.0, (x1, 82.0, 3.2))]
    return out


def rect_path(x, y, w, h, r):
    r = min(r, w / 2, h / 2)
    f = lambda v: f"{v:.3f}".rstrip("0").rstrip(".")
    return (f"M{f(x + r)},{f(y)}h{f(w - 2 * r)}a{f(r)},{f(r)} 0 0 1 {f(r)},{f(r)}v{f(h - 2 * r)}"
            f"a{f(r)},{f(r)} 0 0 1 {f(-r)},{f(r)}h{f(-(w - 2 * r))}a{f(r)},{f(r)} 0 0 1 {f(-r)},{f(-r)}"
            f"v{f(-(h - 2 * r))}a{f(r)},{f(r)} 0 0 1 {f(r)},{f(-r)}z")


def circle_path(cx, cy, r):
    return f"M{cx - r:.3f},{cy:.3f}a{r},{r} 0 1 0 {2 * r},0a{r},{r} 0 1 0 {-2 * r},0z"


def path(kind, g):
    return rect_path(*g) if kind == "rect" else circle_path(*g)


def vector(body, comment):
    return (f'<?xml version="1.0" encoding="utf-8"?>\n<!-- {comment} Made by tools/icon.py. -->\n'
            '<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
            '    xmlns:aapt="http://schemas.android.com/aapt"\n'
            '    android:width="108dp"\n    android:height="108dp"\n'
            '    android:viewportWidth="108"\n    android:viewportHeight="108">\n' + body + "</vector>\n")


def group(paths):
    return (f'    <group android:pivotX="54" android:pivotY="54" android:scaleX="{SCALE}" android:scaleY="{SCALE}">\n'
            + paths + "    </group>\n")


def android():
    RES.mkdir(parents=True, exist_ok=True)
    background = vector(
        '    <path android:pathData="M0,0h108v108h-108z">\n'
        '        <aapt:attr name="android:fillColor">\n'
        '            <gradient android:type="linear" android:startX="54" android:startY="0" android:endX="54" android:endY="108">\n'
        f'                <item android:offset="0" android:color="{BG_TOP}" />\n'
        f'                <item android:offset="1" android:color="{BG_BOTTOM}" />\n'
        '            </gradient>\n        </aapt:attr>\n    </path>\n',
        "The icon's background: the editor's dark studio grey.")
    fg = "".join(
        f'        <path android:fillColor="{c}"' + (f' android:fillAlpha="{a}"' if a < 1 else "") + f' android:pathData="{path(k, g)}" />\n'
        for k, c, a, g in shapes())
    mono = "".join(
        '        <path android:fillColor="#FFFFFF"' + (f' android:fillAlpha="0.35"' if a < 1 else "") + f' android:pathData="{path(k, g)}" />\n'
        for k, c, a, g in shapes())
    (RES / "ic_launcher_background.xml").write_text(background)
    (RES / "ic_launcher_foreground.xml").write_text(vector(group(fg), 'The word "Ree-sample" as a waveform, "sample" selected.'))
    (RES / "ic_launcher_monochrome.xml").write_text(vector(group(mono), "The foreground in one colour, for themed icons."))


def svg():
    """The icon as the launcher shows it (the middle 72 units, unmasked), for the Play Store."""
    art = "".join(
        f'<path d="{path(k, g)}" fill="{c}"' + (f' fill-opacity="{a}"' if a < 1 else "") + "/>" for k, c, a, g in shapes())
    return ('<svg xmlns="http://www.w3.org/2000/svg" width="512" height="512" viewBox="18 18 72 72">'
            f'<defs><linearGradient id="bg" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="{BG_TOP}"/>'
            f'<stop offset="1" stop-color="{BG_BOTTOM}"/></linearGradient></defs>'
            '<rect x="18" y="18" width="72" height="72" fill="url(#bg)"/>'
            f'<g transform="translate(54 54) scale({SCALE}) translate(-54 -54)">{art}</g></svg>\n')


def play_icon():
    PROMO.mkdir(parents=True, exist_ok=True)
    (PROMO / "icon.svg").write_text(svg())
    chromium = shutil.which("chromium-browser") or shutil.which("chromium") or shutil.which("google-chrome")
    if not chromium:
        print("No Chromium: promo/icon/play-icon.png not rendered")
        return
    with tempfile.TemporaryDirectory(dir=Path.home()) as tmp:
        page = Path(tmp) / "icon.html"
        page.write_text(f"<!doctype html><style>body{{margin:0}}</style>{svg()}")
        shot = Path(tmp) / "icon.png"
        subprocess.run([chromium, "--headless", "--disable-gpu", "--hide-scrollbars", "--window-size=512,512",
                        f"--screenshot={shot}", page.as_uri()], check=True, capture_output=True)
        shutil.copy(shot, PROMO / "play-icon.png")


if __name__ == "__main__":
    android()
    play_icon()
    print("icon written")
