package net.bitplane.android.resample.fx

import net.bitplane.android.resample.R
import net.bitplane.android.resample.audio.Samples
import net.bitplane.android.resample.audio.Wraps
import net.bitplane.android.resample.audio.readClipped
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tanh

/** Waveshaping, then a tone control (low-pass) to tame the fizz, then level. */
class DistortionBlock(private val channels: Int, private val rate: Int, private val values: Values) : Block {
    private val tone = FilterBlock(channels) { listOf(Biquad.of(Shape.LowPass, values.number("tone"), rate)) }
    private var shaped = FloatArray(0)

    override fun process(input: FloatArray, output: FloatArray, count: Int) {
        val drive = dbToGain(values.number("drive"))
        val type = values.choice("type")
        val level = dbToGain(values.number("level"))
        val mix = (values.number("mix") / 100).toFloat()
        val n = count * channels
        if (shaped.size < n) shaped = FloatArray(n)
        for (i in 0 until n) {
            val x = input[i] * drive
            shaped[i] = when (type) {
                0 -> tanh(x)
                1 -> x.coerceIn(-1f, 1f)
                // Fuzz: harder on one side than the other, for the even harmonics.
                2 -> if (x > 0) tanh(x * 1.5f) else tanh(x * 0.6f) * 0.8f
                // Tube-ish: a gentle curve that leans one way.
                else -> {
                    val y = tanh(x + 0.2f) - tanh(0.2f)
                    y / (1 + abs(y) * 0.2f)
                }
            }
        }
        tone.process(shaped, output, count)
        for (i in 0 until n) output[i] = input[i] * (1 - mix) + output[i] * level * mix
    }
}

object Distortion : Effect(
    "distortion", R.string.fx_distortion, R.string.fx_distortion_about, R.array.fx_distortion_keywords, Category.Distortion,
    listOf(
        ChoiceParam("type", R.string.p_type, listOf(R.string.o_overdrive, R.string.o_hard_clip, R.string.o_fuzz, R.string.o_tube)),
        NumberParam("drive", R.string.p_drive, 0.0, 40.0, 15.0, Units.Decibels),
        NumberParam("tone", R.string.p_tone, 1000.0, 20000.0, 6000.0, Units.Hertz, log = true, decimals = 0),
        NumberParam("level", R.string.p_level, -24.0, 6.0, -6.0, Units.Decibels),
        NumberParam("mix", R.string.p_mix, 0.0, 100.0, 100.0, Units.Percent, decimals = 0),
    ),
    listOf(
        Preset(R.string.pr_crunch, mapOf("type" to 0.0, "drive" to 12.0, "tone" to 7000.0, "level" to -4.0)),
        Preset(R.string.pr_fuzz_box, mapOf("type" to 2.0, "drive" to 30.0, "tone" to 4000.0, "level" to -10.0)),
        Preset(R.string.pr_megaphone, mapOf("type" to 1.0, "drive" to 18.0, "tone" to 3000.0, "level" to -8.0)),
    ),
) {
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?) =
        Streamed(input, input.frames) { DistortionBlock(input.channels, rate, values) }
}

/** Fewer bits and a lower sample rate, held step by step: the sound of old samplers and games. */
class Crushed(private val input: Samples, private val values: Values) : Samples, Wraps {
    override val channels = input.channels
    override val inputs get() = listOf(input)
    override val frames = input.frames
    private var buf = FloatArray(0)

    override fun read(start: Long, count: Int, out: FloatArray, offset: Int) =
        readClipped(start, count, out, offset) { from, n, at ->
            synchronized(this) {
                val hold = values.number("downsample").roundToInt().coerceAtLeast(1)
                val levels = 2.0.pow(values.number("bits") - 1).toFloat()
                val mix = (values.number("mix") / 100).toFloat()
                // Each output frame repeats the frame at the start of its hold block.
                val first = from / hold * hold
                val span = (from + n - first).toInt()
                if (buf.size < span * channels) buf = FloatArray(span * channels)
                input.read(first, span, buf)
                for (j in 0 until n) {
                    val src = ((from + j) / hold * hold - first).toInt()
                    for (c in 0 until channels) {
                        val dry = buf[(from + j - first).toInt() * channels + c]
                        val held = buf[src * channels + c]
                        val q = floor(held * levels + 0.5f) / levels
                        out[at + j * channels + c] = dry * (1 - mix) + q * mix
                    }
                }
            }
        }
}

object Bitcrush : Effect(
    "bitcrush", R.string.fx_bitcrush, R.string.fx_bitcrush_about, R.array.fx_bitcrush_keywords, Category.Distortion,
    listOf(
        NumberParam("bits", R.string.p_bits, 1.0, 16.0, 6.0, Units.None, decimals = 0),
        NumberParam("downsample", R.string.p_downsample, 1.0, 64.0, 4.0, Units.None, log = true, decimals = 0),
        NumberParam("mix", R.string.p_mix, 0.0, 100.0, 100.0, Units.Percent, decimals = 0),
    ),
    listOf(Preset(R.string.pr_eight_bit, mapOf("bits" to 8.0, "downsample" to 6.0, "mix" to 100.0))),
) {
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?) = Crushed(input, values)
}

/**
 * A channel vocoder: the voice is split into bands, and how loud each band is shapes the same band
 * of a synthetic carrier (a buzz at [carrier pitch], or a whisper of noise). The carrier's own band
 * levels are divided out, so only the voice's shape is left on it: words without their pitch.
 */
class VocoderBlock(private val channels: Int, private val rate: Int, private val values: Values) : Block {
    private val freqs = (0 until BANDS).map { i -> 120.0 * (7000.0 / 120.0).pow(i / (BANDS - 1.0)) }.filter { it < rate * 0.45 }
    private val bands = freqs.size
    // One band-pass section per band, coefficients flattened for a tight loop: b0, b2, a1, a2 (b1 is 0).
    private val coef = DoubleArray(bands * 4).also { c ->
        for ((i, f) in freqs.withIndex()) {
            val s = Biquad.of(Shape.BandPass, f, rate, Q)
            c[i * 4] = s.b0; c[i * 4 + 1] = s.b2; c[i * 4 + 2] = s.a1; c[i * 4 + 3] = s.a2
        }
    }
    private val voiceState = Array(channels) { DoubleArray(bands * 4) }
    // The carrier is the same for every channel, so it's filtered once.
    private val synthState = DoubleArray(bands * 4)
    private val synthOut = DoubleArray(bands)
    private val voiceEnv = Array(channels) { DoubleArray(bands) }
    private val synthEnv = DoubleArray(bands)
    private val attack = kotlin.math.exp(-1.0 / (0.003 * rate))
    private val release = kotlin.math.exp(-1.0 / (0.03 * rate))
    private var phase = 0.0
    private var n = 0L
    // Slow level followers, to hold the output at the voice's level whatever the carrier.
    private val inPower = DoubleArray(channels)
    private val outPower = DoubleArray(channels)
    private val level = kotlin.math.exp(-1.0 / (0.3 * rate))

    /** One band-pass step for band [b], state [st]. */
    private fun step(b: Int, st: DoubleArray, x: Double): Double {
        val j = b * 4
        val y = coef[j] * x + coef[j + 1] * st[j + 1] - coef[j + 2] * st[j + 2] - coef[j + 3] * st[j + 3]
        st[j + 1] = st[j]; st[j] = x; st[j + 3] = st[j + 2]; st[j + 2] = y
        return y
    }

    private fun follow(env: DoubleArray, b: Int, v: Double) {
        val a = abs(v)
        env[b] = if (a > env[b]) attack * env[b] + (1 - attack) * a else release * env[b] + (1 - release) * a
    }

    override fun process(input: FloatArray, output: FloatArray, count: Int) {
        val pitch = values.number("pitch")
        val noise = values.choice("carrier") == 1
        val mix = (values.number("mix") / 100).toFloat()
        val dt = pitch / rate
        for (f in 0 until count) {
            // The carrier: a band-limited sawtooth, or noise.
            val carrier = if (noise) hashNoise(n + f).toDouble() else {
                phase = (phase + dt) % 1.0
                2 * phase - 1 - polyBlep(phase, dt)
            }
            for (b in 0 until bands) {
                val s = step(b, synthState, carrier)
                follow(synthEnv, b, s)
                synthOut[b] = s / (synthEnv[b] + 1e-4)
            }
            for (c in 0 until channels) {
                val x = input[f * channels + c].toDouble()
                val st = voiceState[c]
                val env = voiceEnv[c]
                var sum = 0.0
                for (b in 0 until bands) {
                    follow(env, b, step(b, st, x))
                    sum += synthOut[b] * env[b]
                }
                inPower[c] = level * inPower[c] + (1 - level) * x * x
                outPower[c] = level * outPower[c] + (1 - level) * sum * sum
                val gain = if (outPower[c] > 1e-12) sqrt(inPower[c] / outPower[c]).coerceAtMost(30.0) else 0.0
                output[f * channels + c] = input[f * channels + c] * (1 - mix) + (sum * gain).toFloat() * mix
            }
        }
        n += count
    }

    private companion object {
        const val BANDS = 20
        const val Q = 5.0
    }
}

object RobotVoice : Effect(
    "robot", R.string.fx_robot, R.string.fx_robot_about, R.array.fx_robot_keywords, Category.Modulation,
    listOf(
        NumberParam("pitch", R.string.p_robot_pitch, 40.0, 400.0, 110.0, Units.Hertz, log = true, decimals = 0),
        ChoiceParam("carrier", R.string.p_carrier, listOf(R.string.o_buzz, R.string.o_whisper)),
        NumberParam("mix", R.string.p_mix, 0.0, 100.0, 100.0, Units.Percent, decimals = 0),
    ),
    listOf(
        Preset(R.string.pr_robot_low, mapOf("pitch" to 70.0, "carrier" to 0.0)),
        Preset(R.string.pr_robot_high, mapOf("pitch" to 220.0, "carrier" to 0.0)),
        Preset(R.string.pr_whisper, mapOf("carrier" to 1.0)),
    ),
) {
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?) =
        Streamed(input, input.frames) { VocoderBlock(input.channels, rate, values) }
}

