package net.bitplane.android.resample.promo

import net.bitplane.android.resample.audio.Document
import net.bitplane.android.resample.audio.Encoding
import net.bitplane.android.resample.audio.Piece
import net.bitplane.android.resample.audio.Samples
import net.bitplane.android.resample.audio.Store
import net.bitplane.android.resample.audio.WavReader
import net.bitplane.android.resample.fx.Amplify
import net.bitplane.android.resample.fx.BandPass
import net.bitplane.android.resample.fx.Bitcrush
import net.bitplane.android.resample.fx.ChangeRate
import net.bitplane.android.resample.fx.Chirp
import net.bitplane.android.resample.fx.Distortion
import net.bitplane.android.resample.fx.Echo
import net.bitplane.android.resample.fx.Effect
import net.bitplane.android.resample.fx.FadeOut
import net.bitplane.android.resample.fx.Flanger
import net.bitplane.android.resample.fx.HighPass
import net.bitplane.android.resample.fx.Limiter
import net.bitplane.android.resample.fx.LoudnessNormalize
import net.bitplane.android.resample.fx.LowPass
import net.bitplane.android.resample.fx.Noise
import net.bitplane.android.resample.fx.Paulstretch
import net.bitplane.android.resample.fx.Phaser
import net.bitplane.android.resample.fx.PitchShift
import net.bitplane.android.resample.fx.RATES
import net.bitplane.android.resample.fx.Reverb
import net.bitplane.android.resample.fx.Reverse
import net.bitplane.android.resample.fx.RingModulator
import net.bitplane.android.resample.fx.RobotVoice
import net.bitplane.android.resample.fx.Tone
import net.bitplane.android.resample.fx.Values
import net.bitplane.android.resample.fx.WahWah
import net.bitplane.android.resample.io.WavWriter
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Not a test: renders the promo video's soundtrack, a beat made from the word "Resample", with the
 * app's own effects and generators, so every sound in the video is one the app makes. Mixing, the
 * placing of sounds on the beat, is the only thing done here rather than by the app.
 *
 * Run with `./gradlew testDebugUnitTest --tests '*Soundtrack*' -Ppromo`. Reads promo/voices/,
 * writes promo/out/soundtrack.wav and promo/out/cues.tsv (what happens when, for the video).
 */
class Soundtrack {
    @get:Rule val tmp = TemporaryFolder()

    private val rate = 44100
    private val bpm = 100.0
    private val beat = 60.0 / bpm
    private val bar = 4 * beat
    private val promo = File("../promo")
    private lateinit var store: Store

    private val bars = 20
    private val mix = FloatArray(((bars * bar + 2) * rate).toInt() * 2)
    private val cues = StringBuilder("time\tend\tevent\tdetail\n")

    @Test fun render() {
        assumeTrue("Only when asked for, with -Ppromo", System.getProperty("promo") != null)
        store = Store(tmp.root)

        val george = voice("kokoro/george_resample")
        val (re, sample) = split(george)
        cue(0.0, bar, "voice", "kokoro george")

        // Bar 1: the word, as recorded.
        place(george, at = 0.2)
        cue(1.4, bar, "select", "sample ${secs(re.frames)} ${secs(george.frames)}")

        // Bars 2-9: "sample" on every beat, a new effect each bar; the beat builds underneath.
        val loopFx: List<Pair<String, (Samples) -> Samples>> = listOf(
            "loop" to { x -> x },
            "echo" to { x -> fx(x, Echo, "delay" to beat * 500, "feedback" to 45.0, "level" to -4.0) },
            "pitch" to { x -> fx(x, PitchShift, "semitones" to 7.0) },
            "reverse" to { x -> fx(x, Reverse) },
            "robot" to { x -> fx(x, RobotVoice, "pitch" to 110.0) },
            "flanger" to { x -> fx(x, Flanger, "depth" to 90.0, "feedback" to 70.0) },
            "bitcrush" to { x -> fx(x, Bitcrush, "bits" to 4.0, "downsample" to 6.0) },
            "reverb" to { x -> fx(fx(x, PitchShift, "semitones" to -5.0), Reverb, "room" to 85.0, "wet" to -3.0) },
        )
        for ((i, step) in loopFx.withIndex()) {
            val b = 1 + i
            val (name, f) = step
            val chop = f(sample)
            cue(b * bar, bar, "effect", name)
            for (k in 0 until 4) place(chop, at = b * bar + k * beat, maxSeconds = beat, gainDb = -1.0)
            drums(b, kick = true, hats = i >= 2, snare = i >= 4)
            if (i >= 4) bass(b)
        }

        // Bars 10-13: "re" stutters in sixteenths, voice to voice, a low-pass opening up.
        val voices = listOf("flite/resample", "google/en-gb-x-gbd-local_resample", "kokoro/heart_resample",
            "kokoro/onyx_resample", "google/en-us-x-iol-local_resample", "kokoro/emma_resample")
        val res = voices.map { split(voice(it)).first }
        cue(9 * bar, 4 * bar, "effect", "re-re-re")
        for (b in 9 until 13) {
            val open = 700.0 * (20000.0 / 700.0).pow((b - 9) / 3.0)
            cue(b * bar, bar, "low_pass", "%.0f".format(open))
            for (k in 0 until 16) {
                val r = res[(k + b) % res.size]
                val up = fx(r, PitchShift, "semitones" to ((b - 9) * 3 + k / 4).toDouble().coerceAtMost(12.0))
                place(fx(up, LowPass, "freq" to open), at = b * bar + k * beat / 4, maxSeconds = beat / 4, gainDb = -2.0,
                    pan = if (k % 2 == 0) -0.4 else 0.4)
            }
            drums(b, kick = true, hats = true, snare = b == 12, roll = b == 12)
            bass(b)
        }

        // Bars 14-17: the drop. "Resample!" every half bar, each voice its own effect.
        val drop: List<Triple<String, String, (Samples) -> Samples>> = listOf(
            Triple("kokoro/fenrir_resample_excited", "distortion") { x -> fx(x, Distortion, "drive" to 24.0) },
            Triple("google/en-gb-x-gba-local_resample_excited", "wah") { x -> fx(x, WahWah, "depth" to 90.0) },
            Triple("kokoro/heart_resample_excited", "phaser") { x -> fx(x, Phaser, "depth" to 90.0, "feedback" to 60.0) },
            Triple("flite/resample", "ring_mod") { x -> fx(x, RingModulator, "freq" to 220.0) },
        )
        for ((i, d) in drop.withIndex()) {
            val b = 13 + i
            val (path, name, f) = d
            val v = f(voice(path))
            cue(b * bar, bar, "effect", name)
            cue(b * bar, bar, "voice", path.substringBefore('/') + " " + path.substringAfter('/').substringBefore('_'))
            place(v, at = b * bar, maxSeconds = 2 * beat)
            place(fx(v, Reverse), at = b * bar + 2 * beat, maxSeconds = beat, gainDb = -4.0)
            place(fx(sample, PitchShift, "semitones" to 12.0), at = b * bar + 3.5 * beat, maxSeconds = beat / 2, gainDb = -3.0)
            drums(b, kick = true, hats = true, snare = true, fourFloor = true)
            bass(b, eighths = true)
        }

        // Bars 18-19: the whole word stretched into a wash.
        val wash = fx(fx(george, Paulstretch, "stretch" to 6.0, "window" to 0.25), Reverb, "room" to 95.0, "wet" to 0.0, "dry" to -12.0)
        cue(17 * bar, 2 * bar, "effect", "paulstretch")
        place(wash, at = 17 * bar, maxSeconds = 2 * bar + beat, gainDb = -3.0)
        place(kick(), at = 17 * bar)

        // Bar 20: the word again, as it was.
        cue(19 * bar, bar, "effect", "original")
        place(george, at = 19 * bar + 0.2)

        master()
    }

    // --- Sounds ---------------------------------------------------------------------------------

    private fun kick() = fx(gen(Chirp, 0.22, "wave" to 0.0, "from" to 150.0, "to" to 42.0, "level" to -2.0), FadeOut, "shape" to 0.0)
    private fun snare(): Samples {
        val body = fx(gen(Noise, 0.16, "colour" to 0.0, "level" to -6.0), HighPass, "freq" to 1200.0)
        val tone = gen(Tone, 0.16, "wave" to 3.0, "freq" to 185.0, "level" to -10.0)
        return fx(sum(body, tone), FadeOut, "shape" to 0.0)
    }
    private fun hat() = fx(fx(gen(Noise, 0.05, "colour" to 0.0, "level" to -14.0), HighPass, "freq" to 7000.0), FadeOut, "shape" to 0.0)

    private val kickSound by lazy { kick() }
    private val snareSound by lazy { snare() }
    private val hatSound by lazy { hat() }

    private fun drums(b: Int, kick: Boolean, hats: Boolean, snare: Boolean, fourFloor: Boolean = false, roll: Boolean = false) {
        val t = b * bar
        if (kick) for (k in if (fourFloor) listOf(0, 1, 2, 3) else listOf(0, 2)) place(kickSound, at = t + k * beat)
        if (hats) for (k in 0 until 8) place(hatSound, at = t + k * beat / 2, gainDb = if (k % 2 == 0) -2.0 else -6.0, pan = 0.3)
        if (roll) for (k in 0 until 16) place(snareSound, at = t + k * beat / 4, gainDb = -22.0 + k * 0.8)
        else if (snare) for (k in listOf(1, 3)) place(snareSound, at = t + k * beat, pan = -0.1)
    }

    /** A saw bass, through the low-pass: A, A, F, G, one root a bar. */
    private fun bass(b: Int, eighths: Boolean = false) {
        val root = listOf(55.0, 55.0, 43.65, 49.0)[b % 4]
        val len = if (eighths) beat / 2 else beat
        val note = notes.getOrPut(root to eighths) {
            fx(fx(gen(Tone, len * 0.9, "wave" to 2.0, "freq" to root, "level" to -8.0), LowPass, "freq" to 500.0), FadeOut, "shape" to 1.0)
        }
        val steps = if (eighths) 8 else 4
        for (k in 0 until steps) place(note, at = b * bar + k * len, gainDb = -2.0)
    }

    private val notes = HashMap<Pair<Double, Boolean>, Samples>()

    // --- The app's effects, made concrete -------------------------------------------------------

    private fun values(e: Effect, set: Array<out Pair<String, Double>>) = Values(e).also { v -> set.forEach { (k, x) -> v[k] = x } }

    /** [input] through [e], with its tail if it rings on, written out so chains don't recompute. */
    private fun fx(input: Samples, e: Effect, vararg set: Pair<String, Double>): Samples {
        val v = values(e, set)
        val tail = if (e.hasTail) e.tail(v, rate) else 0L
        val analysis = if (e.analyses) e.analyse(input, rate, v, {}, { false }) else null
        return concrete(e.output(input, rate, v, tail, analysis))
    }

    /** [seconds] of a generator's sound. */
    private fun gen(e: Effect, seconds: Double, vararg set: Pair<String, Double>): Samples {
        val silence = Document(rate, 1, listOf(Piece.silence((seconds * rate).toLong())))
        return fx(silence, e, *set)
    }

    private fun concrete(x: Samples): Samples {
        val w = store.writer(x.channels, rate, Encoding.F32)
        val block = FloatArray(4096 * x.channels)
        var at = 0L
        while (at < x.frames) {
            val n = minOf(4096L, x.frames - at).toInt()
            x.read(at, n, block)
            w.write(block, n)
            at += n
        }
        return Document.of(w.finish())
    }

    private fun sum(a: Samples, b: Samples): Samples {
        val n = maxOf(a.frames, b.frames).toInt()
        val x = FloatArray(n)
        val y = FloatArray(n)
        a.read(0, n, x)
        b.read(0, n, y)
        for (i in 0 until n) x[i] += y[i]
        val w = store.writer(1, rate, Encoding.F32)
        w.write(x, n)
        return Document.of(w.finish())
    }

    /** A voice file, mono at the mix's rate (resampled by the app's own sample rate change). */
    private fun voice(name: String): Samples {
        val r = WavReader(File(promo, "voices/$name.wav").inputStream().buffered())
        val all = ArrayList<Float>()
        val buf = FloatArray(4096 * r.channels)
        while (true) {
            val n = r.read(buf, 4096)
            if (n <= 0) break
            for (f in 0 until n) {
                var s = 0f
                for (c in 0 until r.channels) s += buf[f * r.channels + c]
                all += s / r.channels
            }
        }
        val w = store.writer(1, r.sampleRate, Encoding.F32)
        w.write(all.toFloatArray(), all.size)
        val doc = Document.of(w.finish())
        if (r.sampleRate == rate) return doc
        val v = Values(ChangeRate).also { it["rate"] = RATES.indexOfFirst { p -> p.first == rate }.toDouble() }
        return concrete(ChangeRate.output(doc, r.sampleRate, v, 0))
    }

    /**
     * "Resample" split into "re" and "sample", where the s starts: the first run of noisy, hissy
     * frames (many zero crossings) after the voice has begun.
     */
    private fun split(word: Samples): Pair<Samples, Samples> {
        val n = word.frames.toInt()
        val x = FloatArray(n).also { word.read(0, n, it) }
        val hop = rate / 100
        val frames = n / hop
        val rms = DoubleArray(frames) { f -> sqrt((0 until hop).sumOf { x[f * hop + it].toDouble().let { s -> s * s } } / hop) }
        val zcr = DoubleArray(frames) { f -> (1 until hop).count { (x[f * hop + it - 1] < 0) != (x[f * hop + it] < 0) }.toDouble() / hop }
        val loud = rms.max()
        val start = rms.indexOfFirst { it > loud * 0.1 }
        var cut = -1
        for (f in start + 6 until frames - 3) {
            if ((0 until 3).all { zcr[f + it] > 0.2 && rms[f + it] > loud * 0.02 }) { cut = f; break }
        }
        // That finds the s once it's clearly hiss; its start is a little earlier, where the
        // crossings first climb past 0.08 (the vowel fading into hiss).
        while (cut > start + 1 && zcr[cut - 1] > 0.08) cut--
        val at = if (cut > 0) (cut * hop - hop / 2).toLong() else (n * 0.4).toLong()
        println("split ${secs(at)} of ${secs(word.frames)} (${if (cut > 0) "at the s" else "guessed"})")
        val doc = word as Document
        return Document(rate, 1, doc.slice(0, at)) to Document(rate, 1, doc.slice(at, doc.frames))
    }

    // --- Mixing ---------------------------------------------------------------------------------

    /** Adds [x] to the mix at [at] seconds, cut (with a short fade) at [maxSeconds]. */
    private fun place(x: Samples, at: Double, gainDb: Double = 0.0, pan: Double = 0.0, maxSeconds: Double = Double.MAX_VALUE) {
        val start = (at * rate).toInt()
        val len = minOf(x.frames, (maxSeconds * rate).toLong()).toInt()
        val buf = FloatArray(len * x.channels)
        x.read(0, len, buf)
        val g = 10.0.pow(gainDb / 20)
        val l = (g * cos((pan + 1) * PI / 4) * sqrt(2.0)).toFloat()
        val r = (g * sin((pan + 1) * PI / 4) * sqrt(2.0)).toFloat()
        val fade = minOf(len, rate / 200)
        for (f in 0 until len) {
            val o = (start + f) * 2
            if (o + 1 >= mix.size) break
            val edge = if (len < x.frames && f >= len - fade) (len - f).toFloat() / fade else 1f
            val a = buf[f * x.channels] * edge
            val b = buf[f * x.channels + x.channels - 1] * edge
            mix[o] += a * l
            mix[o + 1] += b * r
        }
    }

    /** Limits and loudness-normalises the mix with the app's own effects, then writes it. */
    private fun master() {
        val w = store.writer(2, rate, Encoding.F32)
        w.write(mix, mix.size / 2)
        var out: Samples = Document.of(w.finish())
        out = fx(out, Amplify, "gain" to -6.0)
        out = fx(out, Limiter, "ceiling" to -1.0, "input" to 6.0)
        out = fx(out, LoudnessNormalize, "target" to -14.0)
        File(promo, "out").mkdirs()
        val file = File(promo, "out/soundtrack.wav")
        file.delete()
        RandomAccessFile(file, "rw").channel.use { ch ->
            val wav = WavWriter(ch, 2, rate, 16, false)
            val block = FloatArray(8192)
            var at = 0L
            while (at < out.frames) {
                val n = minOf(4096L, out.frames - at).toInt()
                out.read(at, n, block)
                wav.write(block, n)
                at += n
            }
            wav.finish()
        }
        File(promo, "out/cues.tsv").writeText(cues.toString())
        var peak = 0f
        val all = FloatArray((out.frames * 2).toInt()).also { out.read(0, out.frames.toInt(), it) }
        for (s in all) peak = maxOf(peak, abs(s))
        println("wrote ${file.path}: ${secs(out.frames)} s, peak $peak")
    }

    private fun cue(at: Double, length: Double, event: String, detail: String) {
        cues.append("%.3f\t%.3f\t%s\t%s\n".format(at, at + length, event, detail))
    }

    private fun secs(frames: Long) = "%.3f".format(frames.toDouble() / rate)
}
