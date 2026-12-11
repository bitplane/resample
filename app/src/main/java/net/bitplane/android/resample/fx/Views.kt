package net.bitplane.android.resample.fx

import net.bitplane.android.resample.audio.Document
import net.bitplane.android.resample.audio.MinMax
import net.bitplane.android.resample.audio.Samples
import net.bitplane.android.resample.audio.Wraps
import net.bitplane.android.resample.audio.readClipped

/** Frames [a, b) of a document, as samples of their own. Reads past the end are silence. */
class Range(val doc: Document, val a: Long, val b: Long) : Samples, RandomAccess {
    override val channels = doc.channels
    override val frames = b - a

    override fun read(start: Long, count: Int, out: FloatArray, offset: Int) =
        readClipped(start, count, out, offset) { from, n, at -> doc.read(a + from, n, out, at) }

    /** The largest magnitude in [channel], or in all channels if null. Quick: from the peaks. */
    fun peak(channel: Int? = null): Float {
        val m = MinMax()
        for (c in (channel?.let { listOf(it) } ?: (0 until channels))) doc.minMax(c, a, b, m)
        return if (m.isEmpty) 0f else maxOf(-m.min, m.max)
    }
}

/** Frames [a, b) of any samples, such as the mix, as samples of their own. */
class Cropped(private val input: Samples, private val a: Long, private val b: Long) : Samples, Wraps {
    override val channels = input.channels
    override val inputs get() = listOf(input)
    override val frames = b - a

    override fun read(start: Long, count: Int, out: FloatArray, offset: Int) =
        readClipped(start, count, out, offset) { from, n, at -> input.read(a + from, n, out, at) }
}

/** No audio, [channels] wide: the input to generators. */
class Empty(override val channels: Int) : Samples, RandomAccess {
    override val frames = 0L
    override fun read(start: Long, count: Int, out: FloatArray, offset: Int) = out.fill(0f, offset, offset + count * channels)
}

/** See [net.bitplane.android.resample.audio.RandomAccess]. */
typealias RandomAccess = net.bitplane.android.resample.audio.RandomAccess

/**
 * [input], changed sample by sample by [change], which is given the frames read, interleaved,
 * and the position of the first. For gain, fades and the like: any part can be read directly.
 */
class Mapped(
    private val input: Samples,
    override val frames: Long = input.frames,
    override val channels: Int = input.channels,
    private val change: (buffer: FloatArray, offset: Int, start: Long, count: Int) -> Unit,
) : Samples, Wraps {
    override val inputs get() = listOf(input)
    override fun read(start: Long, count: Int, out: FloatArray, offset: Int) =
        readClipped(start, count, out, offset) { from, n, at ->
            input.read(from, n, out, at)
            change(out, at, from, n)
        }
}

/** Something that turns blocks of input into blocks of output, keeping state between them. */
fun interface Block {
    /** Processes [count] interleaved frames of [input] into [output]. */
    fun process(input: FloatArray, output: FloatArray, count: Int)
}

/**
 * Output from a [Block] with state: echo, reverb, filters, coloured noise. Processes from the
 * start; reading on from where the last read ended is cheap, jumping back starts again from the
 * beginning. Input past its end reads as silence, which is what lets tails ring on.
 *
 * A block that looks ahead (a limiter, noise reduction) delays its output by [latency] frames;
 * that much is run through first and thrown away, so output lines up with input.
 */
class Streamed(
    private val input: Samples,
    override val frames: Long,
    private val latency: Int = 0,
    override val channels: Int = input.channels,
    private val start: () -> Block,
) : Samples {
    private val inChannels = input.channels
    private var block = start()
    /** Next output frame, and the input frame it needs. */
    private var at = 0L
    private var inAt = 0L
    private var inBuf = FloatArray(CHUNK * inChannels)
    private var outBuf = FloatArray(CHUNK * channels)

    init {
        prime()
    }

    private fun prime() {
        var left = latency
        while (left > 0) {
            val m = minOf(left, CHUNK)
            step(m)
            left -= m
        }
        at = 0
    }

    override fun read(start: Long, count: Int, out: FloatArray, offset: Int) =
        readClipped(start, count, out, offset) { from, n, o ->
            synchronized(this) {
                if (from < at) {
                    block = this.start()
                    at = 0
                    inAt = 0
                    prime()
                }
                // Run through anything skipped.
                while (at < from) step(minOf(from - at, CHUNK.toLong()).toInt())
                var done = 0
                while (done < n) {
                    val m = minOf(n - done, CHUNK)
                    step(m)
                    outBuf.copyInto(out, o + done * channels, 0, m * channels)
                    done += m
                }
            }
        }

    private fun step(n: Int) {
        input.read(inAt, n, inBuf)
        block.process(inBuf, outBuf, n)
        inAt += n
        at += n
    }

    private companion object {
        const val CHUNK = 4096
    }
}

/** [input] backwards. */
class Reversed(private val input: Samples) : Samples, Wraps {
    override val channels = input.channels
    override val inputs get() = listOf(input)
    override val frames = input.frames

    override fun read(start: Long, count: Int, out: FloatArray, offset: Int) =
        readClipped(start, count, out, offset) { from, n, at ->
            input.read(frames - from - n, n, out, at)
            // Swap frames end for end.
            var i = 0
            var j = n - 1
            while (i < j) {
                for (c in 0 until channels) {
                    val x = at + i * channels + c
                    val y = at + j * channels + c
                    val t = out[x]
                    out[x] = out[y]
                    out[y] = t
                }
                i++
                j--
            }
        }
}

/**
 * [wet], with the document's own audio added from [length] on: a tail ringing on over what
 * follows the selection, rather than replacing it.
 */
class TailMix(private val wet: Samples, private val doc: Document, private val a: Long, private val length: Long) : Samples, Wraps {
    override val channels = wet.channels
    override val inputs get() = listOf(wet)
    override val frames = wet.frames
    private var dry = FloatArray(0)

    override fun read(start: Long, count: Int, out: FloatArray, offset: Int) {
        wet.read(start, count, out, offset)
        val from = maxOf(start, length)
        val end = start + count
        if (from >= end) return
        val n = (end - from).toInt()
        if (dry.size < n * channels) dry = FloatArray(n * channels)
        doc.read(a + from, n, dry)
        val o = offset + ((from - start) * channels).toInt()
        for (i in 0 until n * channels) out[o + i] += dry[i]
    }
}

/**
 * Plays [wet] or [dry] as [useDry] says, switchable while playing: the A/B button. Both are read
 * every time, so a stateful effect doesn't fall behind while not being heard.
 */
class Switch(private val wet: Samples, private val dry: Samples) : Samples, Wraps {
    override val channels = wet.channels
    override val inputs get() = listOf(wet, dry)
    override val frames = wet.frames
    @Volatile var useDry = false
    private var scratch = FloatArray(0)

    override fun read(start: Long, count: Int, out: FloatArray, offset: Int) {
        wet.read(start, count, out, offset)
        if (!useDry || dry.channels != channels) return
        if (scratch.size < count * channels) scratch = FloatArray(count * channels)
        dry.read(start, count, scratch)
        scratch.copyInto(out, offset, 0, count * channels)
    }
}

/** [a] and [b] added together: generated audio mixed into the selection. As long as [a]. */
class Mixed(private val a: Samples, private val b: Samples) : Samples, Wraps {
    override val channels = a.channels
    override val inputs get() = listOf(a, b)
    override val frames = a.frames
    private var scratch = FloatArray(0)

    override fun read(start: Long, count: Int, out: FloatArray, offset: Int) = synchronized(this) {
        a.read(start, count, out, offset)
        if (scratch.size < count * channels) scratch = FloatArray(count * channels)
        b.read(start, count, scratch)
        for (i in 0 until count * channels) out[offset + i] += scratch[i]
    }
}
