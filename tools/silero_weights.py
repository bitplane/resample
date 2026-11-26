#!/usr/bin/env python3
"""Converts Silero VAD's 16 kHz weights (silero_vad_16k.safetensors, from
https://github.com/snakers4/silero-vad, MIT) into the flat file the app reads:
little-endian float32 arrays, one after another, in the order ORDER below.

    tools/silero_weights.py path/to/silero_vad_16k.safetensors app/src/main/assets/models/silero_vad.bin

Reads the safetensors format itself (an 8-byte header length, a JSON header, raw data), so it needs
nothing installed. Run with python3 -I when the input was downloaded.
"""
import json
import struct
import sys

ORDER = [
    ("stft_conv.weight", [258, 1, 256]),
    ("conv1.weight", [128, 129, 3]), ("conv1.bias", [128]),
    ("conv2.weight", [64, 128, 3]), ("conv2.bias", [64]),
    ("conv3.weight", [64, 64, 3]), ("conv3.bias", [64]),
    ("conv4.weight", [128, 64, 3]), ("conv4.bias", [128]),
    ("lstm_cell.weight_ih", [512, 128]), ("lstm_cell.weight_hh", [512, 128]),
    ("lstm_cell.bias_ih", [512]), ("lstm_cell.bias_hh", [512]),
    ("final_conv.weight", [1, 128, 1]), ("final_conv.bias", [1]),
]

src, dst = sys.argv[1], sys.argv[2]
data = open(src, "rb").read()
(header_len,) = struct.unpack("<Q", data[:8])
header = json.loads(data[8:8 + header_len])
body = data[8 + header_len:]
out = bytearray()
for name, shape in ORDER:
    t = header[name]
    assert t["dtype"] == "F32", (name, t["dtype"])
    assert t["shape"] == shape, (name, t["shape"], shape)
    start, end = t["data_offsets"]
    out += body[start:end]  # Already little-endian float32.
open(dst, "wb").write(out)
print(f"{dst}: {len(out)} bytes, {len(out) // 4} floats")
