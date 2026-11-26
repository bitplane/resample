package net.bitplane.android.resample.audio

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer
import java.nio.channels.FileChannel
import kotlin.math.ceil
import kotlin.math.floor

/** A running minimum and maximum. Reset it, then let [Peaks.minMax] widen it. */
class MinMax {
    var min = Float.POSITIVE_INFINITY
    var max = Float.NEGATIVE_INFINITY
    val isEmpty get() = min > max

    /** Scratch space for reading samples, so drawing a waveform allocates nothing. */
    internal var scratch = FloatArray(0)

    fun reset() {
        min = Float.POSITIVE_INFINITY
        max = Float.NEGATIVE_INFINITY
    }

    fun add(value: Float) {
        if (value < min) min = value
        if (value > max) max = value
    }
}

/**
 * Min/max summary of the first [frames] frames of [samples], so a waveform draws in the same time
 * at any zoom.
 *
 * Level 0 has a bucket per 256 frames, and each level above a bucket per 4 of the level below.
 * Buckets hold 16-bit values, rounded outwards so they never understate a peak. Ranges are
 * answered from whole buckets at the coarsest level that fits, the ragged ends from finer levels,
 * and anything under 256 frames from the samples themselves, which keeps edges exact.
 *
 * Levels are [ShortBuffer]s: arrays while audio is still arriving, or mapped from a file.
 */
class Peaks internal constructor(
    private val samples: Samples,
    val frames: Long,
    private val levels: List<ShortBuffer>,
) {
    val channels = samples.channels

    /** Widens [out] to cover frames [start, end) of [channel]. Frames out of range are ignored. */
    fun minMax(channel: Int, start: Long, end: Long, out: MinMax) {
        val a = start.coerceAtLeast(0)
        val b = end.coerceAtMost(frames)
        if (a >= b) return
        var level = levels.size - 1
        while (level >= 0 && (1L shl shift(level)) > b - a) level--
        scan(channel, a, b, level, out)
    }

    /** The largest magnitude anywhere, over all channels. */
    val peak: Float by lazy {
        val m = MinMax()
        for (c in 0 until channels) minMax(c, 0, frames, m)
        if (m.isEmpty) 0f else maxOf(-m.min, m.max)
    }

    private fun scan(channel: Int, a: Long, b: Long, level: Int, out: MinMax) {
        if (a >= b) return
        if (level < 0) return raw(channel, a, b, out)
        val s = shift(level)
        val first = (a + (1L shl s) - 1) ushr s
        val last = b ushr s
        if (first >= last) return scan(channel, a, b, level - 1, out)
        val data = levels[level]
        for (k in first until last) {
            val i = ((k * channels + channel) * 2).toInt()
            val lo = data.get(i) / SCALE
            val hi = data.get(i + 1) / SCALE
            if (lo < out.min) out.min = lo
            if (hi > out.max) out.max = hi
        }
        scan(channel, a, first shl s, level - 1, out)
        scan(channel, last shl s, b, level - 1, out)
    }

    private fun raw(channel: Int, a: Long, b: Long, out: MinMax) {
        if (out.scratch.size < BASE * channels) out.scratch = FloatArray(BASE * channels)
        var at = a
        while (at < b) {
            val n = minOf(b - at, BASE.toLong()).toInt()
            samples.read(at, n, out.scratch)
            for (f in 0 until n) out.add(out.scratch[f * channels + channel])
            at += n
        }
    }

    /**
     * Builds peaks as frames of [samples] arrive, for audio being decoded or recorded. [current]
     * is usable at any time, from any thread, and covers every frame added so far.
     */
    class Builder(private val samples: Samples) {
        private val channels = samples.channels
        private val data = ArrayList<ShortArray>()
        private val counts = ArrayList<Int>()
        private var inBucket = 0
        private var frames = 0L

        @Volatile var current = Peaks(samples, 0, emptyList())
            private set

        /** Adds [count] interleaved frames from [values], which must be what [samples] now holds. */
        fun add(values: FloatArray, count: Int) {
            for (f in 0 until count) {
                if (inBucket == 0) open(0)
                val base = (counts[0] - 1) * channels * 2
                val level0 = data[0]
                for (c in 0 until channels) {
                    val v = values[f * channels + c]
                    val lo = quantiseDown(v)
                    val hi = quantiseUp(v)
                    val i = base + c * 2
                    if (lo < level0[i]) level0[i] = lo
                    if (hi > level0[i + 1]) level0[i + 1] = hi
                }
                if (++inBucket == BASE) {
                    inBucket = 0
                    completed(0, counts[0] - 1)
                }
            }
            frames += count
            current = Peaks(samples, frames, data.indices.map { ShortBuffer.wrap(data[it], 0, counts[it] * channels * 2) })
        }

        /** Starts a new, empty bucket at [level]. */
        private fun open(level: Int) {
            if (level == data.size) {
                data += ShortArray(256 * channels * 2)
                counts += 0
            }
            val need = (counts[level] + 1) * channels * 2
            if (need > data[level].size) data[level] = data[level].copyOf(maxOf(need, data[level].size * 2))
            val base = counts[level] * channels * 2
            for (c in 0 until channels) {
                data[level][base + c * 2] = Short.MAX_VALUE
                data[level][base + c * 2 + 1] = Short.MIN_VALUE
            }
            counts[level]++
        }

        /** Bucket [index] of [level] has all its frames: fold it into its parent. */
        private fun completed(level: Int, index: Int) {
            val up = level + 1
            val parent = index ushr FANOUT_SHIFT
            if (up == data.size || counts[up] == parent) open(up)
            val child = data[level]
            val into = data[up]
            for (c in 0 until channels) {
                val i = (index * channels + c) * 2
                val j = (parent * channels + c) * 2
                if (child[i] < into[j]) into[j] = child[i]
                if (child[i + 1] > into[j + 1]) into[j + 1] = child[i + 1]
            }
            if (index and (FANOUT - 1) == FANOUT - 1) completed(up, parent)
        }

        /**
         * Writes the peaks to [file] and returns them mapped from it. [current] stays usable, so
         * readers never see a gap.
         */
        fun finish(file: File): Peaks {
            write(file)
            return read(file, samples)
        }

        private fun write(file: File) {
            RandomAccessFile(file, "rw").use { raf ->
                raf.setLength(0)
                val ch = raf.channel
                val head = ByteBuffer.allocate(20 + 4 * counts.size).order(ByteOrder.LITTLE_ENDIAN)
                head.putInt(MAGIC).putInt(channels).putLong(frames).putInt(counts.size)
                for (n in counts) head.putInt(n)
                head.flip()
                while (head.hasRemaining()) ch.write(head)
                for (level in data.indices) {
                    val n = counts[level] * channels * 2
                    val bytes = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
                    bytes.asShortBuffer().put(data[level], 0, n)
                    while (bytes.hasRemaining()) ch.write(bytes)
                }
            }
        }
    }

    companion object {
        private const val BASE_SHIFT = 8
        private const val FANOUT_SHIFT = 2
        const val BASE = 1 shl BASE_SHIFT
        const val FANOUT = 1 shl FANOUT_SHIFT
        private const val SCALE = 32767f
        private const val MAGIC = 0x4B505352 // "RSPK"

        private fun shift(level: Int) = BASE_SHIFT + level * FANOUT_SHIFT

        private fun quantiseDown(v: Float) = floor(v.coerceIn(-1f, 1f) * SCALE).toInt().toShort()
        private fun quantiseUp(v: Float) = ceil(v.coerceIn(-1f, 1f) * SCALE).toInt().toShort()

        /** Peaks of all of [samples], built in one go. */
        fun of(samples: Samples): Peaks {
            val builder = Builder(samples)
            val chunk = 65536
            val buffer = FloatArray(chunk * samples.channels)
            var at = 0L
            while (at < samples.frames) {
                val n = minOf(samples.frames - at, chunk.toLong()).toInt()
                samples.read(at, n, buffer)
                builder.add(buffer, n)
                at += n
            }
            return builder.current
        }

        /** Builds the peaks of all of [samples] and writes them to [file]. */
        fun write(samples: Samples, file: File): Peaks {
            val builder = Builder(samples)
            val chunk = 65536
            val buffer = FloatArray(chunk * samples.channels)
            var at = 0L
            while (at < samples.frames) {
                val n = minOf(samples.frames - at, chunk.toLong()).toInt()
                samples.read(at, n, buffer)
                builder.add(buffer, n)
                at += n
            }
            return builder.finish(file)
        }

        /** Maps peaks written by [Builder.finish]. Throws if the file isn't peaks of something like [samples]. */
        fun read(file: File, samples: Samples): Peaks {
            RandomAccessFile(file, "r").use { raf ->
                val ch = raf.channel
                val fixed = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
                while (fixed.hasRemaining() && ch.read(fixed) >= 0) Unit
                fixed.flip()
                require(fixed.remaining() == 20 && fixed.getInt() == MAGIC) { "$file isn't a peaks file" }
                val channels = fixed.getInt()
                val frames = fixed.getLong()
                val levelCount = fixed.getInt()
                require(channels == samples.channels && levelCount in 0..32) { "$file doesn't match its audio" }
                val countBytes = ByteBuffer.allocate(4 * levelCount).order(ByteOrder.LITTLE_ENDIAN)
                while (countBytes.hasRemaining() && ch.read(countBytes) >= 0) Unit
                countBytes.flip()
                var offset = 20L + 4 * levelCount
                val levels = (0 until levelCount).map {
                    val shorts = countBytes.getInt().toLong() * channels * 2
                    val map = ch.map(FileChannel.MapMode.READ_ONLY, offset, shorts * 2)
                    offset += shorts * 2
                    map.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                }
                return Peaks(samples, frames, levels)
            }
        }
    }
}
