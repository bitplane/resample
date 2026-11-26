package net.bitplane.android.resample.fx

import net.bitplane.android.resample.R
import net.bitplane.android.resample.audio.Samples
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tan

/** A low-frequency oscillator, 0 to 1, of [shape] (0 sine, 1 triangle, 2 square) at [phase] cycles. */
internal fun lfo(phase: Double, shape: Int = 0): Double {
    val t = phase - floor(phase)
    return when (shape) {
        1 -> 1 - 2 * abs(t - 0.5)
        2 -> if (t < 0.5) 1.0 else 0.0
        else -> 0.5 + 0.5 * sin(2 * PI * t)
    }
}

/** A delay line per channel, read at a fractional delay by cubic interpolation. */
internal class DelayLine(private val channels: Int, maxFrames: Int) {
    private val size = maxFrames + 4
    private val buf = Array(channels) { FloatArray(size) }
    private var pos = 0

    fun write(c: Int, v: Float) {
        buf[c][pos] = v
    }

    /** Moves on a frame. Call after writing every channel. */
    fun advance() {
        pos = (pos + 1) % size
    }

    /** The sample [delay] frames ago (at least 1), for channel [c]. */
    fun read(c: Int, delay: Double): Float {
        val d = delay.coerceIn(1.0, size - 3.0)
        val whole = floor(d).toInt()
        val frac = (d - whole).toFloat()
        val b = buf[c]
        fun at(k: Int) = b[(pos - k + size * 2) % size]
        val y0 = at(whole - 1)
        val y1 = at(whole)
        val y2 = at(whole + 1)
        val y3 = at(whole + 2)
        // Catmull-Rom through four neighbours.
        val c1 = 0.5f * (y2 - y0)
        val c2 = y0 - 2.5f * y1 + 2f * y2 - 0.5f * y3
        val c3 = 0.5f * (y3 - y0) + 1.5f * (y1 - y2)
        return ((c3 * frac + c2) * frac + c1) * frac + y1
    }
}

/** Mixes [dry] and [wet] by [mix], 0 to 1. */
private fun blend(dry: Float, wet: Float, mix: Float) = dry * (1 - mix) + wet * mix

/**
 * Chorus: two copies of the sound, each delayed by a slowly wandering 10 to 30 ms, so it sounds
 * like several voices. Each channel's copies wander differently, which widens stereo.
 */
class ChorusBlock(private val channels: Int, private val rate: Int, private val values: Values) : Block {
    private val line = DelayLine(channels, (rate * 0.06).toInt())
    private var n = 0L

    override fun process(input: FloatArray, output: FloatArray, count: Int) {
        val hz = values.number("rate")
        val depth = values.number("depth") / 1000 * rate
        val base = 0.015 * rate
        val mix = (values.number("mix") / 100).toFloat()
        for (f in 0 until count) {
            val t = (n + f) * hz / rate
            for (c in 0 until channels) {
                val x = input[f * channels + c]
                line.write(c, x)
                val a = line.read(c, base + depth * lfo(t + c * 0.25))
                val b = line.read(c, base * 1.4 + depth * lfo(t + 0.5 + c * 0.25))
                output[f * channels + c] = blend(x, (a + b) / 2, mix)
            }
            line.advance()
        }
        n += count
    }
}

/** Flanger: one copy delayed by a sweeping 0.5 to 8 ms, fed back on itself: the jet-plane swoosh. */
class FlangerBlock(private val channels: Int, private val rate: Int, private val values: Values) : Block {
    private val line = DelayLine(channels, (rate * 0.02).toInt())
    private var n = 0L

    override fun process(input: FloatArray, output: FloatArray, count: Int) {
        val hz = values.number("rate")
        val depth = values.number("depth") / 100
        val feedback = (values.number("feedback") / 100).toFloat()
        val mix = (values.number("mix") / 100).toFloat()
        for (f in 0 until count) {
            val t = (n + f) * hz / rate
            for (c in 0 until channels) {
                val x = input[f * channels + c]
                val delay = (0.0005 + 0.0075 * depth * lfo(t + c * 0.1)) * rate
                val d = line.read(c, delay)
                line.write(c, x + d * feedback)
                output[f * channels + c] = blend(x, d, mix)
            }
            line.advance()
        }
        n += count
    }
}

/** Phaser: a chain of all-pass stages swept by an LFO, making moving notches. */
class PhaserBlock(private val channels: Int, private val rate: Int, private val values: Values) : Block {
    private val state = Array(channels) { DoubleArray(12) }
    private val last = DoubleArray(channels)
    private var n = 0L

    override fun process(input: FloatArray, output: FloatArray, count: Int) {
        val hz = values.number("rate")
        val depth = values.number("depth") / 100
        val stages = intArrayOf(4, 6, 8, 12)[values.choice("stages")]
        val feedback = values.number("feedback") / 100
        val mix = (values.number("mix") / 100).toFloat()
        val low = 200.0
        val high = 200.0 + 3800.0 * depth
        for (f in 0 until count) {
            val t = (n + f) * hz / rate
            for (c in 0 until channels) {
                // Sweep on a log scale, the way it's heard.
                val freq = low * (high / low).pow(lfo(t + c * 0.25))
                val w = tan(PI * freq / rate)
                val a = (1 - w) / (1 + w)
                var y = input[f * channels + c] + last[c] * feedback
                val st = state[c]
                for (s in 0 until stages) {
                    val out = -a * y + st[s]
                    st[s] = y + a * out
                    y = out
                }
                last[c] = y
                output[f * channels + c] = blend(input[f * channels + c], y.toFloat(), mix)
            }
        }
        n += count
    }
}

/** Wah-wah: a resonant band-pass (state-variable filter) swept up and down. */
class WahBlock(private val channels: Int, private val rate: Int, private val values: Values) : Block {
    private val low = DoubleArray(channels)
    private val band = DoubleArray(channels)
    private var n = 0L

    override fun process(input: FloatArray, output: FloatArray, count: Int) {
        val hz = values.number("rate")
        val depth = values.number("depth") / 100
        val q = 1 / values.number("resonance")
        val base = values.number("freq")
        val top = minOf(base * (1 + 8 * depth), rate / 7.0)
        val mix = (values.number("mix") / 100).toFloat()
        for (f in 0 until count) {
            val t = (n + f) * hz / rate
            for (c in 0 until channels) {
                val fc = base * (top / base).pow(lfo(t + c * 0.1))
                val k = 2 * sin(PI * fc / rate)
                val x = input[f * channels + c].toDouble()
                low[c] += k * band[c]
                val high = x - low[c] - q * band[c]
                band[c] += k * high
                output[f * channels + c] = blend(x.toFloat(), (band[c] * 1.5).toFloat(), mix)
            }
        }
        n += count
    }
}

private val LFO_SHAPES = listOf(R.string.o_sine, R.string.o_triangle, R.string.o_square)
private fun rateParam(default: Double, max: Double = 10.0) = NumberParam("rate", R.string.p_rate, 0.05, max, default, Units.Hertz, log = true, decimals = 2)
private fun mixParam(default: Double) = NumberParam("mix", R.string.p_mix, 0.0, 100.0, default, Units.Percent, decimals = 0)

object Chorus : Effect(
    "chorus", R.string.fx_chorus, R.string.fx_chorus_about, R.array.fx_chorus_keywords, Category.Modulation,
    listOf(rateParam(0.8, 5.0), NumberParam("depth", R.string.p_depth_ms, 0.5, 10.0, 3.0, Units.Milliseconds), mixParam(50.0)),
    listOf(Preset(R.string.pr_subtle, mapOf("rate" to 0.5, "depth" to 2.0, "mix" to 35.0)), Preset(R.string.pr_lush, mapOf("rate" to 1.2, "depth" to 6.0, "mix" to 55.0))),
) {
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?) =
        Streamed(input, input.frames) { ChorusBlock(input.channels, rate, values) }
}

object Flanger : Effect(
    "flanger", R.string.fx_flanger, R.string.fx_flanger_about, R.array.fx_flanger_keywords, Category.Modulation,
    listOf(
        rateParam(0.3, 5.0), NumberParam("depth", R.string.p_depth, 0.0, 100.0, 70.0, Units.Percent, decimals = 0),
        NumberParam("feedback", R.string.p_feedback, -95.0, 95.0, 50.0, Units.Percent, decimals = 0), mixParam(50.0),
    ),
    listOf(Preset(R.string.pr_jet, mapOf("rate" to 0.15, "depth" to 100.0, "feedback" to 80.0, "mix" to 50.0))),
) {
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?) =
        Streamed(input, input.frames) { FlangerBlock(input.channels, rate, values) }
}

object Phaser : Effect(
    "phaser", R.string.fx_phaser, R.string.fx_phaser_about, R.array.fx_phaser_keywords, Category.Modulation,
    listOf(
        rateParam(0.5, 5.0), NumberParam("depth", R.string.p_depth, 0.0, 100.0, 70.0, Units.Percent, decimals = 0),
        ChoiceParam("stages", R.string.p_stages, listOf(R.string.o_4, R.string.o_6, R.string.o_8, R.string.o_12), 1),
        NumberParam("feedback", R.string.p_feedback, -90.0, 90.0, 30.0, Units.Percent, decimals = 0), mixParam(50.0),
    ),
) {
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?) =
        Streamed(input, input.frames) { PhaserBlock(input.channels, rate, values) }
}

object Tremolo : Effect(
    "tremolo", R.string.fx_tremolo, R.string.fx_tremolo_about, R.array.fx_tremolo_keywords, Category.Modulation,
    listOf(
        rateParam(5.0, 20.0), NumberParam("depth", R.string.p_depth, 0.0, 100.0, 50.0, Units.Percent, decimals = 0),
        ChoiceParam("shape", R.string.p_shape, LFO_SHAPES),
    ),
    listOf(Preset(R.string.pr_helicopter, mapOf("rate" to 12.0, "depth" to 100.0, "shape" to 2.0))),
) {
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?) =
        Mapped(input) { buf, o, start, n ->
            val hz = values.number("rate")
            val depth = values.number("depth") / 100
            val shape = values.choice("shape")
            for (f in 0 until n) {
                val g = (1 - depth * (1 - lfo((start + f) * hz / rate + 0.25, shape))).toFloat()
                for (c in 0 until input.channels) buf[o + f * input.channels + c] *= g
            }
        }
}

object Vibrato : Effect(
    "vibrato", R.string.fx_vibrato, R.string.fx_vibrato_about, R.array.fx_vibrato_keywords, Category.Modulation,
    listOf(rateParam(5.0, 14.0), NumberParam("depth", R.string.p_depth_semitones, 0.05, 2.0, 0.4, Units.Semitones, decimals = 2)),
) {
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?) =
        Streamed(input, input.frames) {
            val line = DelayLine(input.channels, (rate * 0.05).toInt())
            var n = 0L
            Block { inBuf, outBuf, count ->
                val hz = values.number("rate")
                // A delay swinging by A at f Hz bends pitch by up to 2πfA: solve for A.
                val swing = (2.0.pow(values.number("depth") / 12) - 1) / (2 * PI * hz) * rate
                val centre = swing + 2
                for (f in 0 until count) {
                    val d = centre + swing * sin(2 * PI * (n + f) * hz / rate)
                    for (c in 0 until input.channels) {
                        line.write(c, inBuf[f * input.channels + c])
                        outBuf[f * input.channels + c] = line.read(c, d)
                    }
                    line.advance()
                }
                n += count
            }
        }
}

object WahWah : Effect(
    "wah", R.string.fx_wah, R.string.fx_wah_about, R.array.fx_wah_keywords, Category.Modulation,
    listOf(
        rateParam(1.5, 8.0), NumberParam("depth", R.string.p_depth, 0.0, 100.0, 70.0, Units.Percent, decimals = 0),
        NumberParam("freq", R.string.p_base_freq, 100.0, 1500.0, 350.0, Units.Hertz, log = true, decimals = 0),
        NumberParam("resonance", R.string.p_resonance, 0.5, 10.0, 3.0, Units.None, log = true, decimals = 1), mixParam(80.0),
    ),
) {
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?) =
        Streamed(input, input.frames) { WahBlock(input.channels, rate, values) }
}

object RingModulator : Effect(
    "ring_mod", R.string.fx_ring_mod, R.string.fx_ring_mod_about, R.array.fx_ring_mod_keywords, Category.Modulation,
    listOf(NumberParam("freq", R.string.p_frequency, 5.0, 2000.0, 30.0, Units.Hertz, log = true, decimals = 0), mixParam(100.0)),
    listOf(Preset(R.string.pr_dalek, mapOf("freq" to 30.0, "mix" to 100.0)), Preset(R.string.pr_bell, mapOf("freq" to 440.0, "mix" to 60.0))),
) {
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?) =
        Mapped(input) { buf, o, start, n ->
            val hz = values.number("freq")
            val mix = (values.number("mix") / 100).toFloat()
            for (f in 0 until n) {
                val m = sin(2 * PI * ((start + f) * hz / rate % 1.0)).toFloat()
                for (c in 0 until input.channels) {
                    val i = o + f * input.channels + c
                    buf[i] = blend(buf[i], buf[i] * m, mix)
                }
            }
        }
}
