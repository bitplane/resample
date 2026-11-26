package net.bitplane.android.resample.audio

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.random.Random

class PeaksTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun source(channels: Int, frames: Int, random: Random): Pair<Source, FloatArray> {
        val data = FloatArray(frames * channels) { random.nextFloat() * 2 - 1 }
        val writer = Source.Writer(tmp.root, channels, 48000)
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

    @Test fun rangesMatchTheSamplesExactly() {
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
            assertEquals("[$a, $b) ch $c", brute(data, 2, c, a, b), m.min to m.max)
        }
    }

    @Test fun wholeAndTinyRanges() {
        val (source, data) = source(1, 1000, Random(2))
        val m = MinMax()
        source.peaks.minMax(0, 0, 1000, m)
        assertEquals(brute(data, 1, 0, 0, 1000), m.min to m.max)
        m.reset()
        source.peaks.minMax(0, 500, 501, m)
        assertEquals(data[500] to data[500], m.min to m.max)
        m.reset()
        source.peaks.minMax(0, 2000, 3000, m)
        assertEquals(true, m.isEmpty)
    }

    @Test fun emptySource() {
        val source = Source.Writer(tmp.root, 2, 44100).finish()
        val m = MinMax()
        source.peaks.minMax(0, 0, 10, m)
        assertEquals(true, m.isEmpty)
        assertEquals(0f, source.peaks.peak)
    }
}
