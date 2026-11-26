package net.bitplane.android.resample.io

/**
 * Sound-activated recording: passes audio on only while there's sound. While waiting, it keeps the
 * last [preroll] frames, so when a sound starts its beginning (and a breath before) goes in too;
 * after [hang] frames of quiet it goes back to waiting. Quiet is anything with no sample at or
 * above [threshold].
 */
class SoundTrigger(private val channels: Int, preroll: Int) {
    @Volatile var threshold = 0.01f
    @Volatile var hang = 96000L
    @Volatile var enabled = false
        set(v) {
            // Switched on part way through: carry on recording until the next quiet stretch.
            if (v && !field) quiet = 0
            field = v
            if (!v) waiting = false
        }

    /** Whether it's waiting for sound. */
    @Volatile var waiting = false
        private set

    private val ring = FloatArray(preroll * channels)
    private val ringFrames = preroll
    private var ringStart = 0
    private var ringCount = 0
    private var quiet = 0L

    /** Starts a recording: waiting, if enabled. */
    fun start() {
        waiting = enabled
        ringCount = 0
        quiet = 0
    }

    /** Takes [frames] of [data]; calls [write] with whatever should be kept, in order. */
    fun take(data: FloatArray, frames: Int, write: (FloatArray, Int) -> Unit) {
        if (!enabled) return write(data, frames)
        var loud = false
        for (i in 0 until frames * channels) if (data[i] >= threshold || -data[i] >= threshold) {
            loud = true
            break
        }
        quiet = if (loud) 0 else quiet + frames
        if (waiting) {
            if (loud) {
                flushRing(write)
                write(data, frames)
                waiting = false
            } else {
                remember(data, frames)
            }
        } else {
            write(data, frames)
            if (quiet > hang) {
                waiting = true
                ringCount = 0
            }
        }
    }

    private fun remember(data: FloatArray, frames: Int) {
        for (f in 0 until frames) {
            val slot = (ringStart + ringCount) % ringFrames
            data.copyInto(ring, slot * channels, f * channels, (f + 1) * channels)
            if (ringCount < ringFrames) ringCount++ else ringStart = (ringStart + 1) % ringFrames
        }
    }

    private fun flushRing(write: (FloatArray, Int) -> Unit) {
        if (ringCount == 0) return
        val out = FloatArray(ringCount * channels)
        for (f in 0 until ringCount) {
            val slot = (ringStart + f) % ringFrames
            ring.copyInto(out, f * channels, slot * channels, (slot + 1) * channels)
        }
        write(out, ringCount)
        ringCount = 0
        ringStart = 0
    }
}
