package net.bitplane.android.resample.render

import net.bitplane.android.resample.audio.ArraySamples
import net.bitplane.android.resample.audio.RandomAccess
import net.bitplane.android.resample.audio.Samples
import net.bitplane.android.resample.audio.readClipped
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

class RenderTest {
    @get:Rule val tmp = TemporaryFolder()

    private val rate = 48000
    private val chunk = Policy.CHUNK

    private fun noise(frames: Int, channels: Int, seed: Int = 1): FloatArray {
        val r = Random(seed)
        return FloatArray(frames * channels) { r.nextFloat() * 2 - 1 }
    }

    /** Doubles its input, from anywhere; sleeps [nanosPerFrame] a frame, to be slow. */
    private class Doubled(private val input: Samples, private val nanosPerFrame: Long = 0) : Samples, RandomAccess {
        override val channels = input.channels
        override val frames = input.frames
        override fun read(start: Long, count: Int, out: FloatArray, offset: Int) = readClipped(start, count, out, offset) { from, n, at ->
            input.read(from, n, out, at)
            for (i in 0 until n * channels) out[at + i] *= 2
            if (nanosPerFrame > 0) Thread.sleep(nanosPerFrame * n / 1_000_000)
        }
    }

    /** A running sum: has state, so only reads from the start. Counts how often it starts again. */
    private class Summed(private val input: Samples, private val starts: AtomicInteger, private val nanosPerFrame: Long = 0) : Samples {
        override val channels = input.channels
        override val frames = input.frames
        private var at = 0L
        private var sum = 0.0
        private var started = false
        private val buf = FloatArray(Policy.CHUNK * input.channels)

        override fun read(start: Long, count: Int, out: FloatArray, offset: Int) = readClipped(start, count, out, offset) { from, n, o ->
            if (!started || from < at) {
                starts.incrementAndGet()
                started = true
                at = 0
                sum = 0.0
            }
            while (at < from) {
                val m = minOf(from - at, Policy.CHUNK.toLong()).toInt()
                input.read(at, m, buf)
                for (i in 0 until m * channels) sum += buf[i]
                at += m
            }
            input.read(from, n, out, o)
            for (i in 0 until n * channels) {
                sum += out[o + i]
                out[o + i] = sum.toFloat()
            }
            at = from + n
            if (nanosPerFrame > 0) Thread.sleep(nanosPerFrame * n / 1_000_000)
        }
    }

    private fun Samples.all() = FloatArray((frames * channels).toInt()).also { read(0, frames.toInt(), it) }

    @Test fun renderingInParallelGivesWhatReadingDirectlyGives() {
        val input = ArraySamples(2, noise(chunk * 9 + 123, 2))
        val made = AtomicInteger()
        val want = Doubled(input).all()
        Render("t", rate, Speeds()) { made.incrementAndGet(); Doubled(input) }.use { r ->
            assertTrue(r.anywhere)
            r.whole = true
            assertArrayEquals(want, r.all(), 0f)
            assertTrue(r.complete)
        }
        // Each worker gets its own output, whichever ran.
        assertTrue(made.get() in 1..Policy.workers)
    }

    @Test fun outputWithStateIsOneStreamFromTheStart() {
        val input = ArraySamples(1, noise(chunk * 5 + 7, 1))
        val starts = AtomicInteger()
        val want = Summed(input, AtomicInteger()).all()
        Render("t", rate, Speeds()) { Summed(input, starts) }.use { r ->
            assertFalse(r.anywhere)
            r.whole = true
            assertArrayEquals(want, r.all(), 1e-4f)
        }
        assertEquals(1, starts.get())
    }

    @Test fun whatDoesNotFitInMemoryIsKeptInStorage() {
        val input = ArraySamples(2, noise(chunk * 6, 2))
        val spill = tmp.newFolder()
        Render("t", rate, Speeds(), spill = spill, memoryLimit = chunk * 2 * 4 * 2L) { Doubled(input) }.use { r ->
            r.whole = true
            assertArrayEquals(Doubled(input).all(), r.all(), 0f)
            assertEquals(1, spill.listFiles()!!.size)
            r.close()
            assertEquals(0, spill.listFiles()!!.size)
        }
    }

    @Test fun aFastRenderOfChangingSettingsStaysJustAheadOfThePlayer() {
        val input = ArraySamples(1, noise(rate * 20, 1))
        val owner = Any()
        Render("t", rate, Speeds(), live = true) { Doubled(input) }.use { r ->
            r.follow(0, input.frames, 0, owner)
            waitFor { r.ready(0, chunk) }
            Thread.sleep(200)
            // A quarter of a second ahead, give or take a chunk; not the whole 20 seconds.
            assertTrue("${r.ahead(0, input.frames)}", r.ahead(0, input.frames) <= Policy.LEAD * rate + 2 * chunk)
            r.follow(rate * 10L, input.frames, 0, owner)
            waitFor { r.ready(rate * 10L, chunk) }
        }
    }

    @Test fun aChangeOfSettingsIsPlayedOverWhenFastAndWaitedForWhenSlow() {
        val input = ArraySamples(1, noise(chunk * 4, 1))
        var version = 0
        val owner = Any()
        Render("fast", rate, Speeds(), live = true, version = { version }) { Doubled(input) }.use { r ->
            r.whole = true
            waitFor { r.complete }
            r.follow(0, input.frames, 0, owner)
            version++
            // Out of date, but fast: still playable while it's redone.
            assertTrue(r.ready(0, chunk) || r.complete)
            waitFor { r.complete }
        }
        // A million frames a second, a chunk taking about 40 ms: about a fifth of real time.
        val slowRate = 1_000_000
        version = 0
        Render("slow", slowRate, Speeds(), live = true, version = { version }) { Doubled(input, nanosPerFrame = 5_000) }.use { r ->
            r.follow(0, input.frames, 0, owner)
            waitFor { r.ready(0, chunk) }
            assertFalse(r.fast)
            version++
            assertFalse("out of date and slow: not played", r.ready(0, chunk) && !r.complete)
        }
    }

    @Test fun aSlowRenderStartsPlayingOnlyWhenItWontRunDry() {
        val slowRate = 1_000_000
        val input = ArraySamples(1, noise(chunk * 8, 1))
        val owner = Any()
        val speeds = Speeds().apply { record("slow", 0.5) }
        Render("slow", slowRate, speeds, live = true) { Summed(input, AtomicInteger(), nanosPerFrame = 2_000) }.use { r ->
            val p = Playable(r.now, listOf(r))
            p.follow(0, input.frames, 0)
            assertTrue(r.speedKnown)
            assertFalse(p.canStart(0, input.frames))
            // Half real time: about half has to be there first, with the allowance.
            val needed = r.needed(0, input.frames)
            assertTrue("$needed", needed > input.frames / 2)
            waitFor { p.canStart(0, input.frames) }
            assertTrue(r.ahead(0, input.frames) >= needed)
        }
    }

    @Test fun aStreamStartsAgainWhenPlayingStartsOnSomethingOutOfDate() {
        val input = ArraySamples(1, noise(chunk * 4, 1))
        val starts = AtomicInteger()
        var version = 0
        Render("t", rate, Speeds(), live = true, version = { version }) { Summed(input, starts) }.use { r ->
            r.whole = true
            waitFor { r.complete }
            r.whole = false
            version++
            r.follow(0, input.frames, 0, Any())
            waitFor { starts.get() >= 2 && r.ready(0, chunk) }
            Thread.sleep(100)
            assertEquals(2, starts.get())
        }
    }

    @Test fun applyTakesWhatPreviewMade() {
        val input = ArraySamples(1, noise(chunk * 6, 1))
        val made = AtomicInteger()
        Render("t", rate, Speeds(), live = true) { Doubled(input) }.use { preview ->
            preview.whole = true
            waitFor { preview.complete }
            Render("t", rate, Speeds()) { made.incrementAndGet(); Doubled(input, nanosPerFrame = 1_000_000) }.use { apply ->
                apply.adopt(preview)
                assertTrue(apply.complete)
                val t0 = System.nanoTime()
                assertArrayEquals(Doubled(input).all(), apply.all(), 0f)
                assertTrue((System.nanoTime() - t0) < 1_000_000_000L)
            }
        }
        // Only the one made to find its length and channels.
        assertEquals(1, made.get())
    }

    @Test fun closingEndsAWaitingRead() {
        val input = ArraySamples(1, noise(chunk * 4, 1))
        val r = Render("t", rate, Speeds()) { Doubled(input, nanosPerFrame = 1_000_000) }
        val t = Thread { Thread.sleep(100); r.close() }.apply { start() }
        val t0 = System.nanoTime()
        val out = r.all()
        t.join()
        // Ended within a chunk's work, not the whole input's.
        assertTrue((System.nanoTime() - t0) / 1e9 < 2)
        assertNotNull(out)
    }

    @Test fun speedIsRememberedPerKey() {
        val speeds = Speeds()
        val input = ArraySamples(1, noise(chunk * 3, 1))
        Render("k", rate, speeds) { Doubled(input) }.use { r ->
            r.whole = true
            waitFor { r.complete }
        }
        assertNotNull(speeds.get("k"))
        assertTrue(speeds.get("k")!! > 1)
    }

    @Test fun startingNeedsEnoughThatRenderingKeepsUp() {
        assertEquals(chunk.toLong(), Policy.needed(rate * 60L, 2.0))
        assertEquals(1000L, Policy.needed(1000, 2.0))
        assertEquals(rate * 60L, Policy.needed(rate * 60L, 0.0))
        // At half real time with the allowance, 60% of the minute has to be ready, and a chunk.
        assertEquals((rate * 60 * 0.6).toLong() + chunk, Policy.needed(rate * 60L, 0.5))
    }

    private fun waitFor(seconds: Double = 10.0, check: () -> Boolean) {
        val end = System.nanoTime() + (seconds * 1e9).toLong()
        while (!check()) {
            assertTrue("timed out", System.nanoTime() < end)
            Thread.sleep(5)
        }
    }
}
