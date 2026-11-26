package net.bitplane.android.resample.fx

import net.bitplane.android.resample.R
import net.bitplane.android.resample.audio.Samples
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Filter shapes from Robert Bristow-Johnson's Audio EQ Cookbook. */
enum class Shape { LowPass, HighPass, BandPass, Notch, Peak, LowShelf, HighShelf }

/** One second-order section's coefficients, normalised so a0 is 1. */
class Biquad(val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double) {
    /** How much it boosts or cuts [hz] at [rate], in dB: |H(e^jw)|. */
    fun gainDb(hz: Double, rate: Int): Double {
        val w = 2 * PI * hz / rate
        val c1 = cos(w)
        val s1 = sin(w)
        val c2 = cos(2 * w)
        val s2 = sin(2 * w)
        val nr = b0 + b1 * c1 + b2 * c2
        val ni = -(b1 * s1 + b2 * s2)
        val dr = 1 + a1 * c1 + a2 * c2
        val di = -(a1 * s1 + a2 * s2)
        return 10 * kotlin.math.log10((nr * nr + ni * ni) / (dr * dr + di * di))
    }

    companion object {
        /** [shape] at [freq] Hz for [rate], with [q] (or shelf slope 1), and [gainDb] for peaks and shelves. */
        fun of(shape: Shape, freq: Double, rate: Int, q: Double = 0.7071, gainDb: Double = 0.0): Biquad {
            // Keep clear of Nyquist, where the maths falls apart.
            val f = freq.coerceIn(1.0, rate * 0.49)
            val w = 2 * PI * f / rate
            val cw = cos(w)
            val sw = sin(w)
            val a = 10.0.pow(gainDb / 40)
            val alpha = sw / (2 * q)
            val (b0, b1, b2, a0, a1, a2) = when (shape) {
                Shape.LowPass -> six((1 - cw) / 2, 1 - cw, (1 - cw) / 2, 1 + alpha, -2 * cw, 1 - alpha)
                Shape.HighPass -> six((1 + cw) / 2, -(1 + cw), (1 + cw) / 2, 1 + alpha, -2 * cw, 1 - alpha)
                Shape.BandPass -> six(alpha, 0.0, -alpha, 1 + alpha, -2 * cw, 1 - alpha)
                Shape.Notch -> six(1.0, -2 * cw, 1.0, 1 + alpha, -2 * cw, 1 - alpha)
                Shape.Peak -> six(1 + alpha * a, -2 * cw, 1 - alpha * a, 1 + alpha / a, -2 * cw, 1 - alpha / a)
                Shape.LowShelf, Shape.HighShelf -> {
                    val s = 2 * sqrt(a) * sw / 2 * sqrt(2.0) // Shelf slope of 1.
                    if (shape == Shape.LowShelf) six(
                        a * ((a + 1) - (a - 1) * cw + s), 2 * a * ((a - 1) - (a + 1) * cw), a * ((a + 1) - (a - 1) * cw - s),
                        (a + 1) + (a - 1) * cw + s, -2 * ((a - 1) + (a + 1) * cw), (a + 1) + (a - 1) * cw - s,
                    ) else six(
                        a * ((a + 1) + (a - 1) * cw + s), -2 * a * ((a - 1) + (a + 1) * cw), a * ((a + 1) + (a - 1) * cw - s),
                        (a + 1) - (a - 1) * cw + s, 2 * ((a - 1) - (a + 1) * cw), (a + 1) - (a - 1) * cw - s,
                    )
                }
            }
            return Biquad(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
        }

        private data class Six(val b0: Double, val b1: Double, val b2: Double, val a0: Double, val a1: Double, val a2: Double)
        private fun six(b0: Double, b1: Double, b2: Double, a0: Double, a1: Double, a2: Double) = Six(b0, b1, b2, a0, a1, a2)

        /**
         * Q values for a Butterworth filter of [order] made of second-order sections: 12 dB per
         * octave per section, flat in the pass band.
         */
        fun butterworth(order: Int): List<Double> = (0 until order / 2).map { k ->
            1 / (2 * cos(PI * (2 * k + 1) / (2 * order)))
        }
    }
}

/**
 * A chain of biquads on every channel, rebuilt from [values] each block so sliders are heard as
 * they move. Direct form 1, in doubles.
 */
class FilterBlock(private val channels: Int, private val design: () -> List<Biquad>) : Block {
    private var sections = design()
    private var state = Array(channels) { DoubleArray(4 * sections.size) }

    override fun process(input: FloatArray, output: FloatArray, count: Int) {
        val next = design()
        if (next.size != sections.size) state = Array(channels) { DoubleArray(4 * next.size) }
        sections = next
        // Indexed loops, not withIndex(): that allocates per section per sample, and this is hot.
        val n = sections.size
        for (c in 0 until channels) {
            val st = state[c]
            for (f in 0 until count) {
                var x = input[f * channels + c].toDouble()
                for (i in 0 until n) {
                    val s = sections[i]
                    val j = i * 4
                    val y = s.b0 * x + s.b1 * st[j] + s.b2 * st[j + 1] - s.a1 * st[j + 2] - s.a2 * st[j + 3]
                    st[j + 1] = st[j]
                    st[j] = x
                    st[j + 3] = st[j + 2]
                    st[j + 2] = y
                    x = y
                }
                output[f * channels + c] = x.toFloat()
            }
        }
    }
}

private fun filtered(input: Samples, design: () -> List<Biquad>) =
    Streamed(input, input.frames) { FilterBlock(input.channels, design) }

private val SLOPES = listOf(R.string.o_slope_12, R.string.o_slope_24, R.string.o_slope_48)
private fun slopeOrder(choice: Int) = 2 shl choice // 2, 4, 8

object HighPass : Effect(
    "high_pass", R.string.fx_high_pass, R.string.fx_high_pass_about, R.array.fx_high_pass_keywords, Category.Filter,
    listOf(
        NumberParam("freq", R.string.p_cutoff, 20.0, 2000.0, 80.0, Units.Hertz, log = true, decimals = 0),
        ChoiceParam("slope", R.string.p_slope, SLOPES, 1),
    ),
    listOf(
        Preset(R.string.pr_rumble, mapOf("freq" to 60.0, "slope" to 1.0)),
        Preset(R.string.pr_voice_clean, mapOf("freq" to 100.0, "slope" to 1.0)),
    ),
) {
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?) = filtered(input) {
        Biquad.butterworth(slopeOrder(values.choice("slope"))).map { q -> Biquad.of(Shape.HighPass, values.number("freq"), rate, q) }
    }
}

object LowPass : Effect(
    "low_pass", R.string.fx_low_pass, R.string.fx_low_pass_about, R.array.fx_low_pass_keywords, Category.Filter,
    listOf(
        NumberParam("freq", R.string.p_cutoff, 100.0, 20000.0, 8000.0, Units.Hertz, log = true, decimals = 0),
        ChoiceParam("slope", R.string.p_slope, SLOPES, 1),
    ),
    listOf(
        Preset(R.string.pr_muffled, mapOf("freq" to 800.0, "slope" to 1.0)),
        Preset(R.string.pr_hiss, mapOf("freq" to 10000.0, "slope" to 1.0)),
    ),
) {
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?) = filtered(input) {
        Biquad.butterworth(slopeOrder(values.choice("slope"))).map { q -> Biquad.of(Shape.LowPass, values.number("freq"), rate, q) }
    }
}

object BandPass : Effect(
    "band_pass", R.string.fx_band_pass, R.string.fx_band_pass_about, R.array.fx_band_pass_keywords, Category.Filter,
    listOf(
        NumberParam("freq", R.string.p_centre, 50.0, 15000.0, 1000.0, Units.Hertz, log = true, decimals = 0),
        NumberParam("width", R.string.p_width_octaves, 0.2, 6.0, 2.0, Units.None, decimals = 1),
    ),
    listOf(Preset(R.string.pr_telephone, mapOf("freq" to 1100.0, "width" to 2.4))),
) {
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?) = filtered(input) {
        val q = q(values.number("width"))
        // Two in a row for steeper sides.
        List(2) { Biquad.of(Shape.BandPass, values.number("freq"), rate, q) }
    }
}

/** Q for a band [octaves] wide. */
private fun q(octaves: Double): Double {
    val p = 2.0.pow(octaves)
    return sqrt(p) / (p - 1)
}

object Notch : Effect(
    "notch", R.string.fx_notch, R.string.fx_notch_about, R.array.fx_notch_keywords, Category.Filter,
    listOf(
        NumberParam("freq", R.string.p_frequency, 20.0, 15000.0, 50.0, Units.Hertz, log = true, decimals = 1),
        NumberParam("q", R.string.p_narrowness, 1.0, 50.0, 10.0, Units.None, log = true, decimals = 1),
        ToggleParam("harmonics", R.string.p_harmonics, true),
    ),
    listOf(
        Preset(R.string.pr_hum_50, mapOf("freq" to 50.0, "q" to 10.0, "harmonics" to 1.0)),
        Preset(R.string.pr_hum_60, mapOf("freq" to 60.0, "q" to 10.0, "harmonics" to 1.0)),
    ),
) {
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?) = filtered(input) {
        val f = values.number("freq")
        // Mains hum has overtones; take out the first few with it.
        val count = if (values.toggle("harmonics")) 5 else 1
        (1..count).map { h -> f * h }.filter { it < rate * 0.45 }
            .map { Biquad.of(Shape.Notch, it, rate, values.number("q")) }
    }
}

object BassTreble : Effect(
    "bass_treble", R.string.fx_bass_treble, R.string.fx_bass_treble_about, R.array.fx_bass_treble_keywords, Category.Filter,
    listOf(
        NumberParam("bass", R.string.p_bass, -15.0, 15.0, 0.0, Units.Decibels),
        NumberParam("treble", R.string.p_treble, -15.0, 15.0, 0.0, Units.Decibels),
    ),
    listOf(
        Preset(R.string.pr_more_bass, mapOf("bass" to 6.0, "treble" to 0.0)),
        Preset(R.string.pr_brighter, mapOf("bass" to 0.0, "treble" to 5.0)),
        Preset(R.string.pr_warmer, mapOf("bass" to 3.0, "treble" to -3.0)),
    ),
) {
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?) = filtered(input) {
        listOf(
            Biquad.of(Shape.LowShelf, 150.0, rate, gainDb = values.number("bass")),
            Biquad.of(Shape.HighShelf, 4000.0, rate, gainDb = values.number("treble")),
        )
    }
}

/** The graphic EQ's bands, in Hz. */
val EQ_BANDS = listOf(31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000)
private val EQ_LABELS = listOf(
    R.string.eq_31, R.string.eq_62, R.string.eq_125, R.string.eq_250, R.string.eq_500,
    R.string.eq_1k, R.string.eq_2k, R.string.eq_4k, R.string.eq_8k, R.string.eq_16k,
)

private fun eq(vararg db: Double) = EQ_BANDS.withIndex().associate { (i, f) -> "b$f" to db[i] }

object GraphicEq : Effect(
    "graphic_eq", R.string.fx_graphic_eq, R.string.fx_graphic_eq_about, R.array.fx_graphic_eq_keywords, Category.Filter,
    EQ_BANDS.mapIndexed { i, f -> NumberParam("b$f", EQ_LABELS[i], -12.0, 12.0, 0.0, Units.Decibels) },
    listOf(
        Preset(R.string.pr_voice_clarity, eq(-6.0, -3.0, -1.0, -2.0, 0.0, 1.0, 3.0, 3.0, 2.0, 0.0)),
        Preset(R.string.pr_more_bass, eq(5.0, 5.0, 3.0, 1.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)),
        Preset(R.string.pr_radio, eq(-12.0, -12.0, -6.0, 0.0, 2.0, 4.0, 2.0, 0.0, -8.0, -12.0)),
        Preset(R.string.pr_loudness, eq(5.0, 4.0, 2.0, 0.0, -1.0, 0.0, 0.0, 1.0, 3.0, 4.0)),
    ),
) {
    override val bands = true

    // An octave apart, Q a touch under 1.5 so neighbours blend without a dip between.
    // Every band always, flat ones too, so moving one from 0 doesn't reset the others' state.
    private fun sections(values: Values, rate: Int) =
        EQ_BANDS.filter { it < rate * 0.45 }.map { f -> Biquad.of(Shape.Peak, f.toDouble(), rate, 1.4, values.number("b$f")) }

    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?) = filtered(input) { sections(values, rate) }

    override fun response(values: Values, rate: Int, hz: Double) = sections(values, rate).sumOf { it.gainDb(hz, rate) }
}
