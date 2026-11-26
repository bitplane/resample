package net.bitplane.android.resample.fx

import net.bitplane.android.resample.R
import net.bitplane.android.resample.audio.Samples
import net.bitplane.android.resample.audio.readClipped
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Takes out what's in the middle of a stereo mix, usually the lead vocal, by subtracting one side
 * from the other, then puts the bass back (it's usually in the middle too, and wanted). Leaves
 * mono alone: there's nothing to subtract.
 */
object RemoveVocals : Effect(
    "remove_vocals", R.string.fx_remove_vocals, R.string.fx_remove_vocals_about, R.array.fx_remove_vocals_keywords, Category.Channels,
    listOf(
        NumberParam("strength", R.string.p_strength, 0.0, 100.0, 100.0, Units.Percent, decimals = 0),
        NumberParam("bass", R.string.p_keep_bass, 0.0, 400.0, 150.0, Units.Hertz, decimals = 0),
    ),
) {
    override fun info(analysis: Any?, rate: Int, channels: Int) = if (channels != 2) Info(R.string.info_needs_stereo) else null

    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?): Samples {
        if (input.channels != 2) return input
        return Streamed(input, input.frames) {
            val bassFilter = FilterBlock(1) {
                val f = values.number("bass").coerceAtLeast(20.0)
                Biquad.butterworth(4).map { q -> Biquad.of(Shape.LowPass, f, rate, q) }
            }
            var mid = FloatArray(0)
            var low = FloatArray(0)
            Block { inBuf, outBuf, count ->
                if (mid.size < count) {
                    mid = FloatArray(count)
                    low = FloatArray(count)
                }
                for (f in 0 until count) mid[f] = (inBuf[2 * f] + inBuf[2 * f + 1]) / 2
                bassFilter.process(mid, low, count)
                val s = (values.number("strength") / 100).toFloat()
                val keepBass = values.number("bass") > 0
                for (f in 0 until count) {
                    val l = inBuf[2 * f]
                    val r = inBuf[2 * f + 1]
                    val side = (l - r) / 2
                    val bass = if (keepBass) low[f] else 0f
                    outBuf[2 * f] = l * (1 - s) + (side + bass) * s
                    outBuf[2 * f + 1] = r * (1 - s) + (-side + bass) * s
                }
            }
        }
    }
}

object Repeat : Effect(
    "repeat", R.string.fx_repeat, R.string.fx_repeat_about, R.array.fx_repeat_keywords, Category.TimePitch,
    listOf(NumberParam("times", R.string.p_times, 2.0, 50.0, 2.0, Units.None, decimals = 0)),
) {
    override val kind = Kind.Resize

    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?): Samples {
        val times = values.number("times").toLong().coerceAtLeast(1)
        return object : Samples, RandomAccess {
            override val channels = input.channels
            override val frames = input.frames * times

            override fun read(start: Long, count: Int, out: FloatArray, offset: Int) =
                readClipped(start, count, out, offset) { from, n, at ->
                    var f = from
                    var done = 0
                    while (done < n) {
                        val within = f % input.frames
                        val m = minOf((n - done).toLong(), input.frames - within).toInt()
                        input.read(within, m, out, at + done * channels)
                        done += m
                        f += m
                    }
                }
        }
    }
}

object Invert : Effect(
    "invert", R.string.fx_invert, R.string.fx_invert_about, R.array.fx_invert_keywords, Category.Channels,
) {
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?) =
        Mapped(input) { buf, o, _, n -> for (i in o until o + n * input.channels) buf[i] = -buf[i] }
}

/** A level as a fraction: 0% is silence. Shaped in decibels it'd never get there, so stop at -60. */
private fun fadeLevel(from: Double, to: Double, t: Double, shape: Int): Double = when (shape) {
    0 -> from + (to - from) * t
    1 -> from + (to - from) * (0.5 - 0.5 * cos(PI * t))
    else -> {
        // Even in loudness: a straight line in decibels.
        // Silence counts as -60 dB, inaudible, with the very end exact.
        fun db(v: Double) = if (v <= 0.001) -60.0 else 20 * kotlin.math.log10(v)
        when {
            t <= 0 -> from
            t >= 1 -> to
            else -> 10.0.pow((db(from) + (db(to) - db(from)) * t) / 20)
        }
    }
}

object AdjustableFade : Effect(
    "adjustable_fade", R.string.fx_adjustable_fade, R.string.fx_adjustable_fade_about, R.array.fx_adjustable_fade_keywords, Category.Volume,
    listOf(
        NumberParam("from", R.string.p_start_level, 0.0, 200.0, 100.0, Units.Percent, decimals = 0),
        NumberParam("to", R.string.p_end_level, 0.0, 200.0, 25.0, Units.Percent, decimals = 0),
        ChoiceParam("shape", R.string.p_shape, listOf(R.string.o_linear, R.string.o_smooth, R.string.o_even_loudness), 2),
    ),
    listOf(
        Preset(R.string.pr_duck, mapOf("from" to 100.0, "to" to 25.0, "shape" to 2.0)),
        Preset(R.string.pr_unduck, mapOf("from" to 25.0, "to" to 100.0, "shape" to 2.0)),
    ),
) {
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?) =
        Mapped(input) { buf, o, start, n ->
            val from = values.number("from") / 100
            val to = values.number("to") / 100
            val shape = values.choice("shape")
            val len = maxOf(1L, input.frames - 1).toDouble()
            for (f in 0 until n) {
                val g = fadeLevel(from, to, (start + f) / len, shape).toFloat()
                for (c in 0 until input.channels) buf[o + f * input.channels + c] *= g
            }
        }
}

/**
 * The fade at the end of a record: the level falls smoothly while a low-pass closes in, so the top
 * goes first, as it does when a band plays out or walks away.
 */
object StudioFadeOut : Effect(
    "studio_fade", R.string.fx_studio_fade, R.string.fx_studio_fade_about, R.array.fx_studio_fade_keywords, Category.Volume,
) {
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?) =
        Streamed(input, input.frames) {
            val ch = input.channels
            val state = Array(ch) { DoubleArray(4) }
            var n = 0L
            var filter = Biquad.of(Shape.LowPass, 20000.0, rate)
            Block { inBuf, outBuf, count ->
                val len = maxOf(1L, input.frames - 1).toDouble()
                for (f in 0 until count) {
                    val t = ((n + f) / len).coerceIn(0.0, 1.0)
                    // New coefficients every 32 frames is smooth enough.
                    if ((n + f) % 32 == 0L) filter = Biquad.of(Shape.LowPass, 20000 * (100.0 / 20000).pow(t * t), rate)
                    val g = (0.5 + 0.5 * cos(PI * t)).pow(1.5)
                    for (c in 0 until ch) {
                        val st = state[c]
                        val x = inBuf[f * ch + c].toDouble()
                        val y = filter.b0 * x + filter.b1 * st[0] + filter.b2 * st[1] - filter.a1 * st[2] - filter.a2 * st[3]
                        st[1] = st[0]; st[0] = x; st[3] = st[2]; st[2] = y
                        outBuf[f * ch + c] = (y * g).toFloat()
                    }
                }
                n += count
            }
        }
}

/**
 * Paul Nasca's extreme stretch: long windows of the sound, their phases scrambled, laid over each
 * other at a fraction of the speed. Turns a second into a slowly breathing minute.
 */
class PaulStretched(private val input: Samples, private val stretch: Double, window: Int) : Samples {
    override val channels = input.channels
    override val frames = (input.frames * stretch).toLong()
    private val size = window
    private val hop = size / 4
    private val fft = Fft(size)
    private val win = DoubleArray(size) { 0.5 - 0.5 * cos(2 * PI * it / size) }
    private val ola = Array(channels) { DoubleArray(size) }
    private val history = FloatArray(HISTORY * channels)
    private var made = 0L
    private var slice = 0L
    private val seg = FloatArray(size * channels)
    private val re = DoubleArray(size)
    private val im = DoubleArray(size)

    override fun read(start: Long, count: Int, out: FloatArray, offset: Int) =
        readClipped(start, count, out, offset) { from, n, at ->
            synchronized(this) {
                if (from < made - HISTORY) {
                    made = 0
                    slice = 0
                    ola.forEach { it.fill(0.0) }
                }
                for (i in 0 until n) {
                    while (made <= from + i) step()
                    val h = ((from + i) % HISTORY).toInt()
                    for (c in 0 until channels) out[at + i * channels + c] = history[h * channels + c]
                }
            }
        }

    private fun step() {
        // Output slice k starts at (k - 3) hops, so the first finished hop is k = 3.
        val outStart = (slice - 3) * hop
        val inPos = (outStart / stretch).toLong()
        input.read(inPos, size, seg)
        for (c in 0 until channels) {
            var energy = 0.0
            for (i in 0 until size) {
                re[i] = seg[i * channels + c] * win[i]
                im[i] = 0.0
                energy += re[i] * re[i]
            }
            fft.transform(re, im)
            // Same random phases for every channel, so stereo stays put.
            for (b in 0..size / 2) {
                val mag = kotlin.math.hypot(re[b], im[b])
                val phase = PI * (hashNoise(slice * size + b) + 1)
                re[b] = mag * cos(phase)
                im[b] = mag * sin(phase)
                if (b in 1 until size / 2) {
                    re[size - b] = re[b]
                    im[size - b] = -im[b]
                }
            }
            im[0] = 0.0
            im[size / 2] = 0.0
            fft.transform(re, im, inverse = true)
            var outEnergy = 0.0
            for (i in 0 until size) {
                re[i] = re[i] / size * win[i]
                outEnergy += re[i] * re[i]
            }
            // Keep the level: scrambled phases spread the energy differently.
            val scale = if (outEnergy > 0) sqrt(energy / outEnergy) else 0.0
            val o = ola[c]
            // Hann in and out at 75% overlap adds up to 1.5.
            for (i in 0 until size) o[i] += re[i] * scale / 1.5
        }
        if (outStart >= 0) {
            for (i in 0 until hop) {
                val h = ((made + i) % HISTORY).toInt()
                for (c in 0 until channels) history[h * channels + c] = ola[c][i].toFloat()
            }
            made += hop
        }
        for (c in 0 until channels) {
            val o = ola[c]
            o.copyInto(o, 0, hop, size)
            o.fill(0.0, size - hop, size)
        }
        slice++
    }

    private companion object {
        const val HISTORY = 65536
    }
}

object Paulstretch : Effect(
    "paulstretch", R.string.fx_paulstretch, R.string.fx_paulstretch_about, R.array.fx_paulstretch_keywords, Category.TimePitch,
    listOf(
        NumberParam("stretch", R.string.p_stretch, 1.5, 50.0, 8.0, Units.None, log = true, decimals = 1),
        NumberParam("window", R.string.p_window, 0.05, 1.0, 0.25, Units.Seconds, log = true, decimals = 2),
    ),
    listOf(Preset(R.string.pr_ambient, mapOf("stretch" to 20.0, "window" to 0.5))),
) {
    override val kind = Kind.Resize

    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?): Samples {
        // The window, to a power of two.
        val want = values.number("window") * rate
        var size = 256
        while (size * 2 <= want) size *= 2
        if (want / size > 1.41) size *= 2
        return PaulStretched(input, values.number("stretch"), size)
    }
}

