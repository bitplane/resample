# Promo

The store video's soundtrack: nothing but the word "Resample", chopped and looped, every sound
rendered by the app's own effects.

- `voices/`: the word in several text-to-speech voices.
  - `flite/`: Flite's kal16 (BSD-style licence), from `flite/`:
    `cargo run --release -- ../voices/flite resample=Resample sample=sample re=ree ...`
  - `kokoro/`: Kokoro (Apache 2.0), from `kokoro_voices.py` with the kokoro-onnx model files.
  - `google/`: the phone's Google text-to-speech voices, from the device task
    `PromoVoices` (`am instrument -e class net.bitplane.android.resample.PromoVoices ...`), pulled
    from the app's external files `promo-voices/`.
- The score is `app/src/test/java/net/bitplane/android/resample/promo/Soundtrack.kt`. Render it with
  `tools/remote-build.sh testDebugUnitTest --tests '*Soundtrack*' -Ppromo --rerun`, then copy
  `promo/out/` back from the build host: `soundtrack.wav`, and `cues.tsv` saying what happens when,
  for cutting the video to.
