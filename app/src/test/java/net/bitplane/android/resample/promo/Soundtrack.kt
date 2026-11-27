package net.bitplane.android.resample.promo

import net.bitplane.android.resample.audio.Document
import net.bitplane.android.resample.audio.Encoding
import net.bitplane.android.resample.audio.Samples
import net.bitplane.android.resample.audio.Store
import net.bitplane.android.resample.audio.WavReader
import net.bitplane.android.resample.fx.Amplify
import net.bitplane.android.resample.fx.BandPass
import net.bitplane.android.resample.fx.Bitcrush
import net.bitplane.android.resample.fx.ChangeRate
import net.bitplane.android.resample.fx.Distortion
import net.bitplane.android.resample.fx.Echo
import net.bitplane.android.resample.fx.Effect
import net.bitplane.android.resample.fx.EQ_BANDS
import net.bitplane.android.resample.fx.Flanger
import net.bitplane.android.resample.fx.GraphicEq
import net.bitplane.android.resample.fx.Limiter
import net.bitplane.android.resample.fx.LoudnessNormalize
import net.bitplane.android.resample.fx.Normalize
import net.bitplane.android.resample.fx.Paulstretch
import net.bitplane.android.resample.fx.Phaser
import net.bitplane.android.resample.fx.PitchShift
import net.bitplane.android.resample.fx.RATES
import net.bitplane.android.resample.fx.Range
import net.bitplane.android.resample.fx.Reverb
import net.bitplane.android.resample.fx.RingModulator
import net.bitplane.android.resample.fx.RobotVoice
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
 * Not a test: renders the promo video's soundtrack, made from nothing but the word "Resample" and
 * the app's own effects, so every sound in the video is one the app makes. Mixing, the placing of
 * sounds on the beat, is the only thing done here rather than by the app.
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

    private val bars = 13

    /** The graphic EQ's Radio shape: lows and highs cut, the middle lifted. */
    private val RADIO = EQ_BANDS.zip(listOf(-12.0, -12.0, -6.0, 0.0, 2.0, 4.0, 2.0, 0.0, -8.0, -12.0)) { f, db -> "b$f" to db }.toTypedArray()
    private val mix = FloatArray(((bars * bar + 0.2) * rate).toInt() * 2)
    private val cues = StringBuilder("time\tend\tevent\tdetail\n")

    @Test fun render() {
        assumeTrue("Only when asked for, with -Ppromo", System.getProperty("promo") != null)
        store = Store(tmp.root)

        val lead = voice("kokoro/emma_resample")
        val (re, sample) = split(lead)
        cue(0.0, bar, "voice", "kokoro emma")

        // Bar 1: the word, as recorded.
        place(lead, at = 0.2)
        cue(1.4, bar, "select", "sample ${secs(re.frames)} ${secs(lead.frames)}")

        // Bars 2-5: "sample" on every beat, a new effect every two beats.
        val loopFx: List<Pair<String, (Samples) -> Samples>> = listOf(
            "loop" to { x -> x },
            "echo" to { x -> fx(x, Echo, "delay" to beat * 500, "feedback" to 45.0, "level" to -4.0) },
            "pitch" to { x -> fx(x, PitchShift, "semitones" to 7.0) },
            "graphic_eq" to { x -> fx(x, GraphicEq, *RADIO) },
            "robot" to { x -> fx(x, RobotVoice, "pitch" to 110.0) },
            "flanger" to { x -> fx(x, Flanger, "depth" to 90.0, "feedback" to 70.0) },
            "bitcrush" to { x -> fx(x, Bitcrush, "bits" to 4.0, "downsample" to 6.0) },
            "reverb" to { x -> fx(fx(x, PitchShift, "semitones" to -5.0), Reverb, "room" to 85.0, "wet" to -3.0) },
        )
        for ((i, step) in loopFx.withIndex()) {
            val at = bar + i * 2 * beat
            val (name, f) = step
            val chop = f(sample)
            cue(at, 2 * beat, "effect", name)
            for (k in 0 until 2) place(chop, at = at + k * beat, maxSeconds = beat, gainDb = -2.0)
        }

        // Bars 6-9: "re" takes over, voice to voice: quarters, eighths, sixteenths, then a stutter
        // climbing an octave, and a beat of silence.
        val voices = listOf("kokoro/emma_resample", "kokoro/fable_resample", "flite/resample",
            "google/en-gb-x-gba-local_resample")
        val res = voices.map { split(voice(it)).first }
        cue(5 * bar, 4 * bar, "effect", "re-re-re")
        var hit = 0
        fun re(at: Double, len: Double, semitones: Double = 0.0, pan: Double = 0.0) {
            val r = res[hit++ % res.size]
            place(if (semitones == 0.0) r else fx(r, PitchShift, "semitones" to semitones), at = at, maxSeconds = len, gainDb = 2.0, pan = pan)
        }
        for (k in 0 until 4) re(5 * bar + k * beat, beat)
        for (k in 0 until 8) re(6 * bar + k * beat / 2, beat / 2, pan = if (k % 2 == 0) -0.3 else 0.3)
        for (k in 0 until 16) re(7 * bar + k * beat / 4, beat / 4, semitones = (k / 4).toDouble(), pan = if (k % 2 == 0) -0.4 else 0.4)
        cue(8 * bar, 3 * beat, "pitch", "rising")
        for (k in 0 until 24) re(8 * bar + k * beat / 8, beat / 8, semitones = k / 2.0, pan = if (k % 2 == 0) -0.5 else 0.5)

        cue(8 * bar + 3 * beat, beat, "effect", "normalize")

        // Bars 10-11: the drop. Each voice: "re-re-Resample!", through its own effect.
        val drop: List<Triple<String, String, (Samples) -> Samples>> = listOf(
            Triple("flite/resample", "ring_mod") { x -> fx(x, RingModulator, "freq" to 220.0) },
            Triple("kokoro/fable_resample_excited", "distortion") { x -> fx(x, Distortion, "drive" to 24.0) },
            Triple("google/en-gb-x-gba-local_resample_excited", "wah") { x -> fx(x, WahWah, "depth" to 90.0) },
            Triple("kokoro/emma_resample_excited", "phaser") { x -> fx(x, Phaser, "depth" to 90.0, "feedback" to 60.0) },
        )
        for ((i, d) in drop.withIndex()) {
            val at = 9 * bar + i * 2 * beat
            val (path, name, f) = d
            val raw = voice(path)
            val v = f(raw)
            val vre = f(split(raw).first)
            cue(at, 2 * beat, "effect", name)
            cue(at, 2 * beat, "voice", path.substringBefore('/') + " " + path.substringAfter('/').substringBefore('_'))
            place(vre, at = at, maxSeconds = beat / 4, gainDb = 2.0, pan = -0.3)
            place(vre, at = at + beat / 4, maxSeconds = beat / 4, gainDb = 2.0, pan = 0.3)
            place(v, at = at + beat / 2, maxSeconds = 1.5 * beat)
        }

        // Bar 12: the whole word stretched into a wash.
        val wash = fx(fx(lead, Paulstretch, "stretch" to 3.0, "window" to 0.25), Reverb, "room" to 90.0, "wet" to 0.0, "dry" to -12.0)
        cue(11 * bar, bar, "effect", "paulstretch")
        place(wash, at = 11 * bar, maxSeconds = bar, gainDb = -3.0)

        // Bar 13: the word again, as it was.
        cue(12 * bar, bar, "effect", "original")
        place(lead, at = 12 * bar + 0.2)

        master()
    }

    // --- The app's effects, made concrete -------------------------------------------------------

    private fun values(e: Effect, set: Array<out Pair<String, Double>>) = Values(e).also { v -> set.forEach { (k, x) -> v[k] = x } }

    /** [input] through [e], with its tail if it rings on, written out so chains don't recompute. */
    private fun fx(source: Samples, e: Effect, vararg set: Pair<String, Double>): Samples {
        // As the editor gives effects their input: a range of a document, which some read peaks from.
        val input = if (source is Document) Range(source, 0, source.frames) else source
        val v = values(e, set)
        val tail = if (e.hasTail) e.tail(v, rate) else 0L
        val analysis = if (e.analyses) e.analyse(input, rate, v, {}, { false }) else null
        return concrete(e.output(input, rate, v, tail, analysis))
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

    /**
     * A voice file, mono at the mix's rate (resampled by the app's own sample rate change). Flite's
     * is much quieter than the others and starts with a gap: that's trimmed, and normalized by the
     * app, as the video shows.
     */
    private fun voice(name: String): Samples {
        val raw = load(name)
        if (!name.startsWith("flite/")) return raw
        val doc = raw as Document
        val x = FloatArray(doc.frames.toInt()).also { doc.read(0, it.size, it) }
        val start = maxOf(0, x.indexOfFirst { abs(it) > 0.005f } - rate / 200).toLong()
        return fx(Document(rate, 1, doc.slice(start, doc.frames)), Normalize, "peak" to -1.0)
    }

    private fun load(name: String): Samples {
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
