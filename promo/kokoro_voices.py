"""Speaks the promo words with Kokoro (Apache 2.0, kokoro-onnx), into OUT_DIR as WAV.

Usage: python kokoro_voices.py MODEL_DIR OUT_DIR
MODEL_DIR holds kokoro-v1.0.onnx and voices-v1.0.bin from the kokoro-onnx releases.
"""
import sys
from pathlib import Path

import soundfile as sf
from kokoro_onnx import Kokoro

VOICES = {"emma": ("bf_emma", "en-gb"), "george": ("bm_george", "en-gb"), "alice": ("bf_alice", "en-gb"),
          "isabella": ("bf_isabella", "en-gb"), "lily": ("bf_lily", "en-gb"), "daniel": ("bm_daniel", "en-gb"),
          "fable": ("bm_fable", "en-gb"), "lewis": ("bm_lewis", "en-gb"),
          "heart": ("af_heart", "en-us"), "onyx": ("am_onyx", "en-us"), "fenrir": ("am_fenrir", "en-us")}
# Spelt "Ree-sample": plain "Resample" comes out as "risample" (/ɹɪˈsampəl/), not "ree-sample".
WORDS = {"resample": "Ree-sample.", "resample_excited": "Ree-sample!", "sample": "Sample.", "re": "Ree!",
         "re_sample": "Ree... sample."}

model, out = Path(sys.argv[1]), Path(sys.argv[2])
out.mkdir(parents=True, exist_ok=True)
k = Kokoro(str(model / "kokoro-v1.0.onnx"), str(model / "voices-v1.0.bin"))
for name, (voice, lang) in VOICES.items():
    for word, text in WORDS.items():
        audio, rate = k.create(text, voice=voice, speed=1.0, lang=lang)
        sf.write(out / f"{name}_{word}.wav", audio, rate, subtype="PCM_16")
        print(f"{name}_{word}: {len(audio) / rate:.2f} s at {rate}")
