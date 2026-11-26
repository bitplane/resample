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
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

class ChannelsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val rate = 48000

    private fun range(data: FloatArray, channels: Int = 2): Range {
        val d = Document.of(Store(tmp.root).writer(channels, rate, Encoding.F32).apply { write(data, data.size / channels) }.finish())
        return Range(d, 0, d.frames)
    }
    private fun Samples.all() = FloatArray((frames * channels).toInt()).also { read(0, frames.toInt(), it) }
    private fun values(e: Effect, vararg set: Pair<String, Double>) = Values(e).also { v -> set.forEach { (k, x) -> v[k] = x } }
    private val lr = floatArrayOf(0.8f, 0.2f, -0.4f, 0.6f)

    @Test fun monoFromEitherSideOrABalance() {
        assertArrayEquals(floatArrayOf(0.5f, 0.1f), ToMono.output(range(lr), rate, Values(ToMono), 0).all(), 1e-6f)
        assertArrayEquals(floatArrayOf(0.8f, -0.4f), ToMono.output(range(lr), rate, values(ToMono, "take" to 1.0), 0).all(), 0f)
        assertArrayEquals(floatArrayOf(0.2f, 0.6f), ToMono.output(range(lr), rate, values(ToMono, "take" to 2.0), 0).all(), 0f)
        // Balance halfway to the right: a quarter left, three quarters right.
        assertArrayEquals(floatArrayOf(0.35f, 0.35f), ToMono.output(range(lr), rate, values(ToMono, "balance" to 50.0), 0).all(), 1e-6f)
        assertTrue(!ToMono.shows(ToMono.params[1], false, values(ToMono, "take" to 1.0)))
    }

    @Test fun invertOneSideOrBoth() {
        assertArrayEquals(floatArrayOf(-0.8f, -0.2f, 0.4f, -0.6f), Invert.output(range(lr), rate, Values(Invert), 0).all(), 0f)
        assertArrayEquals(floatArrayOf(0.8f, -0.2f, -0.4f, -0.6f), Invert.output(range(lr), rate, values(Invert, "channels" to 2.0), 0).all(), 0f)
    }

    @Test fun midSideRemovesTheCentreOrTheSides() {
        val noCentre = MidSide.output(range(lr), rate, values(MidSide, "mid" to 0.0), 0).all()
        assertArrayEquals(floatArrayOf(0.3f, -0.3f, -0.5f, 0.5f), noCentre, 1e-6f)
        val mono = MidSide.output(range(lr), rate, values(MidSide, "side" to 0.0), 0).all()
        assertArrayEquals(floatArrayOf(0.5f, 0.5f, 0.1f, 0.1f), mono, 1e-6f)
        assertArrayEquals(lr, MidSide.output(range(lr), rate, Values(MidSide), 0).all(), 1e-6f)
    }

    @Test fun panHoldsThePowerSteady() {
        val ones = floatArrayOf(1f, 1f)
        assertArrayEquals(ones, Pan.output(range(ones), rate, Values(Pan), 0).all(), 1e-6f)
        val left = Pan.output(range(ones), rate, values(Pan, "pan" to -100.0), 0).all()
        assertEquals(1f, left[0], 1e-6f)
        assertEquals(0f, left[1], 1e-6f)
    }

    @Test fun subtractingAReferenceMicCancelsItsNoise() {
        // Left: a voice-like tone plus noise. Right: the same noise, 0.8 as loud and 20 frames later.
        val r = Random(6)
        val noise = FloatArray(4 * rate + 40) { (r.nextFloat() * 2 - 1) * 0.2f }
        val data = FloatArray(4 * rate * 2)
        for (i in 0 until 4 * rate) {
            data[2 * i] = (0.3 * sin(2 * PI * 440 * i / rate)).toFloat() + noise[i + 20]
            data[2 * i + 1] = 0.8f * noise[i]
        }
        val input = range(data)
        val v = Values(SubtractChannels)
        val match = SubtractChannels.analyse(input, rate, v, {}, { false }) as ChannelMatch
        assertEquals(20, match.lag)
        assertEquals(1.25, match.gain, 0.05)
        val out = SubtractChannels.output(input, rate, v, 0, match).all()
        // What's left is the tone alone.
        var err = 0.0
        for (i in 1000 until 4 * rate - 1000) {
            val tone = 0.3 * sin(2 * PI * 440 * i / rate)
            err += (out[2 * i] - tone) * (out[2 * i] - tone)
        }
        val residual = 20 * log10(sqrt(err / (4 * rate - 2000)) / 0.2 * sqrt(3.0))
        // The gain is estimated from audio with the tone in it too, so not perfect: still very deep.
        assertTrue("noise left at $residual dB", residual < -35)
    }
}
