package net.bitplane.android.resample.fx

import net.bitplane.android.resample.R
import net.bitplane.android.resample.audio.Samples
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sqrt

/*
 * Reverb reduction by weighted prediction error (WPE: Nakatani et al. 2010, as in nara_wpe). In
 * each frequency band, the late reverb in a frame is mostly a linear mix of what was there a few
 * frames before, so it's predicted from those and taken away. What's left over is weighted by how
 * quiet the dry sound is thought to be, so the prediction is fitted where only reverb rings on,
 * not where someone is talking. The prediction skips the most recent frames ([DELAY]), which keeps
 * the direct sound and early reflections, the part of a room that sounds natural.
 *
 * Learning the filters needs the whole stretch, so it's an analysis; applying them streams.
 */

/** Frames of about 40 ms: long enough to resolve speech harmonics, short enough to track it. */
private fun frameSize(rate: Int) = Integer.highestOneBit((rate * 0.05).toInt()).coerceIn(256, 4096)

/** Frames skipped before the prediction starts: about 20 ms at a quarter-frame hop. */
private const val DELAY = 2
private const val ITERATIONS = 3
/** Learns from at most this much, in [CHUNKS] stretches spread through the selection. */
private const val LEARN_SECONDS = 10.0
/** Weights stop growing below this fraction of a band's average power. */
private const val FLOOR = 1e-2
private const val CHUNKS = 5

/** A periodic Hann window's square root: going in and coming out, the pair sums flat at 75% overlap. */
private fun sqrtHann(n: Int) = DoubleArray(n) { sqrt(0.5 - 0.5 * cos(2 * PI * it / n)) }

/** For each channel and band, [taps] complex prediction coefficients: band b's are at b * taps. */
class ReverbFilters(val size: Int, val taps: Int, val re: Array<DoubleArray>, val im: Array<DoubleArray>)

/**
 * Solves A x = b for Hermitian positive definite A ([n] by [n], row-major, lower triangle used),
 * by Cholesky, with a little diagonal loading so a band with nothing in it stays solvable.
 */
internal fun solveHermitian(n: Int, ar: DoubleArray, ai: DoubleArray, br: DoubleArray, bi: DoubleArray, xr: DoubleArray, xi: DoubleArray) {
    var trace = 0.0
    for (i in 0 until n) trace += ar[i * n + i]
    val load = trace / n * 1e-4 + 1e-20
    val lr = DoubleArray(n * n)
    val li = DoubleArray(n * n)
    for (i in 0 until n) {
        for (j in 0..i) {
            var sr = ar[i * n + j] + if (i == j) load else 0.0
            var si = if (i == j) 0.0 else ai[i * n + j]
            for (k in 0 until j) {
                // L[i][k] times conj(L[j][k]).
                val pr = lr[i * n + k]
                val pi = li[i * n + k]
                val qr = lr[j * n + k]
                val qi = -li[j * n + k]
                sr -= pr * qr - pi * qi
                si -= pr * qi + pi * qr
            }
            if (i == j) {
                lr[i * n + i] = sqrt(maxOf(sr, 1e-30))
            } else {
                val d = lr[j * n + j]
                lr[i * n + j] = sr / d
                li[i * n + j] = si / d
            }
        }
    }
    // L y = b.
    val yr = DoubleArray(n)
    val yi = DoubleArray(n)
    for (i in 0 until n) {
        var sr = br[i]
        var si = bi[i]
        for (k in 0 until i) {
            val pr = lr[i * n + k]
            val pi = li[i * n + k]
            sr -= pr * yr[k] - pi * yi[k]
            si -= pr * yi[k] + pi * yr[k]
        }
        val d = lr[i * n + i]
        yr[i] = sr / d
        yi[i] = si / d
    }
    // L^H x = y.
    for (i in n - 1 downTo 0) {
        var sr = yr[i]
        var si = yi[i]
        for (k in i + 1 until n) {
            // conj(L[k][i]) times x[k].
            val pr = lr[k * n + i]
            val pi = -li[k * n + i]
            sr -= pr * xr[k] - pi * xi[k]
            si -= pr * xi[k] + pi * xr[k]
        }
        val d = lr[i * n + i]
        xr[i] = sr / d
        xi[i] = si / d
    }
}

/** The spectra of a stretch of audio: frame t, channel c, band b at ((t * channels + c) * bins + b). */
private class Spectra(val frames: Int, val re: FloatArray, val im: FloatArray)

private fun spectra(input: Samples, from: Long, length: Int, size: Int, window: DoubleArray, cancelled: () -> Boolean): Spectra? {
    val ch = input.channels
    val hop = size / 4
    val bins = size / 2 + 1
    val buf = FloatArray(length * ch)
    input.read(from, length, buf)
    val frames = if (length < size) 0 else (length - size) / hop + 1
    val re = FloatArray(frames * ch * bins)
    val im = FloatArray(frames * ch * bins)
    val fft = Fft(size)
    val fr = DoubleArray(size)
    val fi = DoubleArray(size)
    for (t in 0 until frames) {
        if (t % 64 == 0 && cancelled()) return null
        for (c in 0 until ch) {
            for (i in 0 until size) {
                fr[i] = buf[(t * hop + i) * ch + c] * window[i]
                fi[i] = 0.0
            }
            fft.transform(fr, fi)
            val at = (t * ch + c) * bins
            for (b in 0 until bins) {
                re[at + b] = fr[b].toFloat()
                im[at + b] = fi[b].toFloat()
            }
        }
    }
    return Spectra(frames, re, im)
}

/** Learns the prediction filters from [input], [taps] frames long. Null if cancelled. */
internal fun learnReverb(input: Samples, rate: Int, taps: Int, progress: (Float) -> Unit, cancelled: () -> Boolean): ReverbFilters? {
    val size = frameSize(rate)
    val bins = size / 2 + 1
    val ch = input.channels
    val window = sqrtHann(size)
    // Where to learn from: everything, or stretches spread through it.
    val most = (LEARN_SECONDS * rate).toLong()
    val stretches = if (input.frames <= most) {
        listOf(0L to input.frames.toInt())
    } else {
        val len = (most / CHUNKS).toInt()
        (0 until CHUNKS).map { i -> (input.frames - len) * i / (CHUNKS - 1) to len }
    }
    val all = stretches.map { (from, len) -> spectra(input, from, len, size, window, cancelled) ?: return null }
    progress(0.1f)
    // A floor for the weights, per band, from the average power: so near-silence doesn't count for
    // everything. Tried on a room with bursts: 1% did much better than 0.1% or 10%.
    val floor = DoubleArray(bins)
    var count = 0
    for (s in all) for (t in 0 until s.frames) for (c in 0 until ch) {
        val at = (t * ch + c) * bins
        for (b in 0 until bins) floor[b] += s.re[at + b].toDouble() * s.re[at + b] + s.im[at + b].toDouble() * s.im[at + b]
        count++
    }
    for (b in 0 until bins) floor[b] = floor[b] / maxOf(count, 1) * FLOOR + 1e-14

    val k = taps
    val gr = Array(ch) { DoubleArray(bins * k) }
    val gi = Array(ch) { DoubleArray(bins * k) }
    val rr = DoubleArray(k * k)
    val ri = DoubleArray(k * k)
    val pr = DoubleArray(k)
    val pi = DoubleArray(k)
    val xr = DoubleArray(k)
    val xi = DoubleArray(k)
    // Accumulated per channel and band, as the weights are shared across channels.
    val accR = Array(ch) { Array(bins) { DoubleArray(k * k) } }
    val accI = Array(ch) { Array(bins) { DoubleArray(k * k) } }
    val accPr = Array(ch) { Array(bins) { DoubleArray(k) } }
    val accPi = Array(ch) { Array(bins) { DoubleArray(k) } }
    val yr = DoubleArray(k)
    val yi = DoubleArray(k)
    for (iteration in 0 until ITERATIONS) {
        for (c in 0 until ch) for (b in 0 until bins) {
            accR[c][b].fill(0.0); accI[c][b].fill(0.0); accPr[c][b].fill(0.0); accPi[c][b].fill(0.0)
        }
        for (s in all) {
            for (t in DELAY + k - 1 until s.frames) {
                if (t % 32 == 0 && cancelled()) return null
                for (b in 0 until bins) {
                    // The weight: how loud the dereverberated sound is here, by the last guess.
                    var lambda = 0.0
                    for (c in 0 until ch) {
                        val now = (t * ch + c) * bins + b
                        var er = s.re[now].toDouble()
                        var ei = s.im[now].toDouble()
                        val g0 = b * k
                        for (j in 0 until k) {
                            val past = ((t - DELAY - j) * ch + c) * bins + b
                            val ar = s.re[past].toDouble()
                            val ai = s.im[past].toDouble()
                            // Minus conj(g) times y.
                            val cr = gr[c][g0 + j]
                            val ci = gi[c][g0 + j]
                            er -= cr * ar + ci * ai
                            ei -= cr * ai - ci * ar
                        }
                        lambda += er * er + ei * ei
                    }
                    val w = 1 / maxOf(lambda / ch, floor[b])
                    for (c in 0 until ch) {
                        for (j in 0 until k) {
                            val past = ((t - DELAY - j) * ch + c) * bins + b
                            yr[j] = s.re[past].toDouble()
                            yi[j] = s.im[past].toDouble()
                        }
                        val now = (t * ch + c) * bins + b
                        val nr = s.re[now].toDouble()
                        val ni = -s.im[now].toDouble()
                        val aR = accR[c][b]
                        val aI = accI[c][b]
                        for (i in 0 until k) {
                            val ar = yr[i] * w
                            val ai = yi[i] * w
                            // Lower triangle of y y^H.
                            for (j in 0..i) {
                                aR[i * k + j] += ar * yr[j] + ai * yi[j]
                                aI[i * k + j] += ai * yr[j] - ar * yi[j]
                            }
                            // y conj(now).
                            accPr[c][b][i] += ar * nr - ai * ni
                            accPi[c][b][i] += ar * ni + ai * nr
                        }
                    }
                }
            }
        }
        for (c in 0 until ch) for (b in 0 until bins) {
            accR[c][b].copyInto(rr)
            accI[c][b].copyInto(ri)
            accPr[c][b].copyInto(pr)
            accPi[c][b].copyInto(pi)
            solveHermitian(k, rr, ri, pr, pi, xr, xi)
            xr.copyInto(gr[c], b * k)
            xi.copyInto(gi[c], b * k)
        }
        progress(0.1f + 0.9f * (iteration + 1) / ITERATIONS)
    }
    return ReverbFilters(size, k, gr, gi)
}

/** Takes the predicted late reverb away, [values]' amount of it. Output is a frame late. */
class DereverbBlock(private val channels: Int, private val filters: ReverbFilters, private val values: Values) : Block {
    private val size = filters.size
    private val hop = size / 4
    private val bins = size / 2 + 1
    private val taps = filters.taps
    private val window = sqrtHann(size)
    private val fft = Fft(size)
    private val inRing = Array(channels) { DoubleArray(size) }
    private val ola = Array(channels) { DoubleArray(size) }
    private val ready = Array(channels) { DoubleArray(hop) }
    /** The last frames' spectra, per channel, newest at [pos]. */
    private val depth = DELAY + taps
    private val histRe = Array(channels) { Array(depth) { DoubleArray(bins) } }
    private val histIm = Array(channels) { Array(depth) { DoubleArray(bins) } }
    private var pos = 0
    private val re = DoubleArray(size)
    private val im = DoubleArray(size)
    private var fill = 0

    override fun process(input: FloatArray, output: FloatArray, count: Int) {
        for (f in 0 until count) {
            for (c in 0 until channels) {
                inRing[c][size - hop + fill] = input[f * channels + c].toDouble()
                output[f * channels + c] = ready[c][fill].toFloat()
            }
            if (++fill == hop) {
                fill = 0
                pos = (pos + 1) % depth
                for (c in 0 until channels) frame(c)
            }
        }
    }

    private fun frame(c: Int) {
        val amount = values.number("amount") / 100
        val ring = inRing[c]
        for (i in 0 until size) {
            re[i] = ring[i] * window[i]
            im[i] = 0.0
        }
        fft.transform(re, im)
        val hr = histRe[c]
        val hi = histIm[c]
        re.copyInto(hr[pos], 0, 0, bins)
        im.copyInto(hi[pos], 0, 0, bins)
        val gr = filters.re[c]
        val gi = filters.im[c]
        for (b in 0 until bins) {
            var sr = 0.0
            var si = 0.0
            for (j in 0 until taps) {
                val h = (pos - DELAY - j + 2 * depth) % depth
                val ar = hr[h][b]
                val ai = hi[h][b]
                val cr = gr[b * taps + j]
                val ci = gi[b * taps + j]
                sr += cr * ar + ci * ai
                si += cr * ai - ci * ar
            }
            re[b] -= amount * sr
            im[b] -= amount * si
            if (b in 1 until size / 2) {
                re[size - b] = re[b]
                im[size - b] = -im[b]
            }
        }
        fft.transform(re, im, inverse = true)
        val o = ola[c]
        val scale = 1.0 / size / 2
        for (i in 0 until size) o[i] += re[i] * window[i] * scale
        o.copyInto(ready[c], 0, 0, hop)
        o.copyInto(o, 0, hop, size)
        o.fill(0.0, size - hop, size)
        ring.copyInto(ring, 0, hop, size)
    }
}

object Dereverb : Effect(
    "dereverb", R.string.fx_dereverb, R.string.fx_dereverb_about, R.array.fx_dereverb_keywords, Category.Repair,
    listOf(
        NumberParam("amount", R.string.p_amount, 0.0, 100.0, 100.0, Units.Percent, decimals = 0),
        // Most effective when it covers the room's ring; the cost grows with its square.
        NumberParam("length", R.string.p_reverb_length, 50.0, 500.0, 300.0, Units.Milliseconds, log = true, decimals = 0),
    ),
) {
    override val analyses = true

    override fun analysisKey(values: Values): Any = values.number("length")

    private fun taps(values: Values, rate: Int): Int {
        val hop = frameSize(rate) / 4
        return (values.number("length") / 1000 * rate / hop).roundToInt().coerceIn(2, 48)
    }

    override fun analyse(input: Samples, rate: Int, values: Values, progress: (Float) -> Unit, cancelled: () -> Boolean) =
        learnReverb(input, rate, taps(values, rate), progress, cancelled)

    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?): Samples {
        val filters = analysis as? ReverbFilters ?: return input
        return Streamed(input, input.frames, latency = filters.size) { DereverbBlock(input.channels, filters, values) }
    }
}
