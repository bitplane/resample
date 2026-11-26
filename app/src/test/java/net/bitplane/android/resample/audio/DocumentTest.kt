package net.bitplane.android.resample.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random

class DocumentTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun source(data: FloatArray, channels: Int = 1, rate: Int = 48000): Source =
        Source.Writer(tmp.root, channels, rate).apply { write(data, data.size / channels) }.finish()

    @Test fun readsAcrossPiecesAndPastTheEnds() {
        val a = source(FloatArray(100) { it.toFloat() })
        val b = source(FloatArray(100) { 1000f + it })
        val doc = Document(48000, 1, listOf(Piece(a, 90, 10), Piece(b, 0, 5), Piece(a, 0, 3)))
        assertEquals(18L, doc.frames)
        val out = FloatArray(22)
        doc.read(-2, 22, out)
        val want = floatArrayOf(0f, 0f) + FloatArray(10) { 90f + it } + FloatArray(5) { 1000f + it } +
            floatArrayOf(0f, 1f, 2f, 0f, 0f)
        assertArrayEquals(want, out, 0f)
    }

    @Test fun minMaxAcrossPiecesMatchesTheSamples() {
        val random = Random(3)
        val data = FloatArray(50_000) { random.nextFloat() * 2 - 1 }
        val s = source(data)
        val pieces = listOf(Piece(s, 12_345, 20_000), Piece(s, 3, 999), Piece(s, 40_000, 10_000))
        val doc = Document(48000, 1, pieces)
        val flat = FloatArray(doc.frames.toInt()).also { doc.read(0, it.size, it) }
        val m = MinMax()
        repeat(500) {
            val a = random.nextLong(0, doc.frames)
            val b = random.nextLong(a + 1, doc.frames + 1)
            m.reset()
            doc.minMax(0, a, b, m)
            val slice = flat.copyOfRange(a.toInt(), b.toInt())
            assertEquals(slice.min() to slice.max(), m.min to m.max)
        }
    }

    @Test fun columnsCoverEveryFrameOnce() {
        val s = source(FloatArray(1000) { if (it == 333) 1f else 0f })
        val doc = Document.of(s)
        val out = FloatArray(2 * 7)
        doc.columns(0, 0.0, 1000 / 7.0, 7, out, MinMax())
        val peaks = (0 until 7).filter { out[2 * it + 1] == 1f }
        assertEquals(listOf(2), peaks)
        // Past the end, columns are empty.
        doc.columns(0, 900.0, 50.0, 7, out, MinMax())
        assertTrue(out[4].isNaN() && out[13].isNaN())
    }

    /** Three tones with gaps of 0.5 s, 0.05 s (too short to split on) and 0.5 s between. */
    @Test fun doubleTapFindsTheStretchOfSound() {
        val rate = 48000
        val spans = listOf(0.5 to 1.0, 1.5 to 2.0, 2.05 to 2.5, 3.0 to 3.5)
        val data = FloatArray(4 * rate) { i ->
            val t = i / rate.toDouble()
            if (spans.any { t >= it.first && t < it.second }) (0.5 * sin(t * 2000)).toFloat() else 0f
        }
        val doc = Document.of(source(data, rate = rate))
        fun near(frames: Long, seconds: Double) = abs(frames / rate.toDouble() - seconds) < 0.03

        val first = doc.stretchAround((0.75 * rate).toLong())
        assertTrue("$first", near(first.first, 0.5) && near(first.last + 1, 1.0))
        val joined = doc.stretchAround((1.7 * rate).toLong())
        assertTrue("$joined", near(joined.first, 1.5) && near(joined.last + 1, 2.5))
        val gap = doc.stretchAround((1.25 * rate).toLong())
        assertTrue("$gap", near(gap.first, 1.0) && near(gap.last + 1, 1.5))
        val lead = doc.stretchAround(0)
        assertTrue("$lead", lead.first == 0L && near(lead.last + 1, 0.5))
    }
}
