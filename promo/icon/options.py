"""Icon options for Resample, drawn from the waveform of the word "Ree-sample" itself.

Writes OUT/options.html: each option as an adaptive icon (108-unit canvas, art inside the 66-unit
safe zone), shown under round and squircle masks, large and at home-screen size, on dark and light
wallpapers. Usage: python3 options.py VOICE.wav OUT_DIR
"""
import math
import struct
import sys
import wave
from pathlib import Path

TEAL, AMBER, BLUE, PALE, BG, BG2 = "#45C9BC", "#FFB020", "#4DA3FF", "#E4FFFB", "#111316", "#1E232A"


def envelope(path, bars):
    w = wave.open(str(path))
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
    mm = max(env)
    return [v / mm for v in env]


def bars(env, x0, x1, cy, hmax, hmin, colour, gap=0.5, fill=None):
    n = len(env)
    step = (x1 - x0) / n
    w = step * (1 - gap)
    out = []
    for k, e in enumerate(env):
        h = hmin + (hmax - hmin) * e
        c = fill(k) if fill else colour
        out.append(f'<rect x="{x0 + k * step + (step - w) / 2:.2f}" y="{cy - h / 2:.2f}" width="{w:.2f}" height="{h:.2f}" rx="{w / 2:.2f}" fill="{c}"/>')
    return "".join(out)


def shape(env, x0, x1, cy, hmax):
    """A filled, mirrored waveform outline."""
    n = len(env)
    pts = [(x0 + (x1 - x0) * k / (n - 1), hmax / 2 * e) for k, e in enumerate(env)]
    top = " ".join(f"{x:.2f},{cy - h:.2f}" for x, h in pts)
    bottom = " ".join(f"{x:.2f},{cy + h:.2f}" for x, h in reversed(pts))
    return f"M{top.replace(' ', ' L')} L{bottom.replace(' ', ' L')} Z"


def options(voice):
    e13, e17, e48 = envelope(voice, 13), envelope(voice, 17), envelope(voice, 48)
    bg = f'<rect width="108" height="108" fill="url(#bg)"/>'
    o = {}

    # 1. Before and after: the word, the cursor where "re" ends, the rest amber like an effect's result.
    cut = 4
    o["Before / after"] = bg + bars(e13, 22, 86, 54, 50, 6, TEAL,
                                     fill=lambda k: TEAL if k < cut else AMBER) + \
        f'<rect x="{22 + 64 / 13 * cut - 0.8:.2f}" y="24" width="1.6" height="60" rx="0.8" fill="white"/>'

    # 2. Selected: "sample" under the editor's blue selection, with its handles.
    s0 = 22 + 64 / 17 * 5
    o["Selected"] = bg + f'<rect x="{s0:.2f}" y="26" width="{86 - s0:.2f}" height="56" rx="3" fill="{BLUE}" fill-opacity="0.28"/>' + \
        bars(e17, 22, 86, 54, 46, 5, TEAL, fill=lambda k: PALE if k >= 5 else TEAL) + \
        f'<circle cx="{s0:.2f}" cy="82" r="3.2" fill="{BLUE}"/><circle cx="86" cy="82" r="3.2" fill="{BLUE}"/>'

    # 3. Loop: the word inside a looping arrow, 300 degrees round from the top left to the top right.
    r = 29
    a0, a1 = math.radians(-60), math.radians(240)
    p0 = (54 + r * math.cos(a0), 54 + r * math.sin(a0))
    p1 = (54 + r * math.cos(a1), 54 + r * math.sin(a1))
    # The arrow travels anticlockwise on screen; at the tip it heads this way.
    d = (math.sin(a0), -math.cos(a0))
    def wing(sign):
        t = math.radians(150 * sign)
        return (p0[0] + 8 * (d[0] * math.cos(t) - d[1] * math.sin(t)), p0[1] + 8 * (d[0] * math.sin(t) + d[1] * math.cos(t)))
    w1, w2 = wing(1), wing(-1)
    o["Loop"] = bg + f'<path d="M{p1[0]:.2f},{p1[1]:.2f} A{r},{r} 0 1,0 {p0[0]:.2f},{p0[1]:.2f}" fill="none" stroke="{AMBER}" stroke-width="4.5" stroke-linecap="round"/>' + \
        f'<path d="M{w1[0]:.2f},{w1[1]:.2f} L{p0[0]:.2f},{p0[1]:.2f} L{w2[0]:.2f},{w2[1]:.2f}" fill="none" stroke="{AMBER}" stroke-width="4.5" stroke-linecap="round" stroke-linejoin="round"/>' + \
        bars(envelope(voice, 9), 38, 70, 56, 30, 4, TEAL)

    # 4. Re, re, re: the "re" of the word three times, each quieter, teal to amber.
    re = e48[:14]
    parts = []
    for i, (scale, colour) in enumerate([(1.0, TEAL), (0.72, "#8FBF7A"), (0.5, AMBER)]):
        x0 = 22 + i * 22
        parts.append(f'<path d="{shape(re, x0, x0 + 19, 54, 52 * scale)}" fill="{colour}"/>')
    o["Re-re-re"] = bg + "".join(parts)

    # 5. Radial: the word wrapped round a circle, a loop of sound, with the playhead at the top.
    rad = []
    for k, e in enumerate(e48):
        ang = -math.pi / 2 + 2 * math.pi * (k + 0.5) / 48
        r0, r1 = 15, 15 + 3 + 15 * e
        rad.append(f'<line x1="{54 + r0 * math.cos(ang):.2f}" y1="{54 + r0 * math.sin(ang):.2f}" x2="{54 + r1 * math.cos(ang):.2f}" y2="{54 + r1 * math.sin(ang):.2f}" stroke="{TEAL}" stroke-width="2.2" stroke-linecap="round"/>')
    o["Radial"] = bg + "".join(rad) + f'<line x1="54" y1="20" x2="54" y2="40" stroke="{AMBER}" stroke-width="2.4" stroke-linecap="round"/><circle cx="54" cy="54" r="5" fill="{AMBER}"/>'

    # 6. Solid: the whole word as one shape, with the playhead part-way.
    o["Solid"] = bg + f'<path d="{shape(e48, 22, 86, 54, 54)}" fill="{TEAL}"/>' + \
        f'<rect x="61" y="22" width="2" height="64" rx="1" fill="{AMBER}"/>'
    return o


def fit(art):
    """Scales an option's art (everything after its background) to sit well inside the safe zone."""
    head, tail = art.split("/>", 1)
    return head + '/><g transform="translate(54 54) scale(0.8) translate(-54 -54)">' + tail + "</g>"


def icon(art, size, mask):
    clip = '<circle cx="54" cy="54" r="36"/>' if mask == "round" else '<rect x="18" y="18" width="72" height="72" rx="22"/>'
    return (f'<svg width="{size}" height="{size}" viewBox="18 18 72 72"><defs>'
            f'<linearGradient id="bg" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="{BG2}"/><stop offset="1" stop-color="{BG}"/></linearGradient>'
            f'<clipPath id="m{mask}">{clip}</clipPath></defs><g clip-path="url(#m{mask})">{art}</g></svg>')


def main():
    voice, out = Path(sys.argv[1]), Path(sys.argv[2])
    out.mkdir(parents=True, exist_ok=True)
    rows = []
    for i, (name, art) in enumerate(options(voice).items(), 1):
        art = art if name == "Loop" else fit(art)
        small = "".join(f'<div class="app">{icon(art, 56, m)}<span>Resample</span></div>' for m in ("round", "squircle"))
        rows.append(f'<div class="row"><div class="name">{i}. {name}</div>{icon(art, 200, "round")}{icon(art, 200, "squircle")}'
                    f'<div class="wall dark">{small}</div><div class="wall light">{small}</div></div>')
    (out / "options.html").write_text(
        "<!doctype html><meta charset=utf-8><style>body{margin:0;background:#2b2f36;font:20px sans-serif;color:#eee;padding:20px}"
        ".row{display:flex;align-items:center;gap:28px;margin:0 0 26px}.name{width:170px;font-weight:bold}"
        ".wall{display:flex;gap:22px;padding:22px 26px;border-radius:16px}.dark{background:linear-gradient(#3a2f5c,#1d2b4a)}"
        ".light{background:linear-gradient(#f3e6d0,#cfe3ea)}.light span{color:#222}.app{display:flex;flex-direction:column;align-items:center;gap:6px;font-size:13px}"
        "</style>" + "".join(rows))


if __name__ == "__main__":
    main()
