# What Resample is for

A single-track sample editor for phones that is quick to use: record or open something, zoom
straight to the bit you want, select it precisely, and run any of a lot of effects on it. As many
effects as Audacity, but sorted so you can find them, and every one heard live before you apply it.

Lexis Audio Editor is the thing to beat. Its weak spots are the mode switch between scrolling and
selecting, effects you can't hear until they're applied, and edits that rewrite the whole file.

## Rules

- The waveform never waits. Zooming, scrolling and dragging a selection draw on the next frame,
  whatever the file's length. No spinners in the editor.
- Cut, copy, paste and delete are instant on an hour-long file. Undo is unlimited and survives the
  app being killed.
- Every effect previews live: adjust a slider and hear it on the next loop of the selection.
- Recording carries on with the screen off and never drops audio because the UI is busy.
- Open anything the phone can decode, including the audio from a shared video. Save in the common
  formats.
- No accounts, ads or tracking. Works offline.

## Main screen

```
┌──────────────────────────────────┐
│ ←  interview.m4a     ↶  ↷   ⋮    │  undo/redo always visible
├──────────────────────────────────┤
│ ▁▂▅▃▂▇▅▃▂▁▂▃[▅▇▅]▃▂▁▂▃▅▃▂▁       │  overview: whole file, drag to scroll
├──────────────────────────────────┤
│ 0:12.0   0:12.5   0:13.0   0:13.5│  ruler: drag to scroll, tap to seek
│      ▌   ┃▓▓▓▓▓▓▓▓▓▓▓┃           │
│  ▂▅█▇▅▂▁▂┃▅▇██▇▅▃▂▅▇█┃▅▃▂▁        │  waveform
│      ▌   ┃▓▓▓▓▓▓▓▓▓▓▓┃           │
│          ◉           ◉           │  selection handles
├──────────────────────────────────┤
│ Sel 0:12.31 → 0:13.04  (0.73s)   │  tap a number to type it
├──────────────────────────────────┤
│  ⏮   ▶   ⟲   ●                   │  play, loop, record
├──────────────────────────────────┤
│  ✂ Edit  │  ✦ Effects  │  ⊞ View │
└──────────────────────────────────┘
```

Dark studio look, not wallpaper colours: the waveform is the content and should be the brightest
thing on screen. Landscape gives the waveform the height and puts sheets at the side.

### Gestures

- One finger on the waveform selects. There is no scroll/select mode.
- One finger on the ruler or the overview scrolls, with fling. Two fingers anywhere scroll; pinch
  zooms in time.
- Tap places the cursor and clears the selection. Double-tap selects between the neighbouring
  silences.
- Selection handles work like text-selection handles. Dragging one shows a magnifier zoomed in to
  sample level, so precision doesn't need the whole view zoomed. Optional snap to zero crossings.

### Bottom bar

- **Edit:** cut, copy, paste, delete, trim to selection, insert silence, mix paste, select all.
- **Effects:** the effects browser.
- **View:** zoom to selection, zoom to fit, waveform or spectrogram, undo history (a list to jump
  back through).

## Effects

The browser is a sheet: a search box, then Recent and Favourites, then categories.

| Category | Effects |
|---|---|
| Volume | Amplify, Normalize, Fade in, Fade out, Envelope, Compressor, Limiter, Noise gate |
| Time & Pitch | Speed, Tempo, Pitch shift, Reverse, Time stretch |
| EQ & Filter | Graphic EQ, Bass/Treble, Low-pass, High-pass, Band-pass, Notch |
| Space | Reverb, Echo, Delay |
| Modulation | Chorus, Flanger, Phaser, Tremolo, Vibrato |
| Distortion | Overdrive, Bitcrush |
| Repair | Noise reduction, Click removal, DC offset, De-hum, Clip repair |
| Channels | To mono, Swap, Pan, Invert |
| Generate | Silence, Tone, Noise |
| Smart | Later: small on-device models for splitting, voice cleaning and so on |

Each effect is declared once: name, category, search keywords ("louder" finds Amplify, "chipmunk"
finds Pitch shift), parameters with ranges and units, presets, and the processor. The browser,
search and parameter panels are all generated from that. Adding an effect means writing its DSP
and its declaration, never UI.

Choosing one opens a half-height panel with the waveform still visible above: a slider per
parameter with a typeable value, a preset menu, **Preview** and **Apply**. Preview loops the
selection through the effect live. So every effect must run in real time, including ones that look
ahead (they report their latency and the preview compensates).

Apply is permanent; undo is the way back. Effects are not kept as editable layers.

## Recording

The same screen. The waveform grows live, with a large level meter, a clip warning, the elapsed
time and the storage left. Records at the cursor, or over the selection if there is one
(punch-in).

Runs as a foreground service with a notification (stop, pause), so it keeps going with the screen
off. A "keep screen on" toggle sits on the recording bar.

## Getting audio in and out

- **Home:** recent files, a big Record button, Open.
- **Share target** for audio and video. A video's audio track is taken out; the picture is ignored.
- **Export:** format, quality preset, sample rate, channels, whole file or just the selection.
  Then save (system file picker) or share.

| Format | Import | Export |
|---|---|---|
| WAV (16/24-bit, float) | own reader | own writer |
| FLAC | MediaCodec | MediaCodec |
| AAC in M4A | MediaCodec | MediaCodec + MediaMuxer |
| Opus in Ogg | MediaCodec | MediaCodec + MediaMuxer, Android 10+ |
| MP3 | MediaCodec | LAME, native. Later |
| Ogg Vorbis | MediaCodec | libvorbis, native. Later |
| Video (MP4, WebM, MKV...) | audio track via MediaExtractor | - |

## Settings

Input device (built-in mic, camcorder mic, unprocessed, USB, Bluetooth), sample rate, bit depth,
noise suppression and automatic gain on/off, default export format, theme.

## How it works

- **Kotlin throughout to start.** DSP is plain Kotlin on float arrays with no Android dependencies,
  so it's unit-tested on the JVM. Playback and recording use `AudioTrack` and `AudioRecord` in
  float, low-latency mode. Move a hot path to native code only when measured to need it.
- **Sources.** Imported, recorded and effect-rendered audio is decoded once to 32-bit float, one
  file per source in app storage, memory-mapped. Sources are never modified.
- **Document.** A list of pieces, each a range of a source. Cut, paste and delete only rearrange
  pieces, so they're instant. An effect renders the selection to a new source and swaps the pieces.
  Each edit makes a new immutable piece list, and the undo history is just the list of those.
- **Peaks.** Each source gets a min/max pyramid when it's made (every 256 samples, then each level
  a quarter of the one below). The waveform draws from the level nearest the zoom, or from the
  samples themselves when zoomed right in.
- **Autosave.** The piece lists and sources are the session. Saved as edits happen, restored on
  launch.
- **Sample rates.** A document has one rate. Pasting or mixing audio at another rate, and exporting
  at another rate, goes through a windowed-sinc resampler.

## Build order

1. Open a file (WAV, then anything via MediaCodec), peaks, the waveform view with every gesture
   above, playback. The thing to judge the feel by.
2. Edit operations, undo history, autosave.
3. Recording service, settings.
4. Export formats.
5. Effects framework, browser and live preview, then effects in batches by category.
6. Share target.
7. Later: spectrogram, MP3 and Vorbis export, the Smart category.

## Open questions

- Pitch shift and time stretch quality. A phase vocoder in Kotlin is the start. SoundTouch (LGPL)
  is the obvious upgrade if it isn't good enough; Rubber Band is better but GPL or paid.
- Stereo editing: select both channels always, or allow one channel at a time?
