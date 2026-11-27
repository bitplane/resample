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

## The video

1. `promo/phone.sh setup` (with `ADB_DEVICE` set): the phone at 9:16, kept on while charging, Do
   Not Disturb, a tidy status bar. Unlock it first. `promo/phone.sh restore` puts it all back.
2. Push the voices the scenes use to the app's external files, `promo-voices/` (`emma_resample`,
   `emma_resample_excited`, `fable_resample_excited`, `flite_resample`, `flite_resample_loud` (trimmed and
   normalized), Google's are already there; all at 44.1 kHz, as the soundtrack uses them),
   then film with the device task `PromoVideo`:
   `am instrument -w -e class net.bitplane.android.resample.PromoVideo -e split SECONDS ...`, SECONDS
   being where "re" ends in the lead voice (cues.tsv's `select` line). `-e scenes a,b` films only those.
3. Pull `/sdcard/Movies/promo-*.mp4` into `promo/out/scenes/`, then `python3 promo/edit.py` cuts
   them to the soundtrack: `promo/out/promo.mp4`.

## Store screenshots

`PromoStills` (a device task, like `PromoVideo`, after `promo/phone.sh setup` with the phone
unlocked) takes each screen in the real app: `-e class net.bitplane.android.resample.PromoStills
-e split SECONDS`, `-e stills a,b` for only some. It needs `record_demo.wav` and `soundtrack.wav` in
`promo-voices/` too. Pull `promo-stills/` from the app's external files into `promo/out/stills/`,
then `python3 promo/screenshots.py` frames them with their headlines into `promo/out/screenshots/`.
