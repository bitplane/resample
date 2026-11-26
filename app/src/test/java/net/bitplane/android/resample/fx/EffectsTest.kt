package net.bitplane.android.resample.fx

import net.bitplane.android.resample.audio.Document
import net.bitplane.android.resample.audio.Encoding
import net.bitplane.android.resample.audio.Samples
import net.bitplane.android.resample.audio.Store
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class EffectsTest {
    @get:Rule val tmp = TemporaryFolder()

    private val rate = 48000

    private fun doc(data: FloatArray, channels: Int = 1): Document =
        Document.of(Store(tmp.root).writer(channels, rate, Encoding.F32).apply { write(data, data.size / channels) }.finish())

    private fun range(data: FloatArray, channels: Int = 1) = doc(data, channels).let { Range(it, 0, it.frames) }

    private fun Samples.all() = FloatArray((frames * channels).toInt()).also { read(0, frames.toInt(), it) }

    private fun sine(hz: Double, frames: Int, amp: Double = 0.5) = FloatArray(frames) { (amp * sin(2 * PI * hz * it / rate)).toFloat() }

    private fun crossings(x: FloatArray): Int = (1 until x.size).count { x[it - 1] < 0 && x[it] >= 0 }

    private fun rms(x: FloatArray, from: Int = 0, to: Int = x.size) =
        sqrt((from until to).sumOf { x[it].toDouble() * x[it] } / (to - from))

    private fun near(want: Int, got: Int, slack: Int) = assertTrue("$got, wanted $want ± $slack", abs(got - want) <= slack)

    private fun values(e: Effect, vararg set: Pair<String, Double>) = Values(e).also { v -> set.forEach { (k, x) -> v[k] = x } }

    @Test fun amplifyBySixDecibelsDoubles() {
        val out = Amplify.output(range(floatArrayOf(0.1f, -0.2f, 0.3f)), rate, values(Amplify, "gain" to 6.0206), 0).all()
        assertArrayEquals(floatArrayOf(0.2f, -0.4f, 0.6f), out, 1e-4f)
    }

    @Test fun normaliseBringsThePeakToTheTarget() {
        val out = Normalize.output(range(floatArrayOf(0.1f, -0.25f, 0.2f)), rate, values(Normalize, "peak" to 0.0), 0).all()
        assertEquals(1f, out.maxOf { abs(it) }, 1e-3f)
    }

    @Test fun normaliseCanTreatChannelsSeparately() {
        val data = floatArrayOf(0.5f, 0.1f, -0.25f, -0.05f)
        val v = values(Normalize, "peak" to 0.0, "separate" to 1.0)
        val out = Normalize.output(range(data, 2), rate, v, 0).all()
        assertArrayEquals(floatArrayOf(1f, 1f, -0.5f, -0.5f), out, 1e-3f)
    }

    @Test fun fadesGoFromNothingToEverything() {
        val ones = FloatArray(1000) { 1f }
        val fadeIn = FadeIn.output(range(ones), rate, values(FadeIn, "shape" to 0.0), 0).all()
        assertEquals(0f, fadeIn.first(), 0f)
        assertEquals(1f, fadeIn.last(), 1e-6f)
        assertEquals(0.5f, fadeIn[500], 0.01f)
        val fadeOut = FadeOut.output(range(ones), rate, values(FadeOut, "shape" to 1.0), 0).all()
        assertEquals(1f, fadeOut.first(), 1e-6f)
        assertEquals(0f, fadeOut.last(), 1e-6f)
    }

    @Test fun reverseReadsBackwardsFromAnywhere() {
        val r = Reverse.output(range(FloatArray(10) { it.toFloat() }), rate, Values(Reverse), 0)
        assertArrayEquals(FloatArray(10) { 9f - it }, r.all(), 0f)
        val part = FloatArray(3)
        r.read(4, 3, part)
        assertArrayEquals(floatArrayOf(5f, 4f, 3f), part, 0f)
    }

    @Test fun doubleSpeedHalvesTheLengthAndDoublesThePitch() {
        val input = sine(440.0, rate)
        val out = Speed.output(range(input), rate, values(Speed, "speed" to 200.0), 0).all()
        assertEquals(rate / 2, out.size)
        near(440, crossings(out), 2)
        val slow = Speed.output(range(input), rate, values(Speed, "speed" to 50.0), 0).all()
        assertEquals(rate * 2, slow.size)
        near(440, crossings(slow), 2)
        // The level survives, away from the ends.
        assertEquals(rms(input), rms(slow, 1000, slow.size - 1000), 0.01)
    }

    @Test fun speedingUpFiltersOutWhatWouldAlias() {
        // 20 kHz at double speed would be 40 kHz: above Nyquist, so it should go, not fold back.
        val out = Speed.output(range(sine(20000.0, rate)), rate, values(Speed, "speed" to 200.0), 0).all()
        assertTrue(rms(out, 500, out.size - 500) < 0.01)
    }

    @Test fun sampleRateChangeKeepsTheSound() {
        val input = sine(1000.0, rate)
        val v = values(ChangeRate, "rate" to RATES.indexOfFirst { it.first == 44100 }.toDouble())
        assertEquals(44100, ChangeRate.outRate(rate, v))
        val out = ChangeRate.output(range(input), rate, v, 0).all()
        assertEquals(44100, out.size)
        near(1000, crossings(out), 2)
        assertEquals(rms(input), rms(out, 500, out.size - 500), 0.005)
    }

    @Test fun echoRepeatsAndRingsOn() {
        val impulse = FloatArray(100).also { it[0] = 1f }
        val v = values(Echo, "delay" to 10.0, "feedback" to 50.0, "level" to 0.0)
        val tail = Echo.tail(v, rate)
        val out = Echo.output(range(impulse), rate, v, tail).all()
        assertEquals(100 + tail.toInt(), out.size)
        val d = 480
        assertEquals(1f, out[0], 1e-6f)
        assertEquals(1f, out[d], 1e-6f)
        assertEquals(0.5f, out[2 * d], 1e-6f)
        assertEquals(0.25f, out[3 * d], 1e-6f)
        // By the end of the tail it's died away.
        assertTrue(abs(out.last()) < 0.001f)
    }

    @Test fun reverbDecaysWithinItsTail() {
        val impulse = FloatArray(100).also { it[0] = 1f }
        val v = values(Reverb, "dry" to -60.0)
        val tail = Reverb.tail(v, rate)
        val out = Reverb.output(range(impulse, 1), rate, v, tail).all()
        val early = rms(out, 0, rate / 4)
        val late = rms(out, out.size - rate / 4, out.size)
        assertTrue("early $early late $late", early > 0.001 && late < early / 300)
    }

    @Test fun streamedOutputIsTheSameReadInAnyOrder() {
        val input = sine(300.0, 20000)
        val v = values(Echo, "delay" to 50.0, "feedback" to 60.0)
        val whole = Echo.output(range(input), rate, v, 0).all()
        val s = Echo.output(range(input), rate, v, 0)
        val part = FloatArray(1000)
        for (start in listOf(15000L, 3000L, 4000L, 19000L)) {
            s.read(start, 1000, part)
            for (i in 0 until 1000) assertEquals(whole[(start + i).toInt()], part[i], 0f)
        }
    }

    @Test fun tailMixAddsWhatFollowsTheSelection() {
        val d = doc(FloatArray(10) { 0.1f })
        val wet = Padded(Range(d, 0, 4), 6) // Four frames of selection, two of "tail" (silence here).
        val out = TailMix(wet, d, 0, 4).all()
        assertArrayEquals(floatArrayOf(0.1f, 0.1f, 0.1f, 0.1f, 0.1f, 0.1f), out, 1e-6f)
    }

    @Test fun toneIsInTuneAndNoiseIsRepeatable() {
        val v = values(Tone, "freq" to 1000.0, "level" to 0.0, "duration" to 1.0)
        val tone = Tone.output(Padded(Empty(1), rate.toLong()), rate, v, 0).all()
        assertEquals(rate, tone.size)
        near(1000, crossings(tone), 1)
        assertEquals(1 / sqrt(2.0), rms(tone), 0.01)
        for (wave in 1..3) {
            val w = Tone.output(Padded(Empty(1), 4800), rate, values(Tone, "wave" to wave.toDouble(), "level" to 0.0), 0).all()
            assertTrue(w.all { abs(it) < 1.2f })
        }
        val nv = values(Noise, "colour" to 1.0, "duration" to 0.5)
        val a = Noise.output(Padded(Empty(2), 24000), rate, nv, 0).all()
        val b = Noise.output(Padded(Empty(2), 24000), rate, nv, 0).all()
        assertArrayEquals(a, b, 0f)
        assertTrue(rms(a) > 0.01)
    }

    @Test fun generatorsMixIntoTheSelection() {
        val d = doc(FloatArray(4800) { 0.25f })
        val noise = Noise.output(Padded(Empty(1), 4800), rate, values(Noise, "level" to -6.0), 0)
        val mixed = Mixed(Range(d, 0, 4800), noise).all()
        val alone = noise.all()
        for (i in mixed.indices) assertEquals(0.25f + alone[i], mixed[i], 1e-6f)
    }

    @Test fun monoAndStereoConvert() {
        val stereo = range(floatArrayOf(1f, 0f, 0.5f, 0.5f), 2)
        assertArrayEquals(floatArrayOf(0.5f, 0.5f), ToMono.output(stereo, rate, Values(ToMono), 0).all(), 0f)
        val mono = range(floatArrayOf(0.25f, -0.5f))
        assertArrayEquals(floatArrayOf(0.25f, 0.25f, -0.5f, -0.5f), ToStereo.output(mono, rate, Values(ToStereo), 0).all(), 0f)
    }

    @Test fun everyEffectHasItsWords() {
        // Resource ids exist for every effect; the strings themselves are checked by lint.
        for (e in Effects.all) {
            assertTrue(e.id, e.name != 0 && e.about != 0 && e.keywords != 0)
        }
        assertEquals(Effects.all.size, Effects.all.map { it.id }.toSet().size)
    }
}
