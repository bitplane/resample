package net.bitplane.android.resample.fx

import net.bitplane.android.resample.R
import net.bitplane.android.resample.audio.Samples
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin

private val WAVES = listOf(R.string.o_sine, R.string.o_square, R.string.o_saw, R.string.o_triangle)
private val LENGTH = NumberParam("duration", R.string.p_duration, 0.1, 600.0, 2.0, Units.Seconds, log = true, decimals = 2)

/** One sample of [wave] at phase [t] (0 to 1), stepping [dt] a frame. */
private fun waveform(wave: Int, t: Double, dt: Double): Double = when (wave) {
    0 -> sin(2 * PI * t)
    1 -> (if (t < 0.5) 1.0 else -1.0) + polyBlep(t, dt) - polyBlep((t + 0.5) % 1.0, dt)
    2 -> 2 * t - 1 - polyBlep(t, dt)
    else -> 1 - 4 * abs(t - 0.5)
}

/** A tone sweeping from one frequency to another, evenly in pitch or in hertz. */
object Chirp : Generator(
    "chirp", R.string.fx_chirp, R.string.fx_chirp_about, R.array.fx_chirp_keywords,
    listOf(
        ChoiceParam("wave", R.string.p_waveform, WAVES),
        NumberParam("from", R.string.p_start_freq, 20.0, 20000.0, 100.0, Units.Hertz, log = true, decimals = 0),
        NumberParam("to", R.string.p_end_freq, 20.0, 20000.0, 10000.0, Units.Hertz, log = true, decimals = 0),
        ChoiceParam("curve", R.string.p_sweep, listOf(R.string.o_even_pitch, R.string.o_even_hertz)),
        NumberParam("level", R.string.p_level, -60.0, 0.0, -12.0, Units.Decibels),
        LENGTH,
        ChoiceParam("how", R.string.p_how, listOf(R.string.o_replace, R.string.o_mix_in), 0),
    ),
    listOf(Preset(R.string.pr_sweep_test, mapOf("from" to 20.0, "to" to 20000.0, "curve" to 0.0, "level" to -18.0))),
) {
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?): Samples {
        val total = maxOf(1L, input.frames).toDouble()
        return Mapped(input) { buf, o, start, n ->
            val f0 = values.number("from")
            val f1 = values.number("to")
            val even = values.choice("curve") == 1
            val g = dbToGain(values.number("level"))
            val wave = values.choice("wave")
            val seconds = total / rate
            for (f in 0 until n) {
                val s = (start + f) / rate.toDouble()
                val x = s / seconds
                // Phase is the integral of frequency, so it's exact wherever it's read from.
                val (cycles, hz) = if (even || f0 == f1) {
                    (f0 * s + (f1 - f0) * s * x / 2) to (f0 + (f1 - f0) * x)
                } else {
                    val k = ln(f1 / f0)
                    (f0 * seconds / k * (exp(k * x) - 1)) to (f0 * exp(k * x))
                }
                val v = (waveform(wave, cycles % 1.0, hz / rate) * g).toFloat()
                for (c in 0 until input.channels) buf[o + f * input.channels + c] = v
            }
        }
    }
}

/** Phone keypad tones: each key is two frequencies together. */
object Dtmf : Generator(
    "dtmf", R.string.fx_dtmf, R.string.fx_dtmf_about, R.array.fx_dtmf_keywords,
    listOf(
        TextParam("digits", R.string.p_digits, "0123456789", "0123456789*#ABCD"),
        NumberParam("tone", R.string.p_tone_length, 40.0, 1000.0, 100.0, Units.Milliseconds, decimals = 0),
        NumberParam("gap", R.string.p_gap, 20.0, 1000.0, 100.0, Units.Milliseconds, decimals = 0),
        NumberParam("level", R.string.p_level, -40.0, 0.0, -10.0, Units.Decibels),
    ),
) {
    private val ROWS = doubleArrayOf(697.0, 770.0, 852.0, 941.0)
    private val COLUMNS = doubleArrayOf(1209.0, 1336.0, 1477.0, 1633.0)
    private const val KEYS = "123A456B789C*0#D"

    private fun digits(values: Values) = values.text("digits").uppercase().filter { it in KEYS }

    override fun fixedLength(values: Values, rate: Int): Long {
        val n = digits(values).length
        if (n == 0) return 0
        val tone = (values.number("tone") / 1000 * rate).toLong()
        val gap = (values.number("gap") / 1000 * rate).toLong()
        return n * tone + (n - 1) * gap
    }

    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?): Samples {
        val keys = digits(values)
        val tone = (values.number("tone") / 1000 * rate).toLong()
        val gap = (values.number("gap") / 1000 * rate).toLong()
        val ramp = (0.003 * rate).toLong().coerceAtLeast(1)
        return Mapped(input) { buf, o, start, n ->
            val g = dbToGain(values.number("level")) / 2
            for (f in 0 until n) {
                val p = start + f
                val k = (p / (tone + gap)).toInt()
                val within = p % (tone + gap)
                var v = 0.0
                if (k < keys.length && within < tone) {
                    val idx = KEYS.indexOf(keys[k])
                    val s = within / rate.toDouble()
                    // 3 ms ramps either end, so the tones don't click.
                    val edge = minOf(1.0, minOf(within, tone - 1 - within).toDouble() / ramp)
                    v = (sin(2 * PI * ROWS[idx / 4] * s) + sin(2 * PI * COLUMNS[idx % 4] * s)) * edge
                }
                val out = (v * g).toFloat()
                for (c in 0 until input.channels) buf[o + f * input.channels + c] = out
            }
        }
    }
}

/** Clicks on the beat, the first of each bar higher. */
object Metronome : Generator(
    "metronome", R.string.fx_metronome, R.string.fx_metronome_about, R.array.fx_metronome_keywords,
    listOf(
        NumberParam("bpm", R.string.p_bpm, 30.0, 300.0, 120.0, Units.None, decimals = 0),
        NumberParam("beats", R.string.p_beats_per_bar, 1.0, 12.0, 4.0, Units.None, decimals = 0),
        ToggleParam("accent", R.string.p_accent, true),
        ChoiceParam("sound", R.string.p_sound, listOf(R.string.o_click, R.string.o_beep, R.string.o_wood)),
        NumberParam("level", R.string.p_level, -40.0, 0.0, -6.0, Units.Decibels),
        LENGTH,
        ChoiceParam("how", R.string.p_how, listOf(R.string.o_replace, R.string.o_mix_in), 0),
    ),
) {
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?): Samples =
        Mapped(input) { buf, o, start, n ->
            val beat = 60.0 / values.number("bpm") * rate
            val perBar = values.number("beats").toInt().coerceAtLeast(1)
            val accent = values.toggle("accent")
            val sound = values.choice("sound")
            val g = dbToGain(values.number("level"))
            for (f in 0 until n) {
                val p = start + f
                val k = (p / beat).toLong()
                val s = (p - k * beat) / rate
                val high = accent && k % perBar == 0L
                val v = when (sound) {
                    // A short burst of noise: a dry tick.
                    0 -> if (s < 0.006) hashNoise(p) * exp(-s * 900) * (if (high) 1.0 else 0.6) else 0.0
                    1 -> if (s < 0.08) sin(2 * PI * (if (high) 1500.0 else 1000.0) * s) * exp(-s * 40) else 0.0
                    else -> if (s < 0.05) (sin(2 * PI * (if (high) 1200.0 else 800.0) * s) + 0.3 * hashNoise(p)) * exp(-s * 120) else 0.0
                }
                val out = (v * g).toFloat()
                for (c in 0 until input.channels) buf[o + f * input.channels + c] = out
            }
        }
}
