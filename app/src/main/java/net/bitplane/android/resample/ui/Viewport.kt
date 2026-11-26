package net.bitplane.android.resample.ui

import kotlin.math.max

/**
 * The part of the document the waveform shows: frame [start] at the left edge, [perPixel] frames
 * per pixel, across [width] pixels, of a document [total] frames long. Always clamped, so the view
 * never leaves the audio and never zooms out past the whole of it.
 */
data class Viewport(
    val start: Double = 0.0,
    val perPixel: Double = 1.0,
    val width: Int = 0,
    val total: Long = 0,
) {
    val end get() = start + width * perPixel

    /** Frames per pixel with the whole document in view. */
    val fitPerPixel get() = max(MIN_PER_PIXEL, total.toDouble() / max(width, 1))

    fun frameAt(x: Float) = start + x * perPixel
    fun xOf(frame: Double) = ((frame - start) / perPixel).toFloat()
    fun xOf(frame: Long) = xOf(frame.toDouble())

    fun clamped(): Viewport {
        val p = perPixel.coerceIn(MIN_PER_PIXEL, fitPerPixel)
        val s = start.coerceIn(0.0, max(0.0, total - width * p))
        return if (p == perPixel && s == start) this else copy(start = s, perPixel = p)
    }

    /** Zoomed in by [factor] (below 1 zooms out), keeping the frame under [focusX] where it is. */
    fun zoomed(factor: Double, focusX: Float): Viewport {
        val p = (perPixel / factor).coerceIn(MIN_PER_PIXEL, fitPerPixel)
        return copy(start = frameAt(focusX) - focusX * p, perPixel = p).clamped()
    }

    /** Moved right by [dx] pixels' worth of audio. */
    fun scrolled(dx: Float) = copy(start = start + dx * perPixel).clamped()

    fun fit() = copy(start = 0.0, perPixel = fitPerPixel).clamped()

    /** Zoomed to show frames [a, b) with a little room either side. */
    fun showing(a: Long, b: Long): Viewport {
        if (b <= a || width == 0) return this
        val p = (b - a).toDouble() / (width * 0.9)
        return copy(start = (a + b) / 2.0 - width * p / 2, perPixel = p).clamped()
    }

    /** Scrolled, if needed, so [frame] is in view: by whole pages, as when following playback. */
    fun following(frame: Long): Viewport = when {
        frame < start -> copy(start = frame.toDouble()).clamped()
        frame >= end -> copy(start = frame.toDouble()).clamped()
        else -> this
    }

    /** Fitted to a new size or length. Stays fitted if it was, else keeps its start and zoom. */
    fun resized(width: Int, total: Long): Viewport {
        val wasFit = this.width == 0 || this.total == 0L || perPixel >= fitPerPixel
        val next = copy(width = width, total = total)
        return if (wasFit) next.fit() else next.clamped()
    }

    companion object {
        /** The closest zoom: 32 pixels per frame. */
        const val MIN_PER_PIXEL = 1.0 / 32
    }
}
