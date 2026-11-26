#!/bin/sh
# Makes the WAV test fixtures in app/src/test/resources/wav: each NAME.wav is the same short stereo
# signal in a different encoding, and NAME.f32 is what sox or ffmpeg decode it to (raw float32,
# little-endian), so WavReader is checked against other decoders rather than against itself.
set -eu
out=$(cd "$(dirname "$0")/.." && pwd)/app/src/test/resources/wav
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
mkdir -p "$out"

# 0.1 s at 44.1 kHz: a sine left, noise right, peaking just under full scale.
sox -n -r 44100 -c 2 -b 32 -e floating-point "$tmp/base.wav" \
    synth 0.1 sine 440 whitenoise gain -n -0.5

sox_case() {  # name, "output format options", "effects"
    sox -D "$tmp/base.wav" $2 "$out/$1.wav" ${3:-}
    sox -D "$out/$1.wav" -t raw -e floating-point -b 32 -L "$out/$1.f32"
}
sox_case u8 "-b 8 -e unsigned-integer"
sox_case s16 "-b 16 -e signed-integer"
sox_case s24 "-t wavpcm -b 24 -e signed-integer"
sox_case s24ext "-b 24 -e signed-integer"
sox_case s32 "-b 32 -e signed-integer"
sox_case f32 "-b 32 -e floating-point"
sox_case f64 "-b 64 -e floating-point"
sox_case mono "-b 16 -e signed-integer" "remix 1"
sox_case three "-b 16 -e signed-integer" "remix 1 2 1v0.5"

# RF64 with a LIST chunk (ffmpeg writes one for metadata) before the data.
ffmpeg -loglevel error -y -i "$out/s16.wav" -rf64 always -c:a pcm_s24le -metadata title=odd "$out/rf64.wav"
ffmpeg -loglevel error -y -i "$out/rf64.wav" -f f32le -c:a pcm_f32le "$out/rf64.f32"
