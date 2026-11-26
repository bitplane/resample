package net.bitplane.android.resample.audio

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
 * Min/max summary of [samples], so a waveform draws in the same time at any zoom.
 *
 * Level 0 has a bucket per 256 frames, and each level above a bucket per 4 of the level below.
 * Ranges are answered exactly: whole buckets come from the coarsest level they fit, the ragged ends
 * from finer levels, and anything under 256 frames from the samples themselves.
 */
class Peaks private constructor(
    private val samples: Samples,
    private val levels: List<FloatArray>,
) {
    val channels = samples.channels
    val frames = samples.frames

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
            if (data[i] < out.min) out.min = data[i]
            if (data[i + 1] > out.max) out.max = data[i + 1]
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

    /** Builds peaks as samples arrive, for audio being decoded or recorded. */
    class Builder(private val channels: Int) {
        private var level0 = FloatArray(1024 * channels * 2)
        private var buckets = 0
        private var inBucket = 0
        private var frames = 0L

        /** Adds [count] interleaved frames from [data]. */
        fun add(data: FloatArray, count: Int) {
            for (f in 0 until count) {
                if (inBucket == 0) startBucket()
                val base = (buckets - 1) * channels * 2
                for (c in 0 until channels) {
                    val v = data[f * channels + c]
                    val i = base + c * 2
                    if (v < level0[i]) level0[i] = v
                    if (v > level0[i + 1]) level0[i + 1] = v
                }
                if (++inBucket == BASE) inBucket = 0
            }
            frames += count
        }

        private fun startBucket() {
            val need = (buckets + 1) * channels * 2
            if (need > level0.size) level0 = level0.copyOf(maxOf(need, level0.size * 2))
            val base = buckets * channels * 2
            for (c in 0 until channels) {
                level0[base + c * 2] = Float.POSITIVE_INFINITY
                level0[base + c * 2 + 1] = Float.NEGATIVE_INFINITY
            }
            buckets++
        }

        /** The peaks of [samples], which must be the frames that were added. */
        fun build(samples: Samples): Peaks {
            require(samples.frames == frames && samples.channels == channels)
            val levels = mutableListOf(level0.copyOf(buckets * channels * 2))
            var count = buckets
            while (count > 1) {
                val below = levels.last()
                val up = (count + FANOUT - 1) / FANOUT
                val data = FloatArray(up * channels * 2)
                for (k in 0 until up) for (c in 0 until channels) {
                    var lo = Float.POSITIVE_INFINITY
                    var hi = Float.NEGATIVE_INFINITY
                    for (j in k * FANOUT until minOf(count, (k + 1) * FANOUT)) {
                        val i = (j * channels + c) * 2
                        if (below[i] < lo) lo = below[i]
                        if (below[i + 1] > hi) hi = below[i + 1]
                    }
                    data[(k * channels + c) * 2] = lo
                    data[(k * channels + c) * 2 + 1] = hi
                }
                levels += data
                count = up
            }
            return Peaks(samples, levels)
        }
    }

    companion object {
        private const val BASE_SHIFT = 8
        private const val FANOUT_SHIFT = 2
        const val BASE = 1 shl BASE_SHIFT
        const val FANOUT = 1 shl FANOUT_SHIFT

        private fun shift(level: Int) = BASE_SHIFT + level * FANOUT_SHIFT

        fun of(samples: Samples): Peaks {
            val builder = Builder(samples.channels)
            val chunk = 65536
            val buffer = FloatArray(chunk * samples.channels)
            var at = 0L
            while (at < samples.frames) {
                val n = minOf(samples.frames - at, chunk.toLong()).toInt()
                samples.read(at, n, buffer)
                builder.add(buffer, n)
                at += n
            }
            return builder.build(samples)
        }
    }
}
