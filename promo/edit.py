"""Cuts the promo video together: the filmed scenes, cut to the soundtrack's beat, with captions.

Usage: python3 promo/edit.py   (reads promo/out/scenes/, promo/out/soundtrack.wav; writes promo/out/promo.mp4)

The scenes are screen recordings from the PromoVideo device task. screenrecord only writes a frame
when the screen changes, so each scene's second frame is when its action began; every cut is
placed relative to that.
"""
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "promo" / "out"
SCENES = OUT / "scenes"
WORK = OUT / "cuts"
FONT = "/usr/share/fonts/truetype/noto/NotoSans-Bold.ttf"
FPS = 30
BEAT = 0.6
BAR = 4 * BEAT

strings = {e.get("name"): e.text for e in ET.parse(ROOT / "app/src/main/res/values/strings.xml").getroot().iter("string")}


def fx(id):
    return strings[f"fx_{id}"]


# (scene, seconds after its action to start from, length, caption); None for black.
LOOP = ["echo", "pitch", "graphic_eq", "robot", "flanger", "bitcrush", "reverb"]
CUTS = [
    ("record", 0.0, 1.4, "Record"),
    ("select", -0.1, 1.0, "Select"),
    ("select", 0.8, 2 * BEAT, "Loop"),
    *[(n, 0.3, 2 * BEAT, fx(n)) for n in LOOP],
    ("re", 0.0, 2 * BEAT, "Select"),
    ("search", 0.6, 2 * BEAT, "Search"),
    ("repeat", 0.3, 2 * BAR, fx("repeat")),
    ("rise", 0.3, 3 * BEAT, fx("pitch")),
    ("normalize", 0.5, BEAT, fx("normalize")),
    *[(n, 0.3, 2 * BEAT, fx(n)) for n in ["ring_mod", "distortion", "wah", "phaser"]],
    ("paulstretch", 0.2, BAR, fx("paulstretch")),
    ("original", -0.1, BAR + 0.2, ""),
]


def run(*args):
    subprocess.run(args, check=True)


def action(scene):
    """When the scene's action began: its second frame's time."""
    out = subprocess.run(["ffprobe", "-v", "error", "-select_streams", "v", "-show_entries", "frame=pts_time",
                          "-read_intervals", "%+#3", "-of", "csv=p=0", str(SCENES / f"promo-{scene}.mp4")],
                         check=True, capture_output=True, text=True).stdout.split()
    times = [float(t.strip(",")) for t in out if t.strip(",")]
    return times[1] if len(times) > 1 else 0.0


def caption(text, size=120, y=120):
    if not text:
        return ""
    t = text.replace("'", "’").replace(":", "\\:")
    return (f",drawbox=x=0:y={y - 40}:w=iw:h={size + 80}:color=black@0.72:t=fill"
            f",drawtext=fontfile={FONT}:text='{t}':fontsize={size}:fontcolor=white:x=(w-tw)/2:y={y}")


def main():
    WORK.mkdir(parents=True, exist_ok=True)
    parts = []
    at = 0.0
    for i, (scene, offset, length, text) in enumerate(CUTS):
        part = WORK / f"{i:02d}.mp4"
        frames = round((at + length) * FPS) - round(at * FPS)  # whole frames, so cuts stay on the beat
        at += length
        if scene is None:
            run("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", f"color=black:s=1080x1920:r={FPS}",
                "-frames:v", str(frames), "-c:v", "libx264", "-pix_fmt", "yuv420p", "-crf", "16", str(part))
        else:
            start = max(0.0, action(scene) + offset)
            vf = (f"fps={FPS},tpad=stop_mode=clone:stop_duration=10,trim=start={start:.3f},setpts=PTS-STARTPTS"
                  + caption(text))
            if scene == "original":
                vf += (f",drawbox=x=0:y=0:w=iw:h=ih:color=black@0.6:t=fill:enable='gte(t,0.7)'"
                       f",drawtext=fontfile={FONT}:text='Resample':fontsize=190:fontcolor=white:x=(w-tw)/2:y=(h-th)/2-120:enable='gte(t,0.7)'"
                       f",drawtext=fontfile={FONT}:text='Record. Edit. Play with it.':fontsize=64:fontcolor=white@0.85:x=(w-tw)/2:y=(h-th)/2+120:enable='gte(t,1.0)'")
            run("ffmpeg", "-v", "error", "-y", "-i", str(SCENES / f"promo-{scene}.mp4"), "-vf", vf,
                "-frames:v", str(frames), "-an", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-crf", "16", str(part))
        parts.append(part)
        print(f"{i:02d} {scene or 'black':12} {length:.2f}s  {text}")
    (WORK / "list.txt").write_text("".join(f"file '{p.name}'\n" for p in parts))
    run("ffmpeg", "-v", "error", "-y", "-f", "concat", "-safe", "0", "-i", str(WORK / "list.txt"),
        "-i", str(OUT / "soundtrack.wav"), "-map", "0:v", "-map", "1:a", "-c:v", "copy",
        "-c:a", "aac", "-b:a", "256k", "-shortest", "-movflags", "+faststart", str(OUT / "promo.mp4"))
    print(f"wrote {OUT / 'promo.mp4'}: {at:.2f} s")


if __name__ == "__main__":
    sys.exit(main())
