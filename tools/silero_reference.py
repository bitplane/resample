#!/usr/bin/env python3
"""Makes the reference for SileroVadTest: runs the official ONNX model (with onnxruntime) over a
fixed test signal, 512 samples at a time with 64 of context, exactly as Silero's own wrapper does,
and writes the input and the probabilities it gives. The Kotlin port must match these.

    tools/silero_reference.py path/to/silero_vad_16k_op15.onnx app/src/test/resources/silero

Needs numpy and onnxruntime (a virtualenv will do).
"""
import sys

import numpy as np
import onnxruntime

model, out = sys.argv[1], sys.argv[2]
rate = 16000
rng = np.random.default_rng(7)
t = np.arange(rate * 4) / rate
# Silence, noise, and a buzz shaped like a vowel (pitch 120 Hz, formants 700 and 1200 Hz) that comes
# and goes: something for the model to change its mind about.
buzz = sum(np.sin(2 * np.pi * 120 * k * t) / k * (np.exp(-((120 * k - 700) / 150) ** 2) + np.exp(-((120 * k - 1200) / 200) ** 2)) for k in range(1, 40))
envelope = (np.sin(2 * np.pi * 1.5 * t) > 0.2).astype(float)
signal = 0.3 * buzz * envelope + 0.01 * rng.standard_normal(len(t))
signal[: rate // 2] = 0
signal = signal.astype(np.float32)

session = onnxruntime.InferenceSession(model)
state = np.zeros((2, 1, 128), np.float32)
context = np.zeros(64, np.float32)
probs = []
for i in range(0, len(signal) - 511, 512):
    x = np.concatenate([context, signal[i:i + 512]])[None, :]
    p, state = session.run(None, {"input": x, "state": state, "sr": np.array(16000, np.int64)})
    probs.append(p[0, 0])
    context = x[0, -64:]
signal.astype("<f4").tofile(f"{out}/input.f32")
np.array(probs, "<f4").tofile(f"{out}/probabilities.f32")
print(len(probs), "chunks; probability range", min(probs), max(probs))
