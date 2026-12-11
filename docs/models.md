# Model candidates

Neural models Resample might use, what each needs and gives, and whether we may ship it. This is a
list to curate; nothing here is built. How packs are delivered is in the design doc's notes on
model packs: data-only companion apps, found by an intent action, run by ONNX Runtime inside
Resample.

**Licence** is the licence of the trained weights, which is what matters for shipping, not the
code's. "Ship" means we could put it in a pack we publish.

Sizes are the published files at full precision; half precision roughly halves them.

## Separate (audio in, several tracks out)

| Model | In | Out | Size | Licence | Ship? | Notes |
|---|---|---|---|---|---|---|
| UVR-MDX-NET Inst HQ 3 | 44.1 kHz stereo | instrumental (vocals = input − it) | 66 MB | MIT with credit to UVR (their README) | **Yes** | MDX-Net architecture: STFT in, mask out, chunks with overlap |
| UVR-MDX-NET Voc FT | 44.1 kHz stereo | vocals | 66 MB | as above | **Yes** | same runner |
| UVR MDXNET KARA 2 | 44.1 kHz stereo | lead vocal / the rest | 52 MB | as above | **Yes** | karaoke; same runner |
| Spleeter 2, 4, 5 stems | 44.1 kHz stereo | 2: vocals, accompaniment. 4: + drums, bass. 5: + piano | 73 / 146 / 182 MB (compressed) | Deezer's, in their MIT repo, no other terms | **Yes** | TensorFlow; we convert to ONNX. Behind Demucs on quality |
| Demucs htdemucs | 44.1 kHz stereo | vocals, drums, bass, other | 84 MB | author: "not clear"; MusDB is research-only | No | import only, if users bring it |
| Demucs htdemucs_6s | 44.1 kHz stereo | + guitar, piano | 54 MB | author: likely CC BY-NC | No | |
| Demucs htdemucs_ft | 44.1 kHz stereo | 4 stems, a model each | 4 × 84 MB | as htdemucs | No | too big and slow anyway |
| Kim Vocal 2 | 44.1 kHz stereo | vocals | 66 MB | nothing explicit found | No | |
| KUIELab MDX-Net, Open-Unmix umx/umxhq | 44.1 kHz stereo | 4 stems | | trained on MusDB only | No | |
| Open-Unmix umxl | | | | CC BY-NC-SA 4.0 | No | |

## Clean up (audio in, audio out, same length): effects

| Model | In | Out | Size | Licence | Ship? | Notes |
|---|---|---|---|---|---|---|
| DeepFilterNet 3 | 48 kHz mono speech | speech without noise | 8 MB | MIT or Apache 2.0 | **Yes**, could bundle | Real time on small devices. Its ERB features and deep filter are in Rust (libDF): port to Kotlin, or build for Android. Speech only: removes music as noise |
| Inworld Voice Isolator | 48 kHz mono speech | speech, and the residue | 64M params, ~128–256 MB | Apache 2.0, code and weights | **Yes** | Better than DeepFilterNet 3 by its makers' benchmark. Mamba layers: ONNX export unproven. Offline and 20 ms look-ahead variants |
| RNNoise | 48 kHz mono speech | speech | tiny | BSD-3 | Yes | DeepFilterNet supersedes it |
| UVR DeNoise, DeNoise Lite | 44.1 kHz | vocal stem without noise | 127 / 18 MB | UVR's credit statement | Probably | VR architecture: a third runner |
| FoxJoy Reverb HQ | 44.1 kHz stereo | vocals without reverb | 66.8 MB | rests on UVR's statement, but FoxJoy made it | Probably | MDX-Net architecture, so nearly free once separation exists. For vocal stems, not mixes |
| anvuew dereverb_room | mono speech | speech without room | | GPL-3.0 | No | Resample isn't GPL |

Done without models (DSP): noise reduction, click removal, clip fix (quick: AR interpolation;
thorough: A-SPADE), repair, hum (notch with harmonics), reverb reduction (WPE, speech).

## Not yet looked at closely

Licences and sizes here are from memory and must be checked before anything is planned.

| Kind | Model | In → out | Needs |
|---|---|---|---|
| Transcribe speech | Whisper (tiny, base) | 16 kHz mono → text with times | annotation tracks |
| Transcribe notes | Spotify Basic Pitch | 22.05 kHz mono → notes (MIDI) | annotation or note tracks |
| Pitch tracking | CREPE (tiny) | 16 kHz mono → pitch per 10 ms | for autotune; DSP (YIN) may do |
| Voice conversion | RVC and similar | audio + a voice model → audio | two models; consent questions |
| Generate | MusicGen, Stable Audio Open | text → audio | large and slow; licences mostly non-commercial |

## What a pack's manifest will need

From the above: kind (separate, clean up, ...), architecture (mdx, spleeter, dfn, ...), format
version, sample rate and channels in, what comes out (stem names, or "the input minus this"),
STFT size and hop, chunk length and overlap, tensor names, licence text and credit line.
