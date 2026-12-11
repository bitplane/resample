package net.bitplane.android.resample.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TimesTest {
    @Test fun formats() {
        assertEquals("0:00.000", Times.format(0.0))
        assertEquals("1:02.346", Times.format(62.3456))
        assertEquals("1:01:02.5", Times.format(3662.5, 1))
        assertEquals("0:59", Times.format(59.4, 0))
        assertEquals("1:00.0", Times.format(59.99, 1))
    }

    @Test fun parses() {
        assertEquals(62.5, Times.parse("62.5")!!, 1e-9)
        assertEquals(62.5, Times.parse("1:02.5")!!, 1e-9)
        assertEquals(62.5, Times.parse(" 1:02,5 ")!!, 1e-9)
        assertEquals(3662.0, Times.parse("1:01:02")!!, 1e-9)
        assertNull(Times.parse("1:75"))
        assertNull(Times.parse("1.5:00"))
        assertNull(Times.parse("abc"))
        assertNull(Times.parse("1::2"))
    }

    @Test fun rulerSteps() {
        assertEquals(0.5, Times.step(0.3), 0.0)
        assertEquals(15.0, Times.step(11.0), 0.0)
        assertEquals(7200.0, Times.step(4000.0), 0.0)
        assertEquals(1, Times.decimals(0.5))
        assertEquals(2, Times.decimals(0.05))
        assertEquals(3, Times.decimals(0.001))
        assertEquals(0, Times.decimals(15.0))
    }

    @Test fun roughTimesAreRoundedForReading() {
        assertEquals("5 s", Times.roughly(0.2))
        assertEquals("20 s", Times.roughly(17.0))
        assertEquals("55 s", Times.roughly(59.0))
        assertEquals("1 min", Times.roughly(61.0))
        assertEquals("3 min", Times.roughly(170.0))
        assertEquals("1 h", Times.roughly(3600.0))
        assertEquals("1 h 5 min", Times.roughly(3900.0))
    }

    @Test fun timeLeftComesFromThePaceSoFar() {
        var now = 1L
        val pace = Pace { now }
        assertEquals(null, pace.secondsLeft(0.1f))
        now += 500_000_000L
        // Too soon to tell.
        assertEquals(null, pace.secondsLeft(0.15f))
        now += 1_500_000_000L
        // 0.2 in two seconds: 0.7 left takes seven.
        assertEquals(7.0, pace.secondsLeft(0.3f)!!, 1e-3)
    }
}
