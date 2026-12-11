# What Resample is for

A sample editor for phones that is quick to use: record or open something, zoom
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
| *(first batch done)* | Amplify, Normalise, Fades, Reverse, Speed, Echo, Reverb, Mono, Stereo, Sample rate, Tone, Noise, Silence |
| *(channels)* | Mono from both (with balance), left or right; Invert one channel or both; Mid/side; Pan; Subtract channels (auto-matched) |
| *(third batch done)* | Chorus, Flanger, Phaser, Tremolo, Vibrato, Wah-wah, Ring modulator, Robot voice, Distortion, Bitcrush, Clip fix, Click removal, Repair, Repeat, Invert, Adjustable fade, Studio fade out, Paulstretch, Chirp, Phone tones, Metronome |
| *(second batch done)* | Loudness normalise, Compressor, Limiter, Noise gate, Tempo, Pitch shift, Shorten pauses, Bass and treble, Graphic EQ, High/Low/Band-pass, Notch, Noise reduction, DC offset |
| *(repair, more)* | Reduce reverb (WPE), Clip fix's thorough method (A-SPADE) |
| Smart | Later: small on-device models for splitting, voice cleaning and so on; candidates in [models.md](models.md) |

Each effect is declared once: name, description, keywords, category, parameters with ranges and
units, presets, and its output. The browser, search and panel are all made from that. Adding an
effect means writing its DSP and its declaration, never UI.

An effect's output is a view of the selection, read on demand: gain and fades can be read from
anywhere; echo, reverb and the like process from the start and keep state. Nothing reads it
directly: a render does (see Rendering), and preview, the ghost and Apply all read the render.
Preview plays it on a loop, reading the sliders' values as it goes. A/B switches between it and the
original without stopping. Apply uses what preview made with the same settings and makes the rest,
so it matches what was previewed. The ghost waveform draws what's made of the part on screen
faintly over the original.

- Effects that look ahead (limiter, gate, noise reduction) declare their latency; the output is
  run that far ahead and lines up with the input.
- Effects that need to measure first (loudness, DC offset, pauses) do it in the background when
  chosen or when the selection moves, with progress in the panel; preview and Apply wait for it.
  Noise reduction learns a noise sample on request instead.
- Effects may be slower than real time: rendering handles it (see Rendering). The instrumented
  speed test reports every effect's speed on the phone rather than holding them to a limit; on a
  Pixel 8a the slowest ordinary ones (robot voice, pitch shift) were about 5x.
- Clip fix, click removal and repair fill damaged samples by least-squares AR interpolation
  (Janssen): a predictor learned from both sides, then the gap that best fits it. Prototyped in
  Python first; extrapolating from each side and cross-fading lost a third of the peak height.
- Clip fix's thorough method is A-SPADE (sparse declipping): per frame, the sparsest sound in
  frequency that matches the good samples and reaches past the clipped ones. Far better on heavy
  clipping, much slower; frames without clipping cost nothing. Slower than real time on badly
  clipped audio, which rendering handles.
- Reduce reverb is WPE (weighted prediction error): per frequency band, late reverb predicted from
  earlier frames, skipping the last 20 ms so the direct sound stays, and taken away. Learning the
  filters is an analysis over up to 10 s of the selection; applying them streams. On a synthetic
  room the tails dropped 16 dB with the direct sound down 1 dB, once the filter covered the ring
  time and the weights were floored at 1% of average power. Meant for speech.
- No selection means the whole file, and the panel says so.
- Tails (echo, reverb) ring on over what follows the selection unless switched off.
- Speed and the like change the selection's length; what follows moves along.
- Generators make audio at the cursor, or in place of the selection.
- Channel and sample-rate changes apply to the whole file. Pasting between formats converts.
- Apply is permanent; undo is the way back. Single effects; chains may come later as recipes.

## Rendering

Whether something is slow depends on the phone, how hot it is, the settings and the length, not on
the effect, so nothing is designed around a speed limit. Instead, one layer (`render/`) makes all
audio that isn't simply read from a file, and everything else reads what it made: playback,
preview, the ghost, Apply, export, format changes and joins. It's mandatory, and checked:

- **Renders.** A render makes an output in chunks of 8192 frames on threads of its own, in the
  order they're wanted: a read that's waiting, then on from the player, then what's on screen, then
  everything if asked. Output that can be read from anywhere is split across cores, each with its
  own copy; anything with state is one stream from the start, started again when what's wanted is
  behind it. Each chunk is marked with the settings it was made with. Memory up to 32 MB, then
  storage; playback and export keep only a window around what's being read.
- **Speed is measured, not declared.** Every render measures its speed as it goes and remembers it
  per effect (and per choice, like Quick or Thorough) on this phone. A render at 1.5x real time or
  better is fast; slower is slow. Before anything's measured, it's assumed fast and corrected by
  the first chunk.
- **One policy** (`Policy`), in one place: a fast render of changing settings stays a quarter of a
  second ahead of playback, so slider changes are heard at once, and plays what it made with older
  settings until it's redone. A slow one renders as far ahead as it can, and doesn't play anything
  out of date. Playback starts when enough is ready that rendering the rest as it plays won't run
  dry (ready ≥ rest × (1 − speed ÷ 1.25), and a chunk); if it runs dry anyway, it waits silently,
  saying so, rather than stutter. A slow effect with state starts its preview again from the top
  when a setting changes; one that can be read from anywhere carries on from where it was.
- **The player plays only renders** (`Playable`), and the editor, UI and player never read samples
  themselves (`ArchitectureTest`). The waveform and spectrogram read the document to draw it.
- **What effects must do**, held by `EffectContractTest` for everything in `Effects.all`: read the
  same however they're read (any sized pieces, independent copies); if they say they can be read
  from anywhere, read the same in any order; be as long as they say and silent outside; and measure,
  if they measure, cancellably, stopping within half a second, with progress that only goes up.
  Effects don't make threads, cache or show progress (also checked). Heavy work that doesn't depend
  on the sliders goes in the measuring step; the output should cost about the same per second.
- **One way to show work** (`Working`): what's happening, a bar, time left once its pace shows it,
  and Cancel. Opening, measuring, preparing, catching up, applying and exporting all use it. The
  panel says how long applying would take when that's more than two seconds, and the browser marks
  effects measured slower than real time as slow on this phone.

Not done yet: long renders carrying on in the background with a notification. It needs a
foreground service of the "media processing" type, which Play has to be told about.

## Words and search

Every string is a resource, translated per language. Effects and settings each carry a keyword list
per language: the words people might type, written for that language rather than translated, as
many as it needs. Lint's check that arrays match across languages is off for keyword lists.

Search matches the user's language first and English behind it, as studio terms are often typed in
English whatever the language. Case and accents are ignored, hiragana matches katakana, partial
words match from the start, one slip is forgiven in words of four letters or more, and scripts
written without spaces match anywhere in a name or keyword. Names rank above keywords, keywords
above descriptions; recent and starred things get a nudge. The same engine searches settings.

History steps are stored as keys and shown in the current language. Numbers use the local decimal
point. Android 13+ can set the app's language separately; language splits are off in the bundle so
every install has every language.

Languages: British English as the source; Play Console's store listing languages (76 translations
for 86 codes) by the pipeline in `translations/README.md`. Translations are data stamped with the
English they came from; the build generates resources from current ones only, so stale ones never
ship and editing English costs nothing until the job runs again. Releases fail unless every language
is complete (overridable). The job translates, back-translates blind, compares meaning, and fixes,
after settling a glossary per language; what it's unsure of goes in a report for a person.

## Built-in models

Small models live in the repo and run in plain Kotlin, with no ML runtime: nothing extra in the app,
no Google dependency, and tested on the JVM against the official model's own output.

- **Silero VAD v6.3** (MIT, 1.2 MB in `assets/models`), from `tools/silero_weights.py`. Matches
  onnxruntime to 1e-4 on every 32 ms step (`tools/silero_reference.py` makes the reference). Its
  STFT layer is exactly a Hann-windowed DFT, so it's done with an FFT. Long audio is split across
  cores, each piece warmed up on the second before. 32x real time on a Pixel 8a; an hour in two
  minutes. Used by Find speech; later by markers and sound-activated recording.

No ML framework for now. Anything up to about ten times Silero's compute is hand-ported the same
way. When a model needs more (NEON, quantised weights, threads, the GPU or NPU), ExecuTorch (Meta,
BSD, about 1 MB) is the first choice, if it benchmarks well against ONNX Runtime on the phone; ggml
for Whisper specifically. None of them depend on Google; all mean adding the NDK.

## The app's shape

A single sample editor by default, and staying one: one file, one track, nothing extra on screen.
Tracks (below) are how it grows, with track types (audio, and later others such as subtitles or
notes) designed in properly: undo, saving, export and the UI reworked for them, not bolted on. So:
no annotation layer alongside the audio, which would be a second, parallel system. Vocal removal by cancelling the centre was tried and taken out: it hollows out everything else in
the middle, leaves the vocal's reverb as a ghost, and collapses the stereo; Mid/side's "Remove the
centre" does that trick under its own name. Features that need other track types (separation into stems, transcripts as
subtitles, notes and pitch correction) wait for tracks.

## Tracks

Like Audacity: a stack of lanes on one timeline, each a track. The first use is splitting a stereo
track into two mono ones; other track types come after the foundation works.

### Model

- A **project** is a list of **tracks** on one timeline, at one sample rate. A track is a document
  (its pieces, mono or stereo) plus a stable id, a name, gain, pan, mute and solo. Audio added at
  another rate is resampled, as pasting does now.
- Tracks are immutable like documents, so an undo step is the whole track list and costs no more
  than now. Adding, deleting, renaming, reordering, gain and pan are steps; mute and solo are for
  listening and aren't, but they're saved.
- A piece can read one channel of its source as well as all of them. That's what makes splitting
  instant.
- Later track types (subtitles, notes, speaker turns) describe an audio track and are linked to it,
  following its edits (Audacity's sync-lock). Audio tracks aren't linked to each other.

### One UI

There's no separate multitrack mode. The editor always shows lanes; with one track there's one lane
and no header, so it looks and works exactly as it does now. Lanes appear when a second track does.

- Each lane has a slim header row above its waveform: name, mute (M), solo (S) and a settings
  button. Tapping the name selects the whole track; long-pressing it, or the button, opens the
  track sheet (name, gain, pan, mute, solo, split, join, duplicate, move, delete). Split and
  Duplicate are in the Edit menu too, for when there's one track and so no header.
- Lanes share the height down to a minimum, then the stack scrolls vertically: two fingers pan in
  both directions, pinch still zooms in time.
- The spectrogram, ghost, magnifier and clip marks work per lane. The overview shows every track
  together. The Analyse sheet measures the cursor's track.

### Selecting and editing

- A selection is a time range on a contiguous run of lanes. A drag selects in the lane it starts in;
  dragging up or down takes in the neighbouring lanes. The cursor is a time on a lane: where paste
  and recording go.
- Edits apply to the selected lanes only, and the others don't move, so lanes can drift out of
  step (Audacity's way). Cutting a stretch from every lane keeps them aligned. Select all selects
  every lane. Trim on every lane starts what's left at 0; on some, they keep their place.
- A track shorter than where something goes in (a paste, silence, a recording, a generator) is
  lengthened with silence up to it.
- Gain, pan and name changes to one track in a row are one undo step, so a slider drag is one.
- The clipboard holds one piece list per lane copied. Pasting several fills lanes from the
  cursor's downwards; pasting one puts it in every selected lane.
- Effects run on each selected lane separately, measuring each on its own. Preview plays the
  selected lanes' outputs mixed (at their gain and pan), not the other lanes. Channel changes are
  per track; a sample rate change applies to every track, as the rate is the project's.

### Split and join

- **Split stereo to mono** makes two mono tracks, "Name L" and "Name R", panned hard left and
  right, so it sounds the same until something changes. Instant: each is the same pieces reading
  one channel.
- **Join to stereo** makes one stereo track from two mono ones: instant if they're still each
  other's channels piece for piece, else rendered once like an effect.

### Mixing

- Playback, preview and export read the mix: each unmuted track (or the soloed ones) at its gain
  and pan, summed. Pan is a balance that leaves the centre at full level on both sides, so one
  track plays exactly as it does now, and a split pair panned hard left and right is the original.
- Export writes the mix of what's heard (muted tracks left out): stereo, unless every track is mono
  and centred. With one track it's the export there is now. Exporting each track as its own file
  needs a folder picker; later.
- Recording goes into the cursor's lane, punching in as now. Recording a new track over the others
  (overdubbing) needs latency compensation; later.

### Saving

The session file gains a version line and lists tracks; an old one loads as a single track. Audio
any track refers to is kept, the rest deleted, as now.

### Build order

1. ~~Project and tracks inside the app, always one track: history, session, playback, export,
   effects and the editor work on the track list. No visible change; every test still passes.~~
2. ~~Lanes: headers, selecting across lanes, mute, solo, gain, pan, the mix, the track sheet.~~
   Left: export each track; gain and pan heard live while playing (they apply from the next play).
3. ~~Split stereo and join to stereo.~~
4. Then other track types, each with its own design pass.

## Recording

The same screen. The waveform grows live, with a large level meter, a clip warning, the elapsed
time and the storage left. Records at the cursor, or over the selection if there is one
(punch-in).

Runs as a foreground service with a notification (stop, pause), so it keeps going with the screen
off. A "keep screen on" toggle sits on the recording bar.

## Getting audio in and out

- **Home:** the editor, blank, ready to record. Open, New and Export are in the menu.
- **Share target and Open with** for audio and video. A video's audio track is taken out; the
  picture is ignored. **Insert file** puts one at the cursor or over the selection, converted to
  the document's format.
- **Opening** shows the waveform filling in as it decodes, laid out for the length the header
  gives. Decoders' end padding is trimmed to that length (if they overshoot it by under a second).
- **Export:** format, quality, sample rate, channels, whole file or just the selection, and a
  size estimate. Then save (system file picker) or share. Written to a temporary file first, since
  cloud providers may hand back a stream that can't seek and the headers are filled in at the end.

| Format | Import | Export |
|---|---|---|
| WAV (8 to 32-bit, float, RF64) | own reader | own writer: 16/24-bit or float, RF64 past 4 GB |
| FLAC | platform (16-bit) | own encoder: 16/24-bit, fixed predictors, MD5 |
| AAC in M4A | platform | platform encoder and MP4 muxer |
| Opus in Ogg | platform | platform encoder, own Ogg writer (Android 10+) |
| MP3 | platform | LAME, native. Later |
| Ogg Vorbis | platform | libvorbis, native. Later |
| Video (MP4, WebM, MKV...) | audio track | - |

Timing, checked on a Pixel 8a by the instrumented tests (a click at exactly one second, through
each encoder and decoder, ours and ffmpeg's): every path puts it within two frames.

- The platform's AAC encoder adds 2048 frames of start-up. Timestamps are written from -2048
  frames, so the MP4 muxer writes an edit list and players skip it. It can't mark the end padding:
  up to one block (1024 frames) of silence stays on the end.
- The platform's Ogg muxer writes granule positions a strict decoder reads as 312 frames of extra
  trimming, so Opus goes through our own Ogg writer, whose last granule marks the exact end.
- Asking the platform for float output must not be done for raw PCM (FLAC and WAV come out of the
  extractor already decoded): it relabels 16-bit data as float.
- The platform's FLAC extractor gives 16-bit even for 24-bit files. Our own FLAC reader would fix
  that; later.

## Settings

Input device (built-in mic, camcorder mic, unprocessed, USB, Bluetooth), sample rate, bit depth,
noise suppression and automatic gain on/off, default export format, theme.

## How it works

- **Kotlin throughout to start.** DSP is plain Kotlin on float arrays with no Android dependencies,
  so it's unit-tested on the JVM. Playback and recording use `AudioTrack` and `AudioRecord` in
  float, low-latency mode. Move a hot path to native code only when measured to need it.
- **Sources.** Imported, recorded and effect-rendered audio is written once to a file per source
  and never changed: 16-bit where that loses nothing (16-bit and lossy imports, most recordings),
  else 32-bit float. Memory-mapped once finished; readable while still being written, which is
  how a recording shows as it happens.
- **Document.** A list of pieces, each a range of a source or of silence. Cut, paste and delete
  only rearrange pieces, so they're instant. An effect renders the selection to a new source and
  swaps the pieces. Each edit makes a new immutable piece list, and the undo history is just the
  list of those (200 steps for now).
- **Peaks.** Each source gets a min/max pyramid as it's written (every 256 frames, then each level
  a quarter of the one below), 16-bit and rounded outwards, in a file beside it. The waveform draws
  from the level nearest the zoom, or from the samples themselves when zoomed right in. RAM use
  doesn't grow with length.
- **Crossfades at joins.** Where two pieces meet that weren't next to each other in their source, reads
  blend them over 10 ms (a setting, or off): the audio before carries on past the join and fades out
  as the audio after fades in. Nothing in the document changes, so undo, length and timings are
  untouched, and it applies everywhere audio is read: playback, effects, export. Joins next to an
  effect's output stay hard, since what carries on past them is the unprocessed audio. Snapping to
  zero crossings is an option for placing edges by hand, not the fix for clicks: it can't suit both
  stereo channels, moves the edit, and still leaves slope kinks.
- **Autosave.** The history, clipboard and any recording under way are saved as text after every
  change, and restored on launch. Audio nothing refers to is deleted. A recording cut off by a
  crash keeps every frame that reached the file and comes back as a step.
- **Sample rates.** A document has one rate. Pasting or mixing audio at another rate, and exporting
  at another rate, goes through a windowed-sinc resampler.

## Build order

1. ~~Open a file, peaks, the waveform view with every gesture, playback.~~
2. ~~Edit operations, undo history, autosave, blank start.~~
3. ~~Recording service, settings, background playback.~~
4. ~~Effects framework, browser, live preview, ghost waveform; first batch of effects; search;
   translations.~~
5. ~~Import and export: share target, open with, insert file, progressive opening; WAV, FLAC,
   M4A and Opus export.~~
6. ~~Effects batch 2: dynamics, loudness, EQ and filters, tempo and pitch, noise reduction.~~
7. ~~Effects batch 3 (pass A of the Audacity survey).~~
8. ~~Features (pass B): snap to zero crossings, crossfades at edits, clip marks, an Analyse sheet,
   apply again, sound-activated recording.~~ Left: timer recording, tags. Markers wait for track
   types; play-at-speed was dropped (preview covers it).
9. ~~Release pipeline and a first draft on Play. Translation checks and handoff.~~
10. Tracks: see Tracks above.
11. Later: MP3 and Vorbis export, the Smart category, user presets, effect chains.

## Large files

What's done: 16-bit sources, peaks in files, recording straight to disk. Still to do:

- A disk budget for the undo history once effects can make large sources; show each step's cost.
- Long effects, imports and exports in the foreground service, with progress and cancel.

## Open questions

- Pitch shift and tempo are WSOLA: good on speech, can double attacks on very percussive music.
  A phase vocoder, SoundTouch (LGPL) or Rubber Band (GPL or paid) if it isn't good enough.
- Stereo editing: both channels are always selected together; to work on one, split the track.
