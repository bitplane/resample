package net.bitplane.android.resample.fx

import net.bitplane.android.resample.R
import net.bitplane.android.resample.audio.Samples
import net.bitplane.android.resample.audio.readClipped
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/** Mixing channels down to one: both (by a balance), or just the left or right. */
object ToMono : Effect(
    "to_mono", R.string.fx_to_mono, R.string.fx_to_mono_about, R.array.fx_to_mono_keywords, Category.Channels,
    listOf(
        ChoiceParam("take", R.string.p_take, listOf(R.string.o_both_mixed, R.string.o_left_only, R.string.o_right_only)),
        NumberParam("balance", R.string.p_balance, -100.0, 100.0, 0.0, Units.Percent, decimals = 0),
    ),
) {
    override val kind = Kind.Format

    override fun shows(p: Param, selection: Boolean, values: Values) = p.id != "balance" || values.choice("take") == 0

    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?): Samples {
        val ch = input.channels
        return object : Samples, RandomAccess {
            override val channels = 1
            override val frames = input.frames
            private var buf = FloatArray(0)
            override fun read(start: Long, count: Int, out: FloatArray, offset: Int) = synchronized(this) {
                if (buf.size < count * ch) buf = FloatArray(count * ch)
                input.read(start, count, buf)
                val take = values.choice("take")
                // Balance -100% is all left, +100% all right, 0 an even mix.
                val b = (values.number("balance") / 100).toFloat()
                for (f in 0 until count) {
                    out[offset + f] = when {
                        ch == 1 -> buf[f]
                        take == 1 -> buf[f * ch]
                        take == 2 -> buf[f * ch + 1]
                        ch == 2 -> buf[f * 2] * (1 - b) / 2 + buf[f * 2 + 1] * (1 + b) / 2
                        else -> (0 until ch).sumOf { buf[f * ch + it].toDouble() }.toFloat() / ch
                    }
                }
            }
        }
    }
}

/** Flips the waveform: + becomes -. On both channels, or one, which is the start of many tricks. */
object Invert : Effect(
    "invert", R.string.fx_invert, R.string.fx_invert_about, R.array.fx_invert_keywords, Category.Channels,
    listOf(ChoiceParam("channels", R.string.p_channels_which, listOf(R.string.o_both, R.string.o_left_only, R.string.o_right_only))),
) {
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?) =
        Mapped(input) { buf, o, _, n ->
            val ch = input.channels
            val which = values.choice("channels")
            for (f in 0 until n) for (c in 0 until ch) {
                if (which == 0 || ch == 1 || which - 1 == c) buf[o + f * ch + c] = -buf[o + f * ch + c]
            }
        }
}

/**
 * Stereo as middle (left plus right) and sides (left minus right), each turned up or down, then
 * back. The middle at nothing takes out whatever's in both channels alike: a centred voice, or noise
 * picked up the same on both. The sides at nothing makes it mono; above 100% it widens.
 */
object MidSide : Effect(
    "mid_side", R.string.fx_mid_side, R.string.fx_mid_side_about, R.array.fx_mid_side_keywords, Category.Channels,
    listOf(
        NumberParam("mid", R.string.p_middle, 0.0, 200.0, 100.0, Units.Percent, decimals = 0),
        NumberParam("side", R.string.p_sides, 0.0, 200.0, 100.0, Units.Percent, decimals = 0),
    ),
    listOf(
        Preset(R.string.pr_remove_centre, mapOf("mid" to 0.0, "side" to 100.0)),
        Preset(R.string.pr_remove_sides, mapOf("mid" to 100.0, "side" to 0.0)),
        Preset(R.string.pr_wider, mapOf("mid" to 100.0, "side" to 160.0)),
        Preset(R.string.pr_narrower, mapOf("mid" to 100.0, "side" to 50.0)),
    ),
) {
    override fun info(analysis: Any?, rate: Int, channels: Int) = if (channels != 2) Info(R.string.info_needs_stereo) else null

    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?): Samples {
        if (input.channels != 2) return input
        return Mapped(input) { buf, o, _, n ->
            val m = (values.number("mid") / 100).toFloat()
            val s = (values.number("side") / 100).toFloat()
            for (f in 0 until n) {
                val l = buf[o + 2 * f]
                val r = buf[o + 2 * f + 1]
                val mid = (l + r) / 2 * m
                val side = (l - r) / 2 * s
                buf[o + 2 * f] = mid + side
                buf[o + 2 * f + 1] = mid - side
            }
        }
    }
}

/** Equal-power panning: the overall level holds steady as the sound moves across. */
object Pan : Effect(
    "pan", R.string.fx_pan, R.string.fx_pan_about, R.array.fx_pan_keywords, Category.Channels,
    listOf(NumberParam("pan", R.string.p_pan, -100.0, 100.0, 0.0, Units.Percent, decimals = 0)),
) {
    override fun info(analysis: Any?, rate: Int, channels: Int) = if (channels != 2) Info(R.string.info_needs_stereo) else null

    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?): Samples {
        if (input.channels != 2) return input
        return Mapped(input) { buf, o, _, n ->
            // At the centre both sides are untouched; moving one way fades the other side out.
            val p = values.number("pan") / 100
            val angle = (p + 1) * PI / 4
            val l = (cos(angle) * sqrt(2.0)).coerceAtMost(1.0).toFloat()
            val r = (sin(angle) * sqrt(2.0)).coerceAtMost(1.0).toFloat()
            for (f in 0 until n) {
                buf[o + 2 * f] *= l
                buf[o + 2 * f + 1] *= r
            }
        }
    }
}

/** How well one channel cancels the other: the gain and offset to use, and how much it takes out. */
class ChannelMatch(val gain: Double, val lag: Int, val cancelsDb: Double)

/**
 * One channel minus some of the other, in both channels. With a second mic picking up only the
 * noise (a fan, traffic, a hum), what's common to both cancels and what's only in the first stays.
 * Match automatically finds the amount and the small time offset between the mics by
 * cross-correlation.
 */
object SubtractChannels : Effect(
    "subtract", R.string.fx_subtract, R.string.fx_subtract_about, R.array.fx_subtract_keywords, Category.Channels,
    listOf(
        ChoiceParam("order", R.string.p_subtract_order, listOf(R.string.o_left_minus_right, R.string.o_right_minus_left)),
        ToggleParam("auto", R.string.p_match_automatically, true),
        NumberParam("amount", R.string.p_amount, 0.0, 200.0, 100.0, Units.Percent, decimals = 0),
        NumberParam("delay", R.string.p_offset, -20.0, 20.0, 0.0, Units.Milliseconds, decimals = 2),
    ),
) {
    private const val MAX_LAG_MS = 20.0

    override val analyses = true
    override fun analysisKey(values: Values) = values.choice("order")
    override fun shows(p: Param, selection: Boolean, values: Values) =
        (p.id != "amount" && p.id != "delay") || !values.toggle("auto")

    /**
     * The gain g and lag d minimising the energy of a[n] - g b[n + d], over up to ten seconds from
     * the middle: the lag from the cross-correlation's peak (by FFT), the gain by least squares.
     */
    override fun analyse(input: Samples, rate: Int, values: Values, progress: (Float) -> Unit, cancelled: () -> Boolean): Any? {
        if (input.channels != 2) return null
        val first = values.choice("order")
        val maxLag = (MAX_LAG_MS / 1000 * rate).toInt()
        val n = minOf(input.frames, 10L * rate).toInt()
        val start = (input.frames - n) / 2
        var size = 1
        while (size < n + 2 * maxLag) size *= 2
        val buf = FloatArray(n * 2)
        input.read(start, n, buf)
        val ar = DoubleArray(size)
        val ai = DoubleArray(size)
        val br = DoubleArray(size)
        val bi = DoubleArray(size)
        var ea = 0.0
        var eb = 0.0
        for (i in 0 until n) {
            val a = buf[2 * i + first].toDouble()
            val b = buf[2 * i + 1 - first].toDouble()
            ar[i] = a
            br[i] = b
            ea += a * a
            eb += b * b
        }
        if (cancelled()) return null
        progress(0.3f)
        val fft = Fft(size)
        fft.transform(ar, ai)
        fft.transform(br, bi)
        // Cross-correlation: A times B's conjugate, back again. That puts the sum of a[n] b[n - d] at
        // entry d, so the sum of a[n] b[n + d] that's wanted is at entry -d.
        for (k in 0 until size) {
            val re = ar[k] * br[k] + ai[k] * bi[k]
            val im = ai[k] * br[k] - ar[k] * bi[k]
            ar[k] = re
            ai[k] = -im
        }
        fft.transform(ar, ai)
        progress(0.8f)
        var best = 0
        var bestValue = 0.0
        for (d in -maxLag..maxLag) {
            val v = ar[(size - d) % size] / size
            if (abs(v) > abs(bestValue)) {
                bestValue = v
                best = d
            }
        }
        if (eb <= 0) return ChannelMatch(0.0, 0, 0.0)
        val gain = bestValue / eb
        val left = maxOf(ea - bestValue * bestValue / eb, 1e-20)
        return ChannelMatch(gain, best, 10 * log10(left / maxOf(ea, 1e-20)))
    }

    override fun info(analysis: Any?, rate: Int, channels: Int): Info? {
        if (channels != 2) return Info(R.string.info_needs_stereo)
        val m = analysis as? ChannelMatch ?: return null
        return Info(R.string.info_subtract_match, m.gain * 100, m.lag * 1000.0 / rate, -m.cancelsDb)
    }

    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?): Samples {
        if (input.channels != 2) return input
        val match = analysis as? ChannelMatch
        val first = values.choice("order")
        val maxLag = (MAX_LAG_MS / 1000 * rate).toInt()
        return object : Samples, RandomAccess {
            override val channels = 2
            override val frames = input.frames
            private var buf = FloatArray(0)

            override fun read(start: Long, count: Int, out: FloatArray, offset: Int) =
                readClipped(start, count, out, offset) { from, n, at ->
                    synchronized(this) {
                        val auto = values.toggle("auto") && match != null
                        val g = if (auto) match!!.gain.toFloat() else (values.number("amount") / 100).toFloat()
                        val lag = if (auto) match!!.lag else (values.number("delay") / 1000 * rate).toInt().coerceIn(-maxLag, maxLag)
                        // Read enough either side for the other channel's offset.
                        val span = n + 2 * maxLag
                        if (buf.size < span * 2) buf = FloatArray(span * 2)
                        input.read(from - maxLag, span, buf)
                        for (i in 0 until n) {
                            val a = buf[(i + maxLag) * 2 + first]
                            val b = buf[(i + maxLag + lag) * 2 + 1 - first]
                            val v = a - g * b
                            out[at + 2 * i] = v
                            out[at + 2 * i + 1] = v
                        }
                    }
                }
        }
    }
}
