package net.bitplane.android.resample.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.random.Random

class PeaksTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun source(channels: Int, frames: Int, random: Random): Pair<Source, FloatArray> {
        val data = FloatArray(frames * channels) { random.nextFloat() * 2 - 1 }
        val writer = Store(tmp.root).writer(channels, 48000, Encoding.F32)
        // Uneven writes, to check the builder across calls.
        var at = 0
        while (at < frames) {
            val n = minOf(frames - at, random.nextInt(1, 5000))
            writer.write(data.copyOfRange(at * channels, (at + n) * channels), n)
            at += n
        }
        return writer.finish() to data
    }

    private fun brute(data: FloatArray, channels: Int, channel: Int, a: Long, b: Long): Pair<Float, Float> {
        var lo = Float.POSITIVE_INFINITY
        var hi = Float.NEGATIVE_INFINITY
        for (f in a until b) {
            val v = data[(f * channels + channel).toInt()]
            lo = minOf(lo, v)
            hi = maxOf(hi, v)
        }
        return lo to hi
    }

    /** Peaks are 16-bit, rounded outwards: never inside the true range, and within a step of it. */
    private fun close(what: String, want: Pair<Float, Float>, got: MinMax) {
        val step = 1 / 32767f + 1e-6f
        assertTrue("$what min ${got.min} vs ${want.first}", got.min <= want.first && want.first - got.min <= step)
        assertTrue("$what max ${got.max} vs ${want.second}", got.max >= want.second && got.max - want.second <= step)
    }

    @Test fun rangesMatchTheSamples() {
        val random = Random(1)
        // Past several levels, and not a whole number of buckets.
        val frames = 256 * 4 * 4 * 4 * 3 + 77
        val (source, data) = source(2, frames, random)
        val m = MinMax()
        repeat(2000) {
            val a = random.nextLong(0, frames.toLong())
            val b = random.nextLong(a + 1, frames + 1L)
            val c = random.nextInt(2)
            m.reset()
            source.peaks.minMax(c, a, b, m)
            close("[$a, $b) ch $c", brute(data, 2, c, a, b), m)
        }
    }

    @Test fun wholeAndTinyRanges() {
        val (source, data) = source(1, 1000, Random(2))
        val m = MinMax()
        source.peaks.minMax(0, 0, 1000, m)
        close("whole", brute(data, 1, 0, 0, 1000), m)
        m.reset()
        source.peaks.minMax(0, 500, 501, m)
        assertEquals(data[500] to data[500], m.min to m.max)
        m.reset()
        source.peaks.minMax(0, 2000, 3000, m)
        assertEquals(true, m.isEmpty)
    }

    @Test fun emptySource() {
        val source = Store(tmp.root).writer(2, 44100, Encoding.F32).finish()
        val m = MinMax()
        source.peaks.minMax(0, 0, 10, m)
        assertEquals(true, m.isEmpty)
        assertEquals(0f, source.peaks.peak)
    }
}

class LivePeaksTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun peaksAreUsableWhileWritingAndMatchAfter() {
        val store = Store(tmp.root)
        val writer = store.writer(1, 48000, Encoding.F32)
        val random = Random(4)
        val data = FloatArray(300_000) { random.nextFloat() * 2 - 1 }
        var at = 0
        val m = MinMax()
        while (at < data.size) {
            val n = minOf(960, data.size - at)
            writer.write(data.copyOfRange(at, at + n), n)
            at += n
            // Mid-write, the source and its peaks cover exactly what's been written.
            val s = writer.source
            assertEquals(at.toLong(), s.frames)
            m.reset()
            s.peaks.minMax(0, 0, s.frames, m)
            val slice = data.copyOfRange(0, at)
            assertTrue(m.min <= slice.min() && m.max >= slice.max())
        }
        val live = writer.source.peaks
        val done = writer.finish()
        for (k in 0 until 200) {
            val a = random.nextLong(0, data.size.toLong())
            val b = random.nextLong(a + 1, data.size + 1L)
            val x = MinMax().also { live.minMax(0, a, b, it) }
            val y = MinMax().also { done.peaks.minMax(0, a, b, it) }
            assertEquals(x.min to x.max, y.min to y.max)
        }
    }
}
