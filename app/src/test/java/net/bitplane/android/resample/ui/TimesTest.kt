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
}
