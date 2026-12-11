package net.bitplane.android.resample.fx

import net.bitplane.android.resample.R
import net.bitplane.android.resample.audio.Samples
import net.bitplane.android.resample.audio.readClipped
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sqrt

/**
 * Linear prediction by Burg's method over one or more stretches of signal together: [order]
 * coefficients a, a[0] = 1, such that x[n] ≈ -Σ a[k] x[n-k].
 */
internal fun burg(segments: List<DoubleArray>, order: Int): DoubleArray {
    val a = DoubleArray(order + 1).also { it[0] = 1.0 }
    val fs = segments.map { it.copyOf() }
    val bs = segments.map { it.copyOf() }
    for (m in 1..order) {
        var num = 0.0
        var den = 0.0
        for (s in fs.indices) {
            val f = fs[s]
            val b = bs[s]
            for (i in m until f.size) {
                num += f[i] * b[i - 1]
                den += f[i] * f[i] + b[i - 1] * b[i - 1]
            }
        }
        if (den <= 1e-18) break
        val k = -2 * num / den
        val prev = a.copyOf()
        for (i in 1..m) a[i] = prev[i] + k * prev[m - i]
        for (s in fs.indices) {
            val f = fs[s]
            val b = bs[s]
            for (i in f.size - 1 downTo m) {
                val fi = f[i]
                f[i] = fi + k * b[i - 1]
                b[i] = b[i - 1] + k * fi
            }
        }
    }
    return a
}

/**
 * Fills a gap of [length] samples between [before] and [after] by least-squares AR interpolation
 * (Janssen et al.): a predictor is learned from both sides together, then the missing samples
 * are those that make its prediction error over the whole gap smallest. Much better than
 * predicting from each side and blending, which lets the two disagree on phase. The equations
 * are banded, so even a long gap is cheap.
 */
internal fun fillGap(before: DoubleArray, after: DoubleArray, length: Int, order: Int = 32): DoubleArray {
    // A high order on little data overfits and rings: keep to a seventh of what there is.
    val p = minOf(order, (before.size + after.size) / 7, before.size, after.size)
    if (p < 1 || length <= 0) return DoubleArray(length)
    val a = burg(listOf(before, after), p)
    // The signal around the gap: p known, the gap, p known.
    val n = length + 2 * p
    val x = DoubleArray(n)
    before.copyInto(x, 0, before.size - p, before.size)
    after.copyInto(x, p + length, 0, p)
    fun known(i: Int) = i < p || i >= p + length
    // Normal equations: banded Toeplitz in a's autocorrelation; right side from the known samples.
    val r = DoubleArray(p + 1) { d -> (0..p - d).sumOf { a[it] * a[it + d] } }
    val rhs = DoubleArray(length)
    for (e in p until p + length + p) {
        var err = 0.0
        for (k in 0..p) if (known(e - k)) err += a[k] * x[e - k]
        for (k in 0..p) {
            val i = e - k - p
            if (i in 0 until length) rhs[i] -= a[k] * err
        }
    }
    // Banded Cholesky: band[i][d] is L[i][i - d].
    val band = Array(length) { DoubleArray(p + 1) }
    // Only a whisper of ridge: a strong one pulls the middle of the gap towards zero, because a
    // near-perfect predictor (a steady tone) leaves the system nearly singular.
    val ridge = r[0] * 1e-14 + 1e-30
    for (i in 0 until length) {
        for (j in maxOf(0, i - p)..i) {
            var sum = r[i - j] + if (i == j) ridge else 0.0
            for (k in maxOf(0, i - p, j - p) until j) sum -= band[i][i - k] * band[j][j - k]
            if (i == j) band[i][0] = kotlin.math.sqrt(maxOf(sum, 1e-30)) else band[i][i - j] = sum / band[j][0]
        }
    }
    val y = DoubleArray(length)
    for (i in 0 until length) {
        var sum = rhs[i]
        for (k in maxOf(0, i - p) until i) sum -= band[i][i - k] * y[k]
        y[i] = sum / band[i][0]
    }
    val u = DoubleArray(length)
    for (i in length - 1 downTo 0) {
        var sum = y[i]
        for (k in i + 1..minOf(length - 1, i + p)) sum -= band[k][k - i] * u[k]
        u[i] = sum / band[i][0]
    }
    return u
}

/**
 * Something that fixes runs of bad samples it finds itself: clipped tops or clicks. Reads a margin
 * either side of what's asked for, so a run near the edge of a read is fixed the same way whatever
 * the read, and any part can be read directly.
 */
private abstract class Fixer(protected val input: Samples, private val margin: Int) : Samples, RandomAccess {
    override val channels = input.channels
    override val frames = input.frames
    private var buf = FloatArray(0)

    /** Where the samples given to [fix] start in the input, for anything that works in fixed frames. */
    protected var origin = 0L

    /**
     * Fixes [x], channel [c]'s samples with the margins, in place. Only [lo] until [hi] is real
     * audio: outside it is past the ends of the document, and its edges aren't damage.
     */
    abstract fun fix(x: DoubleArray, c: Int, lo: Int, hi: Int)

    override fun read(start: Long, count: Int, out: FloatArray, offset: Int) =
        readClipped(start, count, out, offset) { from, n, at ->
            synchronized(this) {
                val first = from - margin
                val span = n + 2 * margin
                if (buf.size < span * channels) buf = FloatArray(span * channels)
                // A selection's surroundings are real audio, not silence: read them, so its edges
                // don't look like damage and fixes near them have real context.
                val (lo, hi) = if (input is Range) {
                    input.doc.read(input.a + first, span, buf)
                    (-(input.a + first)).coerceIn(0, span.toLong()).toInt() to (input.doc.frames - (input.a + first)).coerceIn(0, span.toLong()).toInt()
                } else {
                    input.read(first, span, buf)
                    (-first).coerceIn(0, span.toLong()).toInt() to (input.frames - first).coerceIn(0, span.toLong()).toInt()
                }
                val x = DoubleArray(span)
                origin = first
                for (c in 0 until channels) {
                    for (i in 0 until span) x[i] = buf[i * channels + c].toDouble()
                    fix(x, c, lo, hi)
                    for (i in 0 until n) out[at + i * channels + c] = x[margin + i].toFloat()
                }
                after(out, at, n)
            }
        }

    open fun after(out: FloatArray, at: Int, n: Int) {}
}

/**
 * A-SPADE, sparse declipping (Kitić, Bertin and Gribonval 2015; as evaluated by Záviška et al.
 * 2020): in each frame, the sound that's sparsest in frequency while matching every sample that
 * wasn't clipped and reaching at least as far as every one that was. It looks for the fewest
 * frequencies that explain the frame, allowing a few more each round until the clipped samples
 * can be met. Slower than interpolation but much better on heavy clipping, where whole cycles
 * are flat-topped.
 */
internal class Spade(val size: Int) {
    /** Twice-oversampled DFT: a tight frame, so going in then out gives back what went in. */
    private val m = size * 2
    private val bins = m / 2 + 1
    private val fft = Fft(m)
    private val scale = 1 / sqrt(m.toDouble())
    /** A Hann window offset half a sample, so it's never zero inside the frame; sums to 2 at 75% overlap. */
    val window = DoubleArray(size) { 0.5 - 0.5 * cos(2 * PI * (it + 0.5) / size) }
    private val ar = DoubleArray(m)
    private val ai = DoubleArray(m)
    private val ur = DoubleArray(m)
    private val ui = DoubleArray(m)
    private val zr = DoubleArray(m)
    private val zi = DoubleArray(m)
    private val tr = DoubleArray(m)
    private val ti = DoubleArray(m)
    private val mags = DoubleArray(bins)

    private fun analyse(x: DoubleArray) {
        for (i in 0 until m) {
            ar[i] = if (i < size) x[i] * scale else 0.0
            ai[i] = 0.0
        }
        fft.transform(ar, ai)
    }

    /** Keeps the [k] largest frequencies of ([zr], [zi]), and their mirror images. */
    private fun keepLargest(k: Int) {
        if (k >= bins) return
        for (b in 0 until bins) mags[b] = zr[b] * zr[b] + zi[b] * zi[b]
        val sorted = mags.copyOf().also { it.sort() }
        val least = sorted[bins - k]
        for (b in 0 until bins) if (mags[b] < least) {
            zr[b] = 0.0; zi[b] = 0.0
            if (b in 1 until m / 2) {
                zr[m - b] = 0.0; zi[m - b] = 0.0
            }
        }
    }

    /**
     * Declips [y], a windowed frame: [clipped] is 0 where a sample is good, 1 where it was clipped
     * at the top, -1 at the bottom. Stops when the sparse sound and one that meets the samples are
     * within [tolerance] of each other, or after [rounds].
     */
    fun declip(y: DoubleArray, clipped: IntArray, tolerance: Double, rounds: Int): DoubleArray {
        val x = y.copyOf()
        analyse(x)
        ur.fill(0.0)
        ui.fill(0.0)
        var k = 1
        val step = maxOf(1, size / 1024)
        for (round in 0 until rounds) {
            for (i in 0 until m) {
                zr[i] = ar[i] + ur[i]
                zi[i] = ai[i] + ui[i]
            }
            keepLargest(k)
            // Back to samples, then the nearest that agree with what was recorded.
            for (i in 0 until m) {
                tr[i] = zr[i] - ur[i]
                ti[i] = zi[i] - ui[i]
            }
            fft.transform(tr, ti, inverse = true)
            for (i in 0 until size) {
                val v = tr[i] * scale
                x[i] = when (clipped[i]) {
                    0 -> y[i]
                    1 -> maxOf(v, y[i])
                    else -> minOf(v, y[i])
                }
            }
            analyse(x)
            var distance = 0.0
            for (i in 0 until m) {
                val dr = ar[i] - zr[i]
                val di = ai[i] - zi[i]
                distance += dr * dr + di * di
            }
            if (sqrt(distance) <= tolerance) break
            for (i in 0 until m) {
                ur[i] += ar[i] - zr[i]
                ui[i] += ai[i] - zi[i]
            }
            k += step
        }
        return x
    }

    /**
     * Declips channel samples [x] in place, between [lo] and [hi], where frames that start at
     * multiples of a quarter frame from [origin] fit wholly; samples at or beyond [level] are clipped.
     */
    fun fix(x: DoubleArray, lo: Int, hi: Int, origin: Long, level: Double) {
        val hop = size / 4
        val out = DoubleArray(x.size)
        val covered = IntArray(x.size)
        var s = Math.floorMod(-origin, hop.toLong()).toInt()
        val y = DoubleArray(size)
        val clipped = IntArray(size)
        while (s + size <= x.size) {
            var any = false
            for (i in 0 until size) {
                val j = s + i
                y[i] = x[j] * window[i]
                clipped[i] = if (j in lo until hi && kotlin.math.abs(x[j]) >= level) (if (x[j] > 0) 1 else -1) else 0
                if (clipped[i] != 0) any = true
            }
            val z = if (any) declip(y, clipped, TOLERANCE * level * sqrt(size / 1024.0), ROUNDS) else y
            for (i in 0 until size) {
                out[s + i] += z[i]
                covered[s + i]++
            }
            s += hop
        }
        for (j in x.indices) if (covered[j] == 4) x[j] = out[j] / 2
    }

    companion object {
        const val TOLERANCE = 0.1
        const val ROUNDS = 300

        /** Frames of about 20 ms. */
        fun sizeFor(rate: Int) = Integer.highestOneBit(rate / 40).coerceIn(256, 4096)
    }
}

object ClipFix : Effect(
    "clip_fix", R.string.fx_clip_fix, R.string.fx_clip_fix_about, R.array.fx_clip_fix_keywords, Category.Repair,
    listOf(
        NumberParam("threshold", R.string.p_clip_threshold, 70.0, 100.0, 97.0, Units.Percent, decimals = 0),
        NumberParam("reduce", R.string.p_make_room, 0.0, 12.0, 4.0, Units.Decibels),
        ChoiceParam("method", R.string.p_method, listOf(R.string.o_quick, R.string.o_thorough), 0),
    ),
) {
    private const val LONGEST = 2048
    private const val CONTEXT = 64
    private const val CLIP_ORDER = 16

    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?): Samples {
        val range = input as Range
        // Clipping is wherever samples sit at the extremes: measured from the peaks, so it works on
        // audio that was clipped and then turned down.
        val peaks = DoubleArray(input.channels) { range.peak(it).toDouble() }
        val spadeSize = Spade.sizeFor(rate)
        return object : Fixer(input, maxOf(LONGEST + CONTEXT, spadeSize * 2)) {
            private val spade by lazy { Spade(spadeSize) }

            override fun fix(x: DoubleArray, c: Int, lo: Int, hi: Int) {
                val level = peaks[c] * values.number("threshold") / 100
                if (level <= 0) return
                if (values.choice("method") == 1) {
                    spade.fix(x, lo, hi, origin, level)
                    return
                }
                var i = lo + CONTEXT
                // Where the last clipped run ended: before it, samples are rebuilt guesses, not clean.
                var clean = lo
                while (i < hi - CONTEXT) {
                    if (abs(x[i]) < level) {
                        i++
                        continue
                    }
                    var j = i
                    while (j < hi - CONTEXT && abs(x[j]) >= level && (x[j] > 0) == (x[i] > 0)) j++
                    val len = j - i
                    // Clean audio after the run only up to the next clipped one: past that it's flat.
                    var next = j
                    while (next < j + CONTEXT && abs(x[next]) < level) next++
                    val from = maxOf(i - CONTEXT, clean)
                    if (len in 2..LONGEST && next - j >= 8 && i - from >= 8) {
                        val filled = fillGap(x.copyOfRange(from, i), x.copyOfRange(j, next), len, CLIP_ORDER)
                        // Never shave a peak: the real one was at least as big as the clipped one.
                        for (k in 0 until len) {
                            val v = filled[k]
                            x[i + k] = if (abs(v) > abs(x[i + k]) && (v > 0) == (x[i + k] > 0)) v else x[i + k]
                        }
                    }
                    clean = j
                    i = j
                }
            }

            override fun after(out: FloatArray, at: Int, n: Int) {
                // Rebuilt peaks go over full scale; turn everything down to make room.
                val g = dbToGain(-values.number("reduce"))
                for (i in at until at + n * channels) out[i] *= g
            }
        }
    }
}

object ClickRemoval : Effect(
    "click_removal", R.string.fx_click_removal, R.string.fx_click_removal_about, R.array.fx_click_removal_keywords, Category.Repair,
    listOf(
        NumberParam("sensitivity", R.string.p_sensitivity, 1.0, 10.0, 5.0, Units.None, decimals = 1),
        NumberParam("width", R.string.p_max_width, 0.2, 5.0, 2.0, Units.Milliseconds, decimals = 1),
    ),
    listOf(Preset(R.string.pr_vinyl, mapOf("sensitivity" to 6.0, "width" to 2.0)), Preset(R.string.pr_mouth_clicks, mapOf("sensitivity" to 4.0, "width" to 1.0))),
) {
    private const val WINDOW = 1024
    private const val CONTEXT = 256

    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?): Samples {
        val maxWidth = (5.0 / 1000 * rate).toInt() + 8
        return object : Fixer(input, WINDOW + maxWidth + CONTEXT) {
            override fun fix(x: DoubleArray, c: Int, lo: Int, hi: Int) {
                // A click is a jump the waveform's curvature can't explain: compare the second
                // difference with its typical size nearby.
                val n = x.size
                val d = DoubleArray(n)
                for (i in 1 until n - 1) d[i] = abs(x[i - 1] - 2 * x[i] + x[i + 1])
                val energy = DoubleArray(n + 1)
                for (i in 0 until n) energy[i + 1] = energy[i] + d[i] * d[i]
                val threshold = (11 - values.number("sensitivity")) * 2
                val width = (values.number("width") / 1000 * rate).toInt().coerceAtLeast(1)
                val pad = maxOf(2, width / 4)
                var i = lo + CONTEXT + WINDOW / 2
                while (i < hi - CONTEXT - WINDOW / 2) {
                    val lo = i - WINDOW / 2
                    val hi = i + WINDOW / 2
                    val rms = sqrt((energy[hi] - energy[lo]) / WINDOW)
                    if (rms <= 0 || d[i] < threshold * rms) {
                        i++
                        continue
                    }
                    var j = i
                    while (j < n - CONTEXT && j - i <= width && d[j] >= threshold / 3 * rms) j++
                    val from = i - pad
                    val to = j + pad
                    // Wider than a click: a real sound's attack. Leave it.
                    if (j - i <= width) {
                        val filled = fillGap(x.copyOfRange(from - CONTEXT, from), x.copyOfRange(to, to + CONTEXT), to - from)
                        filled.copyInto(x, from)
                    }
                    i = to + 1
                }
            }
        }
    }
}

/** A gap filled in, worked out in the background. */
class Repaired(val samples: FloatArray)

object Repair : Effect(
    "repair", R.string.fx_repair, R.string.fx_repair_about, R.array.fx_repair_keywords, Category.Repair,
) {
    /** Longest gap worth trying: a quarter of a second. */
    private const val LONGEST_SECONDS = 0.25

    override val analyses = true

    override fun analyse(input: Samples, rate: Int, values: Values, progress: (Float) -> Unit, cancelled: () -> Boolean): Any? {
        if (cancelled()) return null
        val range = input as Range
        val len = range.frames.toInt()
        if (len > LONGEST_SECONDS * rate) return TooLong
        val context = (len * 4).coerceIn(256, 8192)
        val ch = range.channels
        val before = FloatArray(context * ch)
        val after = FloatArray(context * ch)
        range.doc.read(range.a - context, context, before)
        range.doc.read(range.b, context, after)
        val out = FloatArray(len * ch)
        for (c in 0 until ch) {
            if (cancelled()) return null
            progress(c.toFloat() / ch)
            val filled = fillGap(
                DoubleArray(context) { before[it * ch + c].toDouble() },
                DoubleArray(context) { after[it * ch + c].toDouble() },
                len, order = 64,
            )
            for (i in 0 until len) out[i * ch + c] = filled[i].toFloat()
        }
        return Repaired(out)
    }

    private object TooLong

    override fun info(analysis: Any?, rate: Int, channels: Int): Info? = when (analysis) {
        TooLong -> Info(R.string.info_repair_too_long)
        is Repaired -> Info(R.string.info_repair)
        else -> null
    }

    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?): Samples {
        val r = analysis as? Repaired ?: return input
        return net.bitplane.android.resample.audio.ArraySamples(input.channels, r.samples)
    }
}
