package net.bitplane.android.resample.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ViewportTest {
    private val fit = Viewport().resized(1000, 48_000)

    @Test fun startsFitted() {
        assertEquals(0.0, fit.start, 0.0)
        assertEquals(48.0, fit.perPixel, 1e-9)
    }

    @Test fun zoomKeepsTheFrameUnderTheFingers() {
        val z = fit.zoomed(4.0, 600f)
        assertEquals(fit.frameAt(600f), z.frameAt(600f), 1e-6)
        assertEquals(12.0, z.perPixel, 1e-9)
    }

    @Test fun cantZoomOutPastTheWholeOrInPastTheLimit() {
        assertEquals(fit, fit.zoomed(0.1, 500f))
        assertEquals(Viewport.MIN_PER_PIXEL, fit.zoomed(1e9, 500f).perPixel, 0.0)
    }

    @Test fun scrollingStopsAtTheEnds() {
        val z = fit.zoomed(10.0, 0f)
        assertEquals(0.0, z.scrolled(-1e6f).start, 0.0)
        assertEquals(48_000.0, z.scrolled(1e6f).end, 1e-6)
    }

    @Test fun resizingKeepsAFittedViewFitted() {
        assertEquals(96.0, fit.resized(500, 48_000).perPixel, 1e-9)
        val z = fit.zoomed(10.0, 0f).resized(500, 48_000)
        assertEquals(4.8, z.perPixel, 1e-9)
    }

    @Test fun followingTurnsPages() {
        val z = fit.zoomed(10.0, 0f) // 0 until 4800
        assertEquals(z, z.following(100))
        assertEquals(5000.0, z.following(5000).start, 0.0)
    }
}
