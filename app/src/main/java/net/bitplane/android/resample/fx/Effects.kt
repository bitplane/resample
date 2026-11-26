package net.bitplane.android.resample.fx

import net.bitplane.android.resample.R
import net.bitplane.android.resample.audio.Samples
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Every effect, in browsing order. */
object Effects {
    val all: List<Effect> by lazy {
        listOf(
            Amplify, Normalize, LoudnessNormalize, Compressor, Limiter, Gate, FadeIn, FadeOut, AdjustableFade, StudioFadeOut,
            Reverse, Speed, Tempo, PitchShift, Paulstretch, TruncateSilence, Repeat,
            BassTreble, GraphicEq, HighPass, LowPass, BandPass, Notch,
            Echo, Reverb,
            Chorus, Flanger, Phaser, Tremolo, Vibrato, WahWah, RingModulator, RobotVoice,
            Distortion, Bitcrush,
            NoiseReduction, FindSpeech, ClickRemoval, ClipFix, Repair, DcOffset,
            RemoveVocals, Invert, ToMono, ToStereo, ChangeRate,
            Tone, Chirp, Noise, Dtmf, Metronome, Silence,
        )
    }

    fun byId(id: String) = all.firstOrNull { it.id == id }
}

private fun gain(db: Double) = dbToGain(db)

object Amplify : Effect(
    "amplify", R.string.fx_amplify, R.string.fx_amplify_about, R.array.fx_amplify_keywords, Category.Volume,
    listOf(NumberParam("gain", R.string.p_gain, -24.0, 24.0, 3.0, Units.Decibels)),
) {
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?) =
        Mapped(input) { buf, o, _, n ->
            val g = gain(values.number("gain"))
            for (i in o until o + n * input.channels) buf[i] *= g
        }
}

object Normalize : Effect(
    "normalize", R.string.fx_normalize, R.string.fx_normalize_about, R.array.fx_normalize_keywords, Category.Volume,
    listOf(
        NumberParam("peak", R.string.p_peak, -24.0, 0.0, -1.0, Units.Decibels),
        ToggleParam("separate", R.string.p_separate_channels, false),
    ),
) {
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?): Samples {
        val range = input as Range
        val channels = input.channels
        // The peaks are known already, so this costs nothing up front.
        val all = range.peak()
        val each = FloatArray(channels) { range.peak(it) }
        return Mapped(input) { buf, o, _, n ->
            val target = gain(values.number("peak"))
            val separate = values.toggle("separate")
            for (c in 0 until channels) {
                val p = if (separate) each[c] else all
                val g = if (p > 0) target / p else 1f
                for (f in 0 until n) buf[o + f * channels + c] *= g
            }
        }
    }
}

/** Fade shapes, each from 0 to 1 over t from 0 to 1. */
private fun curve(shape: Int, t: Double): Float = when (shape) {
    0 -> t
    1 -> 0.5 - 0.5 * cos(PI * t)
    2 -> t * t
    else -> 1 - (1 - t) * (1 - t)
}.toFloat()

private val SHAPES = listOf(R.string.o_linear, R.string.o_smooth, R.string.o_slow_start, R.string.o_fast_start)

object FadeIn : Effect(
    "fade_in", R.string.fx_fade_in, R.string.fx_fade_in_about, R.array.fx_fade_in_keywords, Category.Volume,
    listOf(ChoiceParam("shape", R.string.p_shape, SHAPES, 1)),
) {
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?) =
        Mapped(input) { buf, o, start, n ->
            val shape = values.choice("shape")
            val len = maxOf(1L, input.frames - 1).toDouble()
            for (f in 0 until n) {
                val g = curve(shape, (start + f) / len)
                for (c in 0 until input.channels) buf[o + f * input.channels + c] *= g
            }
        }
}

object FadeOut : Effect(
    "fade_out", R.string.fx_fade_out, R.string.fx_fade_out_about, R.array.fx_fade_out_keywords, Category.Volume,
    listOf(ChoiceParam("shape", R.string.p_shape, SHAPES, 1)),
) {
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?) =
        Mapped(input) { buf, o, start, n ->
            val shape = values.choice("shape")
            val len = maxOf(1L, input.frames - 1).toDouble()
            for (f in 0 until n) {
                val g = curve(shape, 1 - (start + f) / len)
                for (c in 0 until input.channels) buf[o + f * input.channels + c] *= g
            }
        }
}

object Reverse : Effect(
    "reverse", R.string.fx_reverse, R.string.fx_reverse_about, R.array.fx_reverse_keywords, Category.TimePitch,
) {
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?) = Reversed(input)
}

object Speed : Effect(
    "speed", R.string.fx_speed, R.string.fx_speed_about, R.array.fx_speed_keywords, Category.TimePitch,
    listOf(NumberParam("speed", R.string.p_speed, 25.0, 400.0, 100.0, Units.Percent, log = true, decimals = 0)),
    listOf(
        Preset(R.string.pr_half_speed, mapOf("speed" to 50.0)),
        Preset(R.string.pr_double_speed, mapOf("speed" to 200.0)),
        Preset(R.string.pr_chipmunk, mapOf("speed" to 160.0)),
    ),
) {
    override val kind = Kind.Resize
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?) =
        Resampled(input, values.number("speed") / 100)
}

object Echo : Effect(
    "echo", R.string.fx_echo, R.string.fx_echo_about, R.array.fx_echo_keywords, Category.Space,
    listOf(
        NumberParam("delay", R.string.p_delay, 10.0, 2000.0, 300.0, Units.Milliseconds, log = true, decimals = 0),
        NumberParam("feedback", R.string.p_feedback, 0.0, 95.0, 40.0, Units.Percent, decimals = 0),
        NumberParam("level", R.string.p_echo_level, -36.0, 0.0, -6.0, Units.Decibels),
        ToggleParam("ring", R.string.p_ring_on, true),
    ),
    listOf(
        Preset(R.string.pr_slapback, mapOf("delay" to 90.0, "feedback" to 0.0, "level" to -8.0)),
        Preset(R.string.pr_canyon, mapOf("delay" to 700.0, "feedback" to 55.0, "level" to -4.0)),
    ),
) {
    override val hasTail = true
    override fun tail(values: Values, rate: Int) = Delay.tail(values, rate)
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?) =
        Streamed(input, input.frames + tail) { Delay(input.channels, rate, values, 2.0) }
}

object Reverb : Effect(
    "reverb", R.string.fx_reverb, R.string.fx_reverb_about, R.array.fx_reverb_keywords, Category.Space,
    listOf(
        NumberParam("room", R.string.p_room_size, 0.0, 100.0, 60.0, Units.Percent, decimals = 0),
        NumberParam("damping", R.string.p_damping, 0.0, 100.0, 50.0, Units.Percent, decimals = 0),
        NumberParam("wet", R.string.p_wet, -36.0, 6.0, -6.0, Units.Decibels),
        NumberParam("dry", R.string.p_dry, -60.0, 0.0, 0.0, Units.Decibels),
        NumberParam("width", R.string.p_width, 0.0, 100.0, 100.0, Units.Percent, decimals = 0),
        ToggleParam("ring", R.string.p_ring_on, true),
    ),
    listOf(
        Preset(R.string.pr_small_room, mapOf("room" to 25.0, "damping" to 70.0, "wet" to -10.0)),
        Preset(R.string.pr_hall, mapOf("room" to 75.0, "damping" to 40.0, "wet" to -6.0)),
        Preset(R.string.pr_cathedral, mapOf("room" to 98.0, "damping" to 20.0, "wet" to -3.0)),
    ),
) {
    override val hasTail = true
    override fun tail(values: Values, rate: Int) = Freeverb.tail(values, rate)
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?) =
        Streamed(input, input.frames + tail) { Freeverb(input.channels, rate, values) }
}

object ToMono : Effect(
    "to_mono", R.string.fx_to_mono, R.string.fx_to_mono_about, R.array.fx_to_mono_keywords, Category.Channels,
) {
    override val kind = Kind.Format
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?): Samples {
        val ch = input.channels
        return object : Samples, RandomAccess {
            override val channels = 1
            override val frames = input.frames
            private var buf = FloatArray(0)
            override fun read(start: Long, count: Int, out: FloatArray, offset: Int) = synchronized(this) {
                if (buf.size < count * ch) buf = FloatArray(count * ch)
                input.read(start, count, buf)
                for (f in 0 until count) {
                    var sum = 0f
                    for (c in 0 until ch) sum += buf[f * ch + c]
                    out[offset + f] = sum / ch
                }
            }
        }
    }
}

object ToStereo : Effect(
    "to_stereo", R.string.fx_to_stereo, R.string.fx_to_stereo_about, R.array.fx_to_stereo_keywords, Category.Channels,
) {
    override val kind = Kind.Format
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?): Samples {
        val ch = input.channels
        return object : Samples, RandomAccess {
            override val channels = 2
            override val frames = input.frames
            private var buf = FloatArray(0)
            override fun read(start: Long, count: Int, out: FloatArray, offset: Int) = synchronized(this) {
                if (buf.size < count * ch) buf = FloatArray(count * ch)
                input.read(start, count, buf)
                for (f in 0 until count) {
                    // Mono goes to both sides; more than two keeps the first two.
                    out[offset + f * 2] = buf[f * ch]
                    out[offset + f * 2 + 1] = buf[f * ch + minOf(1, ch - 1)]
                }
            }
        }
    }
}

object ChangeRate : Effect(
    "sample_rate", R.string.fx_sample_rate, R.string.fx_sample_rate_about, R.array.fx_sample_rate_keywords, Category.Channels,
    listOf(ChoiceParam("rate", R.string.p_sample_rate, RATES.map { it.second }, 4)),
) {
    override val kind = Kind.Format
    override fun outRate(inRate: Int, values: Values) = RATES[values.choice("rate")].first
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?) =
        Resampled(input, rate.toDouble() / outRate(rate, values))
}

val RATES = listOf(
    8000 to R.string.o_rate_8k, 16000 to R.string.o_rate_16k, 22050 to R.string.o_rate_22k, 32000 to R.string.o_rate_32k,
    44100 to R.string.o_rate_44k, 48000 to R.string.o_rate_48k, 96000 to R.string.o_rate_96k,
)

private val DURATION = NumberParam("duration", R.string.p_duration, 0.1, 600.0, 2.0, Units.Seconds, log = true, decimals = 2)

/** With a selection: replace it (0) or mix into it (1). */
private fun how(default: Int) = ChoiceParam("how", R.string.p_how, listOf(R.string.o_replace, R.string.o_mix_in), default)

/**
 * Something that makes audio. Its input is silence as long as what it should make: the selection,
 * or else its Length. With a selection it can replace it or mix in, and Length doesn't apply.
 */
abstract class Generator(
    id: String, name: Int, about: Int, keywords: Int, params: List<Param>, presets: List<Preset> = emptyList(),
) : Effect(id, name, about, keywords, Category.Generate, params, presets) {
    override val kind = Kind.Generate

    override fun shows(p: Param, selection: Boolean) = when (p.id) {
        "duration" -> !selection
        "how" -> selection
        else -> true
    }
}

object Tone : Generator(
    "tone", R.string.fx_tone, R.string.fx_tone_about, R.array.fx_tone_keywords,
    listOf(
        ChoiceParam("wave", R.string.p_waveform, listOf(R.string.o_sine, R.string.o_square, R.string.o_saw, R.string.o_triangle)),
        NumberParam("freq", R.string.p_frequency, 20.0, 20000.0, 440.0, Units.Hertz, log = true, decimals = 0),
        NumberParam("level", R.string.p_level, -60.0, 0.0, -6.0, Units.Decibels),
        DURATION,
        how(0),
    ),
    listOf(Preset(R.string.pr_test_tone, mapOf("wave" to 0.0, "freq" to 1000.0, "level" to -18.0))),
) {
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?): Samples {
        return Mapped(input) { buf, o, start, n ->
            val dt = values.number("freq") / rate
            val g = gain(values.number("level"))
            val wave = values.choice("wave")
            for (f in 0 until n) {
                // Phase from the frame number, so any part can be read directly.
                val t = ((start + f) * dt) % 1.0
                val v = when (wave) {
                    0 -> sin(2 * PI * t)
                    1 -> (if (t < 0.5) 1.0 else -1.0) + polyBlep(t, dt) - polyBlep((t + 0.5) % 1.0, dt)
                    2 -> 2 * t - 1 - polyBlep(t, dt)
                    else -> 1 - 4 * kotlin.math.abs(t - 0.5)
                }.toFloat() * g
                for (c in 0 until input.channels) buf[o + f * input.channels + c] = v
            }
        }
    }
}

object Noise : Generator(
    "noise", R.string.fx_noise, R.string.fx_noise_about, R.array.fx_noise_keywords,
    listOf(
        ChoiceParam("colour", R.string.p_colour, listOf(R.string.o_white, R.string.o_pink, R.string.o_brown)),
        NumberParam("level", R.string.p_level, -60.0, 0.0, -18.0, Units.Decibels),
        DURATION,
        how(1),
    ),
) {
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?): Samples {
        val frames = input.frames
        val ch = input.channels
        // Each block remembers its filter state, so this streams; white noise doesn't need it but
        // keeping one path is simpler.
        return Streamed(input, frames) {
            var n = 0L
            val pink = Array(ch) { FloatArray(7) }
            val brown = FloatArray(ch)
            Block { _, out, count ->
                val g = gain(values.number("level"))
                val colour = values.choice("colour")
                for (f in 0 until count) {
                    for (c in 0 until ch) {
                        val w = hashNoise(n * ch + c)
                        out[f * ch + c] = g * when (colour) {
                            0 -> w
                            1 -> {
                                // Paul Kellet's pink filter.
                                val b = pink[c]
                                b[0] = 0.99886f * b[0] + w * 0.0555179f
                                b[1] = 0.99332f * b[1] + w * 0.0750759f
                                b[2] = 0.96900f * b[2] + w * 0.1538520f
                                b[3] = 0.86650f * b[3] + w * 0.3104856f
                                b[4] = 0.55000f * b[4] + w * 0.5329522f
                                b[5] = -0.7616f * b[5] - w * 0.0168980f
                                val p = b[0] + b[1] + b[2] + b[3] + b[4] + b[5] + b[6] + w * 0.5362f
                                b[6] = w * 0.115926f
                                p * 0.11f
                            }
                            else -> {
                                brown[c] = (brown[c] + w * 0.02f) * 0.998f
                                brown[c] * 3.5f
                            }
                        }
                    }
                    n++
                }
            }
        }
    }
}

/** Mixing in silence would do nothing, so this only replaces. */
object Silence : Generator(
    "silence", R.string.fx_silence, R.string.fx_silence_about, R.array.fx_silence_keywords,
    listOf(DURATION),
) {
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?): Samples = input
}

/** [input] made [frames] long with silence. */
class Padded(private val input: Samples, override val frames: Long) : Samples, RandomAccess {
    override val channels = input.channels
    override fun read(start: Long, count: Int, out: FloatArray, offset: Int) = input.read(start, count, out, offset)
}
