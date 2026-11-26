package net.bitplane.android.resample.io

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SoundTriggerTest {
    /** Feeds [blocks] (each a level for 10 frames, mono) and returns what got written. */
    private fun run(t: SoundTrigger, blocks: List<Float>): List<Float> {
        val out = ArrayList<Float>()
        for (level in blocks) t.take(FloatArray(10) { level }, 10) { d, n -> for (i in 0 until n) out += d[i] }
        return out
    }

    @Test fun waitsKeepsTheLeadInAndPausesAfterQuiet() {
        val t = SoundTrigger(1, preroll = 20).apply {
            enabled = true
            threshold = 0.1f
            hang = 30
            start()
        }
        // Quiet (with a little level to tell blocks apart), then sound, then a long quiet.
        val written = run(t, listOf(0.01f, 0.02f, 0.03f, 0.04f, 0.5f, 0.5f, 0.05f, 0.05f, 0.05f, 0.05f, 0.06f, 0.07f))
        // The 20 frames before the sound, the sound, then quiet up to the hang time and one block over.
        val want = List(10) { 0.03f } + List(10) { 0.04f } + List(20) { 0.5f } + List(40) { 0.05f }
        assertEquals(want, written)
        assertTrue(t.waiting)
    }

    @Test fun offPassesEverything() {
        val t = SoundTrigger(1, preroll = 20).apply { start() }
        assertEquals(30, run(t, listOf(0f, 0f, 0.5f)).size)
        assertFalse(t.waiting)
    }

    @Test fun switchedOnMidwayCarriesOnUntilAQuietStretch() {
        val t = SoundTrigger(1, preroll = 20).apply {
            threshold = 0.1f
            hang = 15
            start()
        }
        run(t, listOf(0.5f))
        t.enabled = true
        assertFalse(t.waiting)
        run(t, listOf(0.01f, 0.01f))
        assertTrue(t.waiting)
    }
}
