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

    // These check the pieces exactly: hard joins. Crossfades have their own tests.
    @org.junit.Before fun hardJoins() {
        Document.crossfadeSeconds = 0.0
    }

    @org.junit.After fun defaultJoins() {
        Document.crossfadeSeconds = 0.01
    }

    private fun source(data: FloatArray, channels: Int = 1, rate: Int = 48000): Source =
        Store(tmp.root).writer(channels, rate, Encoding.F32).apply { write(data, data.size / channels) }.finish()

    private fun Document.all() = FloatArray((frames * channels).toInt()).also { read(0, frames.toInt(), it) }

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
            val step = 1 / 32767f + 1e-6f
            assertTrue(m.min <= slice.min() && slice.min() - m.min <= step)
            assertTrue(m.max >= slice.max() && m.max - slice.max() <= step)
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

    @Test fun editsRearrangePieces() {
        val s = source(FloatArray(10) { it.toFloat() })
        val doc = Document.of(s)
        assertArrayEquals(floatArrayOf(0f, 1f, 2f, 7f, 8f, 9f), doc.delete(3, 7).all(), 0f)
        assertArrayEquals(floatArrayOf(3f, 4f), doc.crop(3, 5).all(), 0f)
        val clip = doc.crop(8, 10).pieces
        assertArrayEquals(floatArrayOf(0f, 8f, 9f, 1f), doc.crop(0, 2).insert(1, clip).all(), 0f)
        assertArrayEquals(floatArrayOf(0f, 8f, 9f, 3f), doc.crop(0, 4).replace(1, 3, clip).all(), 0f)
        // Silence is a piece with no source.
        val quiet = doc.crop(0, 2).insert(1, listOf(Piece.silence(3)))
        assertArrayEquals(floatArrayOf(0f, 0f, 0f, 0f, 1f), quiet.all(), 0f)
        val m = MinMax().also { quiet.minMax(0, 1, 4, it) }
        assertEquals(0f to 0f, m.min to m.max)
    }

    @Test fun piecesThatJoinUpAreJoined() {
        val s = source(FloatArray(10))
        val doc = Document.of(s)
        val cutAndPutBack = doc.delete(3, 7).insert(3, doc.slice(3, 7))
        assertEquals(1, cutAndPutBack.pieces.size)
        assertEquals(1, Document(48000, 1, listOf(Piece.silence(2), Piece.silence(3))).pieces.size)
        assertEquals(0, doc.delete(0, 10).pieces.size)
    }

    @Test fun joinsBlendInsteadOfStepping() {
        Document.crossfadeSeconds = 0.01 // 480 frames at 48 kHz: 240 either side.
        val a = source(FloatArray(10000) { 0.5f })
        val b = source(FloatArray(10000) { -0.5f })
        // Half of a then half of b: a join from 0.5 to -0.5 at frame 5000.
        val doc = Document(48000, 1, listOf(Piece(a, 0, 5000), Piece(b, 5000, 5000)))
        val x = doc.all()
        assertEquals(10000, x.size)
        // Untouched outside the window.
        assertEquals(0.5f, x[4759], 0f)
        assertEquals(-0.5f, x[5240], 0f)
        // Through it, a smooth fall with no step bigger than a small fraction of the jump.
        val steps = (4760..5240).map { abs(x[it] - x[it - 1]) }
        assertTrue("largest step ${steps.max()}", steps.max() < 0.01f)
        assertEquals(0f, x[5000], 0.01f)
        // Reading in odd pieces gives the same.
        val part = FloatArray(37)
        doc.read(4990, 37, part)
        for (i in 0 until 37) assertEquals(x[4990 + i], part[i], 0f)
    }

    @Test fun contiguousAudioIsUntouchedAndEffectJoinsStayHard() {
        Document.crossfadeSeconds = 0.01
        val s = source(FloatArray(10000) { it / 10000f })
        // Cut and put back: one piece again, nothing to blend.
        val doc = Document.of(s)
        val back = doc.delete(3000, 4000).insert(3000, doc.slice(3000, 4000))
        assertArrayEquals(doc.all(), back.all(), 0f)
        // Next to an effect's output, the join stays as it is.
        val fx = Store(tmp.root).writer(1, 48000, Encoding.F32, effect = true).apply { write(FloatArray(1000) { -1f }, 1000) }.finish()
        val withFx = Document(48000, 1, listOf(Piece(s, 0, 5000), Piece(fx, 0, 1000)))
        val x = withFx.all()
        assertEquals(4999 / 10000f, x[4999], 0f)
        assertEquals(-1f, x[5000], 0f)
    }

    @Test fun aJoinIntoSilenceFadesOut() {
        Document.crossfadeSeconds = 0.01
        val s = source(FloatArray(10000) { 0.8f })
        val doc = Document(48000, 1, listOf(Piece(s, 0, 5000), Piece.silence(5000)))
        val x = doc.all()
        assertEquals(0.8f, x[4700], 0f)
        assertEquals(0.4f, x[5000], 0.02f)
        assertEquals(0f, x[5300], 0f)
    }
}
