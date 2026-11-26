package net.bitplane.android.resample.fx

import net.bitplane.android.resample.audio.Document
import net.bitplane.android.resample.audio.Encoding
import net.bitplane.android.resample.audio.Samples
import net.bitplane.android.resample.audio.Store
import net.bitplane.android.resample.io.WavWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

class Effects2Test {
    @get:Rule val tmp = TemporaryFolder()
    private val rate = 48000

    private fun range(data: FloatArray, channels: Int = 1): Range {
        val s = Store(tmp.root).writer(channels, rate, Encoding.F32).apply { write(data, data.size / channels) }.finish()
        val d = Document.of(s)
        return Range(d, 0, d.frames)
    }

    private fun Samples.all() = FloatArray((frames * channels).toInt()).also { read(0, frames.toInt(), it) }
    private fun sine(hz: Double, frames: Int, amp: Double = 0.5) = FloatArray(frames) { (amp * sin(2 * PI * hz * it / rate)).toFloat() }
    private fun values(e: Effect, vararg set: Pair<String, Double>) = Values(e).also { v -> set.forEach { (k, x) -> v[k] = x } }
    private fun rms(x: FloatArray, from: Int = 0, to: Int = x.size) = sqrt((from until to).sumOf { x[it].toDouble() * x[it] } / (to - from))
    private fun db(x: Double) = 20 * log10(x)

    /** Gain in dB that [e] applies to a sine at [hz], measured away from the edges. */
    private fun gainAt(e: Effect, hz: Double, vararg set: Pair<String, Double>): Double {
        val input = sine(hz, rate)
        val out = e.output(range(input), rate, values(e, *set), 0).all()
        return db(rms(out, rate / 4, rate) / rms(input, rate / 4, rate))
    }

    @Test fun highAndLowPassCutWhereTheySay() {
        assertTrue(gainAt(HighPass, 100.0, "freq" to 1000.0) < -40)
        assertEquals(0.0, gainAt(HighPass, 8000.0, "freq" to 1000.0), 0.5)
        assertEquals(-3.0, gainAt(HighPass, 1000.0, "freq" to 1000.0, "slope" to 0.0), 0.5)
        assertTrue(gainAt(LowPass, 10000.0, "freq" to 1000.0) < -40)
        assertEquals(0.0, gainAt(LowPass, 100.0, "freq" to 1000.0), 0.5)
    }

    @Test fun notchTakesOutOneFrequencyAndItsOvertones() {
        assertTrue(gainAt(Notch, 1000.0, "freq" to 1000.0, "harmonics" to 0.0) < -20)
        assertEquals(0.0, gainAt(Notch, 1500.0, "freq" to 1000.0, "harmonics" to 0.0), 1.0)
        assertTrue(gainAt(Notch, 3000.0, "freq" to 1000.0, "harmonics" to 1.0) < -20)
    }

    @Test fun bassTrebleAndEqBoostWhereTheySay() {
        assertEquals(6.0, gainAt(BassTreble, 40.0, "bass" to 6.0), 1.0)
        assertEquals(0.0, gainAt(BassTreble, 1000.0, "bass" to 6.0), 1.0)
        assertEquals(6.0, gainAt(BassTreble, 15000.0, "treble" to 6.0), 1.0)
        assertEquals(6.0, gainAt(GraphicEq, 1000.0, "b1000" to 6.0), 0.5)
        assertEquals(0.0, gainAt(GraphicEq, 1000.0), 0.05)
        assertTrue(abs(gainAt(GraphicEq, 250.0, "b1000" to 6.0)) < 1.0)
    }

    @Test fun eqResponseMatchesWhatItDoes() {
        // The curve the panel draws agrees with the measured gain.
        val v = values(GraphicEq, "b1000" to 6.0, "b125" to -4.0)
        assertEquals(gainAt(GraphicEq, 1000.0, "b1000" to 6.0, "b125" to -4.0), GraphicEq.response(v, rate, 1000.0)!!, 0.3)
        assertEquals(gainAt(GraphicEq, 125.0, "b1000" to 6.0, "b125" to -4.0), GraphicEq.response(v, rate, 125.0)!!, 0.3)
        assertEquals(0.0, GraphicEq.response(Values(GraphicEq), rate, 3000.0)!!, 1e-9)
    }

    @Test fun compressorFollowsItsCurve() {
        // A steady sine 12 dB over the threshold at 4:1 should come out 3 dB over it.
        val input = sine(1000.0, rate, amp = Math.pow(10.0, -6.0 / 20))
        val v = values(Compressor, "threshold" to -18.0, "ratio" to 4.0, "knee" to 0.0, "makeup" to 0.0, "attack" to 1.0, "release" to 500.0)
        val out = Compressor.output(range(input), rate, v, 0).all()
        val peak = out.copyOfRange(rate / 2, rate).maxOf { abs(it) }.toDouble()
        assertEquals(-15.0, db(peak), 1.0)
    }

    @Test fun limiterNeverPassesItsCeilingAndKeepsTime() {
        val r = Random(9)
        val input = FloatArray(rate) { (r.nextFloat() * 2 - 1) * 0.05f }
        input[20000] = 3f
        input[30000] = -2f
        val v = values(Limiter, "ceiling" to -1.0)
        val out = Limiter.output(range(input), rate, v, 0).all()
        val ceiling = Math.pow(10.0, -1.0 / 20).toFloat()
        assertTrue(out.all { abs(it) <= ceiling + 1e-4f })
        // The spike is where it was, not delayed by the look-ahead.
        assertEquals(20000, out.indices.maxBy { abs(out[it]) })
        // And quiet audio away from the spikes passes untouched.
        assertEquals(input[5000], out[5000], 1e-6f)
    }

    @Test fun gateOpensInTimeAndQuietensTheGaps() {
        val r = Random(3)
        val input = FloatArray(2 * rate) { (r.nextFloat() * 2 - 1) * 0.001f }
        for (i in rate / 2 until rate) input[i] += (0.5 * sin(2 * PI * 440 * i / rate)).toFloat()
        val v = values(Gate, "threshold" to -40.0, "reduction" to 30.0, "attack" to 3.0, "hold" to 50.0, "release" to 50.0)
        val out = Gate.output(range(input), rate, v, 0).all()
        // The burst's first cycle comes through at full strength: the look-ahead opened it in time.
        val start = rate / 2
        assertEquals(rms(input, start, start + 110), rms(out, start, start + 110), 0.01)
        // Well into the gap after, the noise is 30 dB down.
        val gap = rms(out, rate + rate / 2, 2 * rate) / rms(input, rate + rate / 2, 2 * rate)
        assertEquals(-30.0, db(gap), 1.5)
    }

    @Test fun loudnessOfTheEbuReferenceTone() {
        // EBU Tech 3341: a 1 kHz stereo sine at -23 dBFS reads -23 LUFS.
        val amp = Math.pow(10.0, -23.0 / 20)
        val st = FloatArray(2 * 10 * rate) { i -> (amp * sin(2 * PI * 1000 * (i / 2) / rate)).toFloat() }
        assertEquals(-23.0, loudness(range(st, 2), rate)!!, 0.1)
    }

    @Test fun loudnessAgreesWithFfmpeg() {
        assumeTrue(runCatching { ProcessBuilder("which", "ffmpeg").start().waitFor() == 0 }.getOrDefault(false))
        // Something like speech: noise bursts of varying level, with gaps.
        val r = Random(11)
        val data = FloatArray(2 * 20 * rate) { i ->
            val t = i / 2 / rate.toDouble()
            val level = if ((t * 3).toInt() % 4 == 3) 0.0 else 0.1 + 0.3 * abs(sin(t))
            (level * (r.nextFloat() * 2 - 1) * (0.5 + 0.5 * cos(2 * PI * 200 * t))).toFloat()
        }
        val ours = loudness(range(data, 2), rate)!!
        val wav = File(tmp.root, "l.wav")
        RandomAccessFile(wav, "rw").channel.use { ch ->
            WavWriter(ch, 2, rate, 32, float = true).apply { write(data, data.size / 2); finish() }
        }
        val p = ProcessBuilder("ffmpeg", "-nostats", "-i", wav.path, "-af", "ebur128", "-f", "null", "-").redirectErrorStream(true).start()
        val log = p.inputStream.bufferedReader().readText()
        p.waitFor()
        val theirs = Regex("I:\\s+(-?[0-9.]+) LUFS").findAll(log).last().groupValues[1].toDouble()
        assertEquals(theirs, ours, 0.2)
    }

    @Test fun loudnessNormaliseHitsItsTarget() {
        val input = sine(500.0, 5 * rate, amp = 0.05)
        val v = values(LoudnessNormalize, "target" to -16.0, "limit" to 0.0)
        val r = range(input)
        val measured = LoudnessNormalize.analyse(r, rate, v, {}, { false })
        val out = LoudnessNormalize.output(r, rate, v, 0, measured)
        assertEquals(-16.0, loudness(out, rate)!!, 0.1)
    }

    private fun crossings(x: FloatArray, from: Int = 0, to: Int = x.size) = (maxOf(1, from) until to).count { x[it - 1] < 0 && x[it] >= 0 }

    @Test fun tempoChangesLengthNotPitch() {
        val input = sine(440.0, 4 * rate)
        val out = Tempo.output(range(input), rate, values(Tempo, "tempo" to 200.0), 0).all()
        assertEquals(2 * rate, out.size)
        // 440 crossings a second still, in the middle.
        assertEquals(440.0, crossings(out, rate / 2, rate + rate / 2).toDouble(), 6.0)
        assertEquals(rms(input), rms(out, rate / 4, out.size - rate / 4), 0.05)
        val slow = Tempo.output(range(input), rate, values(Tempo, "tempo" to 75.0), 0).all()
        assertEquals((4 * rate / 0.75).toInt().toDouble(), slow.size.toDouble(), 1.0)
        assertEquals(440.0, crossings(slow, rate, 2 * rate).toDouble(), 6.0)
    }

    @Test fun pitchShiftChangesPitchNotLength() {
        val input = sine(440.0, 3 * rate)
        val out = PitchShift.output(range(input), rate, values(PitchShift, "semitones" to 12.0), 0).all()
        assertEquals(input.size, out.size)
        assertEquals(880.0, crossings(out, rate, 2 * rate).toDouble(), 10.0)
        val down = PitchShift.output(range(input), rate, values(PitchShift, "semitones" to -12.0), 0).all()
        assertEquals(220.0, crossings(down, rate, 2 * rate).toDouble(), 6.0)
    }

    @Test fun stretchedReadsBackConsistently() {
        val s = Stretched(range(sine(300.0, rate)), 1.5, rate)
        val whole = s.all()
        val part = FloatArray(500)
        for (start in listOf(10000L, 9800L, 20000L, 100L)) {
            s.read(start, 500, part)
            for (i in 0 until 500) assertEquals(whole[(start + i).toInt()], part[i], 0f)
        }
    }

    /** The level of [hz] in [x], by Goertzel. */
    private fun tone(x: FloatArray, hz: Double, from: Int, to: Int): Double {
        val w = 2 * PI * hz / rate
        val k = 2 * cos(w)
        var s1 = 0.0
        var s2 = 0.0
        for (i in from until to) {
            val s = x[i] + k * s1 - s2
            s2 = s1
            s1 = s
        }
        return sqrt(s1 * s1 + s2 * s2 - k * s1 * s2) / (to - from)
    }

    @Test fun noiseReductionTakesOutTheNoiseAndKeepsTheTone() {
        val r = Random(5)
        val input = FloatArray(4 * rate) { (r.nextFloat() * 2 - 1) * 0.03f }
        for (i in 2 * rate until 4 * rate) input[i] += (0.3 * sin(2 * PI * 1000 * i / rate)).toFloat()
        val all = range(input)
        val profile = NoiseReduction.learn(Range(all.doc, 0, rate.toLong()), rate) { false }
        val v = values(NoiseReduction, "reduction" to 18.0)
        val out = NoiseReduction.output(all, rate, v, 0, profile).all()
        val before = rms(input, rate / 2, 2 * rate - 4096)
        val after = rms(out, rate / 2, 2 * rate - 4096)
        assertTrue("noise down ${db(after / before)} dB", db(after / before) < -12)
        val toneIn = tone(input, 1000.0, 3 * rate, 4 * rate - 4096)
        val toneOut = tone(out, 1000.0, 3 * rate, 4 * rate - 4096)
        assertEquals(0.0, db(toneOut / toneIn), 1.0)
    }

    @Test fun dcOffsetComesOut() {
        val input = FloatArray(10000) { 0.1f + (0.2 * sin(it * 0.01)).toFloat() }
        val r = range(input)
        val means = DcOffset.analyse(r, rate, Values(DcOffset), {}, { false })
        val out = DcOffset.output(r, rate, Values(DcOffset), 0, means).all()
        assertEquals(0.0, out.average(), 0.01)
    }

    @Test fun longPausesAreShortened() {
        // One second of tone, three of silence, one of tone.
        val input = FloatArray(5 * rate)
        for (i in 0 until rate) input[i] = (0.5 * sin(2 * PI * 300 * i / rate)).toFloat()
        for (i in 4 * rate until 5 * rate) input[i] = (0.5 * sin(2 * PI * 300 * i / rate)).toFloat()
        val r = range(input)
        val v = values(TruncateSilence, "threshold" to -45.0, "longer" to 1.0, "keep" to 0.5)
        val splices = TruncateSilence.analyse(r, rate, v, {}, { false }) as Splices
        assertEquals(1, splices.pauses)
        val out = TruncateSilence.output(r, rate, v, 0, splices).all()
        assertEquals(2.5 * rate, out.size.toDouble(), rate * 0.03)
        // Both tones whole.
        assertEquals(rms(input, 0, rate), rms(out, 0, rate), 0.01)
        assertEquals(rms(input, 4 * rate, 5 * rate), rms(out, out.size - rate, out.size), 0.01)
    }

    @Test fun fftRoundTrips() {
        val fft = Fft(64)
        val re = DoubleArray(64) { sin(it * 0.3) + 0.5 }
        val im = DoubleArray(64)
        val orig = re.copyOf()
        fft.transform(re, im)
        assertEquals(orig.sum(), re[0], 1e-9)
        fft.transform(re, im, inverse = true)
        for (i in 0 until 64) assertEquals(orig[i], re[i] / 64, 1e-9)
    }
}

class NoiseEstimateTest {
    @get:org.junit.Rule val tmp = org.junit.rules.TemporaryFolder()

    @org.junit.Test fun estimatedNoiseWorksWithoutLearning() {
        val rate = 48000
        val r = kotlin.random.Random(8)
        // Speech-like: a tone that comes and goes, over steady noise.
        val input = FloatArray(6 * rate) { i ->
            val on = (i / (rate / 2)) % 3 != 2
            ((r.nextFloat() * 2 - 1) * 0.02 + if (on) 0.3 * kotlin.math.sin(2 * kotlin.math.PI * 800 * i / rate) else 0.0).toFloat()
        }
        val s = net.bitplane.android.resample.audio.Store(tmp.root).writer(1, rate, net.bitplane.android.resample.audio.Encoding.F32)
            .apply { write(input, input.size) }.finish()
        val d = net.bitplane.android.resample.audio.Document.of(s)
        val all = Range(d, 0, d.frames)
        val v = Values(NoiseReduction).also { it["reduction"] = 18.0 }
        val profile = NoiseReduction.analyse(all, rate, v, {}, { false }) as NoiseProfile
        org.junit.Assert.assertTrue(profile.estimated)
        val out = FloatArray(input.size).also { NoiseReduction.output(all, rate, v, 0, profile).read(0, input.size, it) }
        fun rms(x: FloatArray, a: Int, b: Int) = kotlin.math.sqrt((a until b).sumOf { x[it].toDouble() * x[it] } / (b - a))
        // A gap (no tone): from 1.0 to 1.5 s, the noise should be well down.
        val gap = 20 * kotlin.math.log10(rms(out, rate + 2400, rate * 3 / 2 - 2400) / rms(input, rate + 2400, rate * 3 / 2 - 2400))
        org.junit.Assert.assertTrue("gap down $gap dB", gap < -10)
        // The tone, where it's on, is kept.
        val tone = 20 * kotlin.math.log10(rms(out, 2 * rate, 2 * rate + rate / 4) / rms(input, 2 * rate, 2 * rate + rate / 4))
        org.junit.Assert.assertTrue("tone $tone dB", tone > -1.5)
    }
}
