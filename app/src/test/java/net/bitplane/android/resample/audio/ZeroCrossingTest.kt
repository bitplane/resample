package net.bitplane.android.resample.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class ZeroCrossingTest {
    /** 100 Hz at 48 kHz: crossings every 240 frames, at 0, 240, 480... */
    private fun sine(frames: Int, channels: Int = 1, phase: Double = 0.0) = ArraySamples(
        channels,
        FloatArray(frames * channels) { i -> (0.5 * sin(2 * PI * 100 * (i / channels) / 48000 + phase)).toFloat() },
    )

    @Test fun movesToTheNearestCrossing() {
        val s = sine(4800)
        // Just past the crossing at 1200 (give or take a frame: the sample there is all but zero).
        near(1200, s.zeroCrossingNear(1230, 1200))
        // Nearer 1440 than 1200.
        near(1440, s.zeroCrossingNear(1400, 1200))
    }

    @Test fun landsBetweenSamplesOfOppositeSign() {
        // A quarter-sample phase shift: no sample is exactly zero.
        val s = sine(4800, phase = 2 * PI * 100 / 48000 / 4)
        val p = s.zeroCrossingNear(1290, 1200)
        val buf = FloatArray(2)
        s.read(p - 1, 2, buf)
        assertTrue("${buf.toList()}", buf[0] == 0f || buf[1] == 0f || (buf[0] < 0) != (buf[1] < 0))
        assertTrue(p in 1195L..1205L)
    }

    @Test fun staysPutWhenNothingIsNear() {
        // A constant: no crossings at all.
        val dc = ArraySamples(1, FloatArray(4800) { 0.3f })
        assertEquals(1000L, dc.zeroCrossingNear(1000, 200))
        // A crossing exists, but further than the radius.
        assertEquals(1350L, sine(4800).zeroCrossingNear(1350, 50))
    }

    @Test fun theEndsDontMove() {
        val s = sine(4800, phase = 1.0)
        assertEquals(0L, s.zeroCrossingNear(0, 1200))
        assertEquals(4800L, s.zeroCrossingNear(4800, 1200))
    }

    @Test fun stereoUsesTheSum() {
        // Left and right opposite: the sum is silent, so anywhere will do and nothing moves.
        val frames = 4800
        val data = FloatArray(frames * 2) { i ->
            val v = (0.5 * sin(2 * PI * 100 * (i / 2) / 48000 + 1.0)).toFloat()
            if (i % 2 == 0) v else -v
        }
        assertEquals(1350L, ArraySamples(2, data).zeroCrossingNear(1350, 1200))
        // In phase: the same crossings as mono.
        near(1200, sine(frames, channels = 2).zeroCrossingNear(1230, 1200))
    }

    private fun near(expected: Long, actual: Long) = assertTrue("$actual, not $expected", kotlin.math.abs(actual - expected) <= 1)

    @Test fun fullScaleIsClipped() {
        assertTrue(clipped(1f))
        assertTrue(clipped(-1.2f))
        assertFalse(clipped(0.99f))
    }
}
