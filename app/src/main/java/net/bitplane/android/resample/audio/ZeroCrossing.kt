package net.bitplane.android.resample.audio

import kotlin.math.abs

/** At or beyond this, a sample is at full scale: clipped, or about to be when saved. */
const val CLIP_LEVEL = 0.9999f

/**
 * The edit point nearest [frame], within [radius] frames, where the audio crosses zero: between a
 * frame and the next, the channels' sum changes sign, or is zero. An edit there joins near-zero
 * values, so it doesn't step. The ends stay put, and so does [frame] if nothing's near enough.
 *
 * In stereo the sum is a compromise: the channels rarely cross at the same moment.
 */
fun Samples.zeroCrossingNear(frame: Long, radius: Int): Long {
    if (frame <= 0 || frame >= frames || radius <= 0) return frame
    // Frames frame - radius - 1 to frame + radius: either side of edit points frame ± radius.
    val first = frame - radius - 1
    val count = 2 * radius + 2
    val buf = FloatArray(count * channels)
    read(first, count, buf)
    val mix = FloatArray(count) { i ->
        var s = 0f
        for (c in 0 until channels) s += buf[i * channels + c]
        s
    }
    for (d in 0..radius) {
        for (point in if (d == 0) longArrayOf(frame) else longArrayOf(frame - d, frame + d)) {
            if (point <= 0 || point >= frames) continue
            // The edit point is between frames point - 1 and point.
            val i = (point - first).toInt()
            val before = mix[i - 1]
            val after = mix[i]
            if (before == 0f || after == 0f || (before < 0) != (after < 0)) return point
        }
    }
    return frame
}

/** Whether [v] is at full scale. */
fun clipped(v: Float) = abs(v) >= CLIP_LEVEL
