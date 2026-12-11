package net.bitplane.android.resample.fx

import net.bitplane.android.resample.audio.Samples
import net.bitplane.android.resample.audio.Wraps
import net.bitplane.android.resample.audio.readClipped
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * [input] read at [ratio] times the speed (2 is twice as fast, half as long), by windowed-sinc
 * interpolation, low-passed when speeding up so nothing aliases. Also how sample rates change:
 * a ratio of from/to rate. Any part can be read directly.
 */
class Resampled(private val input: Samples, private val ratio: Double) : Samples, Wraps {
    override val channels = input.channels
    override val inputs get() = listOf(input)
    override val frames = ceil(input.frames / ratio).toLong()

    /** Cut-off as a fraction of the input's Nyquist: below it when speeding up. */
    private val cutoff = minOf(1.0, 1 / ratio) * 0.97
    /** Input frames either side of each output frame. */
    private val half = ceil(ZEROS / cutoff).toInt()
    private var window = FloatArray(0)
    private var weights = FloatArray(0)

    override fun read(start: Long, count: Int, out: FloatArray, offset: Int) =
        readClipped(start, count, out, offset) { from, n, at ->
            synchronized(this) {
                val first = floor(from * ratio).toLong() - half
                val last = ceil((from + n - 1) * ratio).toLong() + half + 1
                val span = (last - first).toInt()
                if (window.size < span * channels) window = FloatArray(span * channels)
                input.read(first, span, window)
                val step = cutoff * TABLE_STEPS
                val taps = 2 * half
                if (weights.size < taps) weights = FloatArray(taps)
                for (j in 0 until n) {
                    val pos = (from + j) * ratio
                    val centre = floor(pos).toLong()
                    val frac = pos - centre
                    // The weights depend only on where between input frames this lands: work them
                    // out once, then use them for every channel.
                    for (k in 0 until taps) {
                        // Distance from this input frame to the wanted position, in input frames.
                        val t = kotlin.math.abs(k - half + 1 - frac) * step
                        val i = t.toInt()
                        weights[k] = if (i >= TABLE_SIZE - 1) 0f else (KERNEL[i] + (KERNEL[i + 1] - KERNEL[i]) * (t - i)).toFloat()
                    }
                    val base = ((centre - half + 1 - first) * channels).toInt()
                    for (c in 0 until channels) {
                        var sum = 0f
                        var w = base + c
                        for (k in 0 until taps) {
                            sum += weights[k] * window[w]
                            w += channels
                        }
                        out[at + j * channels + c] = (sum * cutoff).toFloat()
                    }
                }
            }
        }

    companion object {
        /** Zero crossings of the sinc either side: sharper cut-off for more work. */
        private const val ZEROS = 16
        private const val TABLE_STEPS = 512
        private const val TABLE_SIZE = ZEROS * TABLE_STEPS + 2

        /** sinc(x) times a Kaiser window, for x from 0 to ZEROS in TABLE_STEPS steps per unit. */
        private val KERNEL = FloatArray(TABLE_SIZE) { i ->
            val x = i.toDouble() / TABLE_STEPS
            if (x >= ZEROS) 0f else {
                val sinc = if (x == 0.0) 1.0 else sin(PI * x) / (PI * x)
                val r = x / ZEROS
                (sinc * bessel0(BETA * sqrt(1 - r * r)) / bessel0(BETA)).toFloat()
            }
        }
        private const val BETA = 9.0

        private fun bessel0(x: Double): Double {
            var sum = 1.0
            var term = 1.0
            var k = 1
            while (term > 1e-12 * sum) {
                term *= (x / (2 * k)) * (x / (2 * k))
                sum += term
                k++
            }
            return sum
        }
    }
}

/**
 * Freeverb, by Jezar at Dreampoint (public domain): eight damped combs into four all-passes per
 * channel, the right channel's delays a little longer for width.
 */
class Freeverb(private val channels: Int, rate: Int, private val values: Values) : Block {
    private val scale = rate / 44100.0
    private val combs = Array(channels) { ch -> COMBS.map { Comb(((it + ch * SPREAD) * scale).toInt()) } }
    private val allpasses = Array(channels) { ch -> ALLPASSES.map { Allpass(((it + ch * SPREAD) * scale).toInt()) } }

    override fun process(input: FloatArray, output: FloatArray, count: Int) {
        val room = 0.7f + 0.28f * (values.number("room") / 100).toFloat()
        val damp = 0.4f * (values.number("damping") / 100).toFloat()
        val wet = dbToGain(values.number("wet"))
        val dry = dbToGain(values.number("dry"))
        val width = (values.number("width") / 100).toFloat()
        val wet1 = wet * (width / 2 + 0.5f)
        val wet2 = wet * ((1 - width) / 2)
        val outs = FloatArray(channels)
        for (f in 0 until count) {
            var mono = 0f
            for (c in 0 until channels) mono += input[f * channels + c]
            val x = mono / channels * FIXED_GAIN
            for (c in 0 until channels) {
                var y = 0f
                for (comb in combs[c]) y += comb.process(x, room, damp)
                for (ap in allpasses[c]) y = ap.process(y)
                outs[c] = y
            }
            if (channels == 2) {
                output[f * 2] = outs[0] * wet1 + outs[1] * wet2 + input[f * 2] * dry
                output[f * 2 + 1] = outs[1] * wet1 + outs[0] * wet2 + input[f * 2 + 1] * dry
            } else {
                for (c in 0 until channels) output[f * channels + c] = outs[c] * wet + input[f * channels + c] * dry
            }
        }
    }

    private class Comb(size: Int) {
        private val buffer = FloatArray(maxOf(size, 1))
        private var at = 0
        private var store = 0f

        fun process(x: Float, feedback: Float, damp: Float): Float {
            val out = buffer[at]
            store = out * (1 - damp) + store * damp
            buffer[at] = x + store * feedback
            if (++at == buffer.size) at = 0
            return out
        }
    }

    private class Allpass(size: Int) {
        private val buffer = FloatArray(maxOf(size, 1))
        private var at = 0

        fun process(x: Float): Float {
            val b = buffer[at]
            buffer[at] = x + b * 0.5f
            if (++at == buffer.size) at = 0
            return b - x
        }
    }

    companion object {
        private val COMBS = intArrayOf(1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617)
        private val ALLPASSES = intArrayOf(556, 441, 341, 225)
        private const val SPREAD = 23
        private const val FIXED_GAIN = 0.015f

        /** Frames until the reverb has died away by 60 dB, roughly, capped at [maxSeconds]. */
        fun tail(values: Values, rate: Int, maxSeconds: Double = 15.0): Long {
            val room = 0.7 + 0.28 * values.number("room") / 100
            val longest = COMBS.last() * rate / 44100.0
            val t60 = longest * 3 / -kotlin.math.log10(room)
            return minOf(t60 + rate * 0.1, maxSeconds * rate).toLong()
        }
    }
}

/** A delay line fed back on itself. Delay up to [maxSeconds]. */
class Delay(private val channels: Int, private val rate: Int, private val values: Values, maxSeconds: Double) : Block {
    private val line = FloatArray((maxSeconds * rate).toInt() * channels + channels)
    private val frames = line.size / channels
    private var at = 0

    override fun process(input: FloatArray, output: FloatArray, count: Int) {
        val delay = (values.number("delay") / 1000 * rate).toInt().coerceIn(1, frames - 1)
        val feedback = (values.number("feedback") / 100).toFloat()
        val mix = dbToGain(values.number("level"))
        for (f in 0 until count) {
            var from = at - delay
            if (from < 0) from += frames
            for (c in 0 until channels) {
                val x = input[f * channels + c]
                val d = line[from * channels + c]
                line[at * channels + c] = x + d * feedback
                output[f * channels + c] = x + d * mix
            }
            if (++at == frames) at = 0
        }
    }

    companion object {
        /** Frames until the repeats have died away by 60 dB, capped at [maxSeconds]. */
        fun tail(values: Values, rate: Int, maxSeconds: Double = 30.0): Long {
            val delay = values.number("delay") / 1000
            val feedback = values.number("feedback") / 100
            val repeats = if (feedback <= 0.001) 1.0 else 1 + kotlin.math.ln(0.001) / kotlin.math.ln(feedback)
            return (minOf(delay * repeats, maxSeconds) * rate).toLong() + 1
        }
    }
}

fun dbToGain(db: Double) = Math.pow(10.0, db / 20).toFloat()

/** A random number from -1 to 1 for each [n], the same every time: noise that can be read anywhere. */
fun hashNoise(n: Long): Float {
    var z = n + -0x61c8864680b583ebL
    z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
    z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
    z = z xor (z ushr 31)
    return ((z ushr 40).toFloat() / (1 shl 24)) * 2 - 1
}

/**
 * PolyBLEP: the step correction that takes the worst aliasing out of naive square and saw waves.
 * [t] is the phase (0 to 1), [dt] the phase step per frame.
 */
fun polyBlep(t: Double, dt: Double): Double = when {
    t < dt -> {
        val x = t / dt
        x + x - x * x - 1
    }
    t > 1 - dt -> {
        val x = (t - 1) / dt
        x * x + x + x + 1
    }
    else -> 0.0
}
