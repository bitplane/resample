package net.bitplane.android.resample.fx

import net.bitplane.android.resample.R
import net.bitplane.android.resample.audio.MinMax
import net.bitplane.android.resample.audio.Samples
import net.bitplane.android.resample.audio.Wraps
import net.bitplane.android.resample.audio.readClipped
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/** An in-place radix-2 FFT of size [n], a power of two. */
class Fft(val n: Int) {
    private val bits = Integer.numberOfTrailingZeros(n)
    private val cos = DoubleArray(n / 2) { cos(2 * PI * it / n) }
    private val sin = DoubleArray(n / 2) { -kotlin.math.sin(2 * PI * it / n) }
    private val reverse = IntArray(n) { Integer.reverse(it) ushr (32 - bits) }

    init {
        require(n > 1 && n and (n - 1) == 0) { "FFT of $n" }
    }

    /** Forward transform of ([re], [im]); [inverse] for the inverse, unscaled. */
    fun transform(re: DoubleArray, im: DoubleArray, inverse: Boolean = false) {
        for (i in 0 until n) {
            val j = reverse[i]
            if (j > i) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        var size = 2
        while (size <= n) {
            val half = size / 2
            val step = n / size
            var start = 0
            while (start < n) {
                for (k in 0 until half) {
                    val wr = cos[k * step]
                    val wi = if (inverse) -sin[k * step] else sin[k * step]
                    val a = start + k
                    val b = a + half
                    val tr = re[b] * wr - im[b] * wi
                    val ti = re[b] * wi + im[b] * wr
                    re[b] = re[a] - tr
                    im[b] = im[a] - ti
                    re[a] += tr
                    im[a] += ti
                }
                start += size
            }
            size *= 2
        }
    }
}

/**
 * What noise reduction knows of the noise: its average magnitude per frequency bin, and how much it
 * heard. [estimated] if it was worked out from the audio rather than learned from a selection.
 */
class NoiseProfile(val magnitudes: DoubleArray, val frames: Long, val estimated: Boolean = false)

private const val NR_SIZE = 2048
private const val NR_HOP = NR_SIZE / 4

/** A periodic Hann window's square root: applied going in and coming out, the pair sums flat at 75% overlap. */
private val NR_WINDOW = DoubleArray(NR_SIZE) { sqrt(0.5 - 0.5 * cos(2 * PI * it / NR_SIZE)) }

/**
 * Spectral noise gate: per frequency bin, anything not clearly above the learned noise is turned
 * down by the reduction amount. Gains are smoothed across neighbouring bins and held a little
 * over time, which keeps the leftover noise from warbling ("musical noise"). Output is
 * [NR_SIZE] frames late.
 */
class NoiseBlock(private val channels: Int, private val profile: NoiseProfile, private val values: Values) : Block {
    private val fft = Fft(NR_SIZE)
    private val bins = NR_SIZE / 2 + 1
    private val inRing = Array(channels) { DoubleArray(NR_SIZE) }
    private val ola = Array(channels) { DoubleArray(NR_SIZE) }
    private val ready = Array(channels) { DoubleArray(NR_HOP) }
    private val held = Array(channels) { DoubleArray(bins) { 1.0 } }
    private val re = DoubleArray(NR_SIZE)
    private val im = DoubleArray(NR_SIZE)
    private val gain = DoubleArray(bins)
    private val smooth = DoubleArray(bins)
    private var fill = 0

    override fun process(input: FloatArray, output: FloatArray, count: Int) {
        for (f in 0 until count) {
            for (c in 0 until channels) {
                val ring = inRing[c]
                ring[NR_SIZE - NR_HOP + fill] = input[f * channels + c].toDouble()
                output[f * channels + c] = ready[c][fill].toFloat()
            }
            if (++fill == NR_HOP) {
                fill = 0
                for (c in 0 until channels) frame(c)
            }
        }
    }

    private fun frame(c: Int) {
        val floor = 10.0.pow(-values.number("reduction") / 20)
        val k = 10.0.pow(values.number("sensitivity") / 20)
        val spread = values.number("smoothing").toInt()
        val ring = inRing[c]
        for (i in 0 until NR_SIZE) {
            re[i] = ring[i] * NR_WINDOW[i]
            im[i] = 0.0
        }
        fft.transform(re, im)
        val noise = profile.magnitudes
        for (b in 0 until bins) {
            val mag = hypot(re[b], im[b])
            val n = noise[b] * k
            // Smoothly from the floor (at or under the noise) to 1 (well above it).
            val snr = if (n > 0) mag / n else 100.0
            gain[b] = when {
                snr <= 1 -> floor
                snr >= 2 -> 1.0
                else -> floor + (1 - floor) * (snr - 1)
            }
        }
        // Across frequency: average with neighbours.
        for (b in 0 until bins) {
            var sum = 0.0
            var cnt = 0
            for (d in -spread..spread) {
                val j = b + d
                if (j in 0 until bins) {
                    sum += gain[j]
                    cnt++
                }
            }
            smooth[b] = sum / cnt
        }
        // Over time: open at once, close gradually.
        val h = held[c]
        for (b in 0 until bins) {
            h[b] = max(smooth[b], h[b] * 0.6 + smooth[b] * 0.4)
            val g = h[b]
            re[b] *= g
            im[b] *= g
            if (b in 1 until NR_SIZE / 2) {
                re[NR_SIZE - b] = re[b]
                im[NR_SIZE - b] = -im[b]
            }
        }
        fft.transform(re, im, inverse = true)
        // Overlap-add; sqrt-Hann in and out at 75% overlap sums to 2, and the inverse FFT is unscaled.
        val o = ola[c]
        val scale = 1.0 / NR_SIZE / 2
        for (i in 0 until NR_SIZE) o[i] += re[i] * NR_WINDOW[i] * scale
        o.copyInto(ready[c], 0, 0, NR_HOP)
        o.copyInto(o, 0, NR_HOP, NR_SIZE)
        o.fill(0.0, NR_SIZE - NR_HOP, NR_SIZE)
        ring.copyInto(ring, 0, NR_HOP, NR_SIZE)
    }

    companion object {
        /** The average magnitude spectrum of [input], all channels together. */
        fun learn(input: Samples, cancelled: () -> Boolean): NoiseProfile? {
            val fft = Fft(NR_SIZE)
            val bins = NR_SIZE / 2 + 1
            val sum = DoubleArray(bins)
            val ch = input.channels
            val buf = FloatArray(NR_SIZE * ch)
            val re = DoubleArray(NR_SIZE)
            val im = DoubleArray(NR_SIZE)
            var frames = 0
            var at = 0L
            do {
                if (cancelled()) return null
                input.read(at, NR_SIZE, buf)
                for (c in 0 until ch) {
                    for (i in 0 until NR_SIZE) {
                        re[i] = buf[i * ch + c] * NR_WINDOW[i]
                        im[i] = 0.0
                    }
                    fft.transform(re, im)
                    for (b in 0 until bins) sum[b] += hypot(re[b], im[b])
                    frames++
                }
                at += NR_HOP
            } while (at + NR_SIZE <= input.frames)
            return NoiseProfile(DoubleArray(bins) { sum[it] / frames }, input.frames)
        }

        /**
         * Estimates the noise from [input] itself, by minimum statistics: in each frequency bin, the
         * level it falls to in its quietest tenth of moments, which in speech or music is the gaps,
         * where only noise is left. Scaled up by how far noise's own quiet moments fall below its
         * average. Looks at up to 1500 frames spread through the audio, so it's quick on long files.
         */
        fun estimate(input: Samples, progress: (Float) -> Unit, cancelled: () -> Boolean): NoiseProfile? {
            val fft = Fft(NR_SIZE)
            val bins = NR_SIZE / 2 + 1
            val ch = input.channels
            val count = ((input.frames - NR_SIZE) / NR_HOP + 1).coerceIn(1, 1500).toInt()
            val step = maxOf(1L, (input.frames - NR_SIZE) / count)
            val mags = Array(bins) { DoubleArray(count) }
            val buf = FloatArray(NR_SIZE * ch)
            val re = DoubleArray(NR_SIZE)
            val im = DoubleArray(NR_SIZE)
            for (k in 0 until count) {
                if (cancelled()) return null
                input.read(k * step, NR_SIZE, buf)
                for (i in 0 until NR_SIZE) {
                    var v = 0.0
                    for (c in 0 until ch) v += buf[i * ch + c]
                    re[i] = v / ch * NR_WINDOW[i]
                    im[i] = 0.0
                }
                fft.transform(re, im)
                for (b in 0 until bins) mags[b][k] = hypot(re[b], im[b])
                if (k % 50 == 0) progress(k.toFloat() / count)
            }
            // Noise's magnitudes are Rayleigh distributed: its 10th percentile is 0.37 of its mean.
            val profile = DoubleArray(bins) { b ->
                val sorted = mags[b].sortedArray()
                sorted[(count - 1) / 10] / 0.37
            }
            return NoiseProfile(profile, input.frames, estimated = true)
        }
    }
}

object NoiseReduction : Effect(
    "noise_reduction", R.string.fx_noise_reduction, R.string.fx_noise_reduction_about, R.array.fx_noise_reduction_keywords, Category.Repair,
    listOf(
        NumberParam("reduction", R.string.p_reduction, 3.0, 40.0, 12.0, Units.Decibels),
        NumberParam("sensitivity", R.string.p_sensitivity, 0.0, 12.0, 4.0, Units.Decibels),
        NumberParam("smoothing", R.string.p_smoothing, 0.0, 8.0, 3.0, Units.None, decimals = 0),
    ),
    listOf(
        Preset(R.string.pr_gentle, mapOf("reduction" to 8.0, "sensitivity" to 3.0, "smoothing" to 4.0)),
        Preset(R.string.pr_strong, mapOf("reduction" to 24.0, "sensitivity" to 6.0, "smoothing" to 3.0)),
    ),
) {
    override val learns = true

    /** Until something's learned, the noise is estimated from the audio itself. */
    override val analyses = true

    override fun learn(input: Samples, rate: Int, cancelled: () -> Boolean) = NoiseBlock.learn(input, cancelled)

    override fun analyse(input: Samples, rate: Int, values: Values, progress: (Float) -> Unit, cancelled: () -> Boolean) =
        NoiseBlock.estimate(input, progress, cancelled)

    override fun info(analysis: Any?, rate: Int, channels: Int): Info {
        val p = analysis as? NoiseProfile ?: return Info(R.string.info_learn_noise)
        return if (p.estimated) Info(R.string.info_estimated_noise) else Info(R.string.info_learned_noise, p.frames.toDouble() / rate)
    }

    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?): Samples {
        val profile = analysis as? NoiseProfile ?: return input
        return Streamed(input, input.frames, latency = NR_SIZE) { NoiseBlock(input.channels, profile, values) }
    }
}

object DcOffset : Effect(
    "dc_offset", R.string.fx_dc_offset, R.string.fx_dc_offset_about, R.array.fx_dc_offset_keywords, Category.Repair,
) {
    override val analyses = true

    /** Each channel's average. */
    override fun analyse(input: Samples, rate: Int, values: Values, progress: (Float) -> Unit, cancelled: () -> Boolean): Any? {
        val ch = input.channels
        val sums = DoubleArray(ch)
        val chunk = 16384
        val buf = FloatArray(chunk * ch)
        var at = 0L
        while (at < input.frames) {
            if (cancelled()) return null
            val n = minOf(input.frames - at, chunk.toLong()).toInt()
            input.read(at, n, buf)
            for (i in 0 until n) for (c in 0 until ch) sums[c] += buf[i * ch + c]
            at += n
            progress(at.toFloat() / input.frames)
        }
        return DoubleArray(ch) { if (input.frames > 0) sums[it] / input.frames else 0.0 }
    }

    override fun info(analysis: Any?, rate: Int, channels: Int): Info? {
        val means = analysis as? DoubleArray ?: return null
        val worst = means.maxOfOrNull { abs(it) } ?: 0.0
        return if (worst < 1e-5) Info(R.string.info_no_dc) else Info(R.string.info_dc, 20 * log10(worst))
    }

    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?): Samples {
        val means = analysis as? DoubleArray ?: return input
        return Mapped(input) { buf, o, _, n ->
            for (f in 0 until n) for (c in 0 until input.channels) buf[o + f * input.channels + c] -= means[c].toFloat()
        }
    }
}

/** Pauses found and how they'll be cut: the parts of the input to keep, as start, end pairs. */
class Splices(val keep: LongArray, val pauses: Int, val saved: Long) {
    val frames get() = (0 until keep.size / 2).sumOf { keep[2 * it + 1] - keep[2 * it] }
}

/** The kept parts of [input], one after another. Any part can be read directly. */
class Spliced(private val input: Samples, private val splices: Splices) : Samples, Wraps {
    override val channels = input.channels
    override val inputs get() = listOf(input)
    override val frames = splices.frames
    /** Where each kept part starts in the output. */
    private val starts = LongArray(splices.keep.size / 2 + 1).also {
        for (i in 0 until splices.keep.size / 2) it[i + 1] = it[i] + splices.keep[2 * i + 1] - splices.keep[2 * i]
    }

    override fun read(start: Long, count: Int, out: FloatArray, offset: Int) =
        readClipped(start, count, out, offset) { from, n, at ->
            var i = starts.indexOfLast { it <= from }.coerceAtMost(starts.size - 2)
            var f = from
            var done = 0
            while (done < n) {
                val within = f - starts[i]
                val len = splices.keep[2 * i + 1] - splices.keep[2 * i]
                val m = minOf((n - done).toLong(), len - within).toInt()
                input.read(splices.keep[2 * i] + within, m, out, at + done * channels)
                done += m
                f += m
                i++
            }
        }
}

object TruncateSilence : Effect(
    "truncate_silence", R.string.fx_truncate_silence, R.string.fx_truncate_silence_about, R.array.fx_truncate_silence_keywords,
    Category.TimePitch,
    listOf(
        NumberParam("threshold", R.string.p_threshold, -80.0, -20.0, -45.0, Units.Decibels),
        NumberParam("longer", R.string.p_pauses_longer, 0.2, 5.0, 1.0, Units.Seconds, decimals = 1),
        NumberParam("keep", R.string.p_shorten_to, 0.0, 2.0, 0.5, Units.Seconds, decimals = 2),
    ),
) {
    override val kind = Kind.Resize
    override val analyses = true

    override fun analysisKey(values: Values) = Triple(values.number("threshold"), values.number("longer"), values.number("keep"))

    /** Finds the pauses from the peaks, in 10 ms steps: quick even for hours. */
    override fun analyse(input: Samples, rate: Int, values: Values, progress: (Float) -> Unit, cancelled: () -> Boolean): Any? {
        val range = input as Range
        val threshold = 10.0.pow(values.number("threshold") / 20)
        val longer = (values.number("longer") * rate).toLong()
        val keep = (values.number("keep") * rate).toLong()
        val step = maxOf(1L, rate / 100L)
        val m = MinMax()
        val kept = ArrayList<Long>()
        var segmentStart = 0L
        var quietFrom = -1L
        var pauses = 0
        var saved = 0L
        fun pause(from: Long, to: Long) {
            if (to - from <= longer || to - from <= keep) return
            // Cut out the middle, keeping half the allowance each side.
            val cutFrom = from + keep / 2
            val cutTo = to - (keep - keep / 2)
            kept += segmentStart
            kept += cutFrom
            segmentStart = cutTo
            pauses++
            saved += cutTo - cutFrom
        }
        var at = 0L
        while (at < range.frames) {
            if (cancelled()) return null
            m.reset()
            for (c in 0 until range.channels) range.doc.minMax(c, range.a + at, range.a + minOf(at + step, range.frames), m)
            val loud = !m.isEmpty && max(abs(m.min), abs(m.max)) >= threshold
            if (loud) {
                if (quietFrom >= 0) pause(quietFrom, at)
                quietFrom = -1
            } else if (quietFrom < 0) quietFrom = at
            at += step
            if (at % (step * 1000) == 0L) progress(at.toFloat() / range.frames)
        }
        if (quietFrom >= 0) pause(quietFrom, range.frames)
        kept += segmentStart
        kept += range.frames
        return Splices(kept.toLongArray(), pauses, saved)
    }

    override fun info(analysis: Any?, rate: Int, channels: Int): Info? {
        val s = analysis as? Splices ?: return null
        return if (s.pauses == 0) Info(R.string.info_no_pauses) else Info(R.string.info_pauses, s.pauses, s.saved.toDouble() / rate)
    }

    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?): Samples {
        val s = analysis as? Splices ?: return input
        return Spliced(input, s)
    }
}
