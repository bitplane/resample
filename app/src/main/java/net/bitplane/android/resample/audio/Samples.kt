package net.bitplane.android.resample.audio

/** Float audio, interleaved, read by frame (one sample per channel). */
interface Samples {
    val channels: Int
    val frames: Long

    /**
     * Reads [count] frames from [start] into [out], interleaved, beginning at [offset]. Frames
     * outside 0 until [frames] read as silence.
     */
    fun read(start: Long, count: Int, out: FloatArray, offset: Int = 0)
}

/**
 * Samples that can be read from anywhere at no extra cost, and read the same however they're read:
 * in any order, in any sized pieces, by independent copies. So they can be rendered in pieces, in
 * parallel. Anything else is read from the start, in order, as it keeps state.
 */
interface RandomAccess

/** Samples made from others, which can be read from anywhere if all of those can. */
interface Wraps {
    val inputs: List<Samples>
}

/** Whether [s] can be read from anywhere: see [RandomAccess]. */
fun readsAnywhere(s: Samples): Boolean = s is RandomAccess || (s is Wraps && s.inputs.all(::readsAnywhere))

/** Samples held in memory. For tests, and for short things like the clipboard. */
class ArraySamples(override val channels: Int, private val data: FloatArray) : Samples, RandomAccess {
    override val frames = (data.size / channels).toLong()

    override fun read(start: Long, count: Int, out: FloatArray, offset: Int) =
        readClipped(start, count, out, offset) { from, n, at ->
            data.copyInto(out, at, (from * channels).toInt(), ((from + n) * channels).toInt())
        }
}

/**
 * Does the bounds handling for [Samples.read]: zero-fills the parts of the request outside the
 * samples, and calls [copy] with (first frame, frame count, index in out) for the part inside.
 */
inline fun Samples.readClipped(
    start: Long, count: Int, out: FloatArray, offset: Int,
    copy: (from: Long, n: Int, at: Int) -> Unit,
) {
    val lead = (-start).coerceIn(0, count.toLong()).toInt()
    val from = start + lead
    val n = (minOf(start + count, frames) - from).coerceAtLeast(0).toInt()
    out.fill(0f, offset, offset + lead * channels)
    if (n > 0) copy(from, n, offset + lead * channels)
    out.fill(0f, offset + (lead + n) * channels, offset + count * channels)
}
