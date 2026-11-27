package net.bitplane.android.resample.audio

import net.bitplane.android.resample.fx.Fft
import net.bitplane.android.resample.fx.loudness
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/** What the Analyse sheet shows about some audio. Levels in dBFS; a sine at full scale peaks at 0. */
class Stats(
    val frames: Long,
    val rate: Int,
    val peakDb: Double,
    val rmsDb: Double,
    val lufs: Double,
    /** Each channel's average, as a fraction of full scale. */
    val dc: DoubleArray,
    /** Samples at or beyond full scale, counting each channel. */
    val clipped: Long,
    /** Average level per FFT bin, in dB, bin i at i * rate / [fftSize] Hz. */
    val spectrum: DoubleArray,
    val fftSize: Int,
) {
    /** Levels in third-octave bands, as (centre Hz, dB), from 25 Hz up to what the rate allows. */
    fun thirdOctaves(): List<Pair<Double, Double>> = (-16..13).map { 1000 * 2.0.pow(it / 3.0) }
        .filter { it * 2.0.pow(1 / 6.0) < rate / 2.0 }
        .map { f ->
            val lo = (f / 2.0.pow(1 / 6.0) * fftSize / rate).toInt().coerceAtLeast(1)
            val hi = (f * 2.0.pow(1 / 6.0) * fftSize / rate).toInt().coerceAtMost(spectrum.size - 1)
            var power = 0.0
            for (b in lo..maxOf(lo, hi)) power += 10.0.pow(spectrum[b] / 10)
            f to 10 * log10(maxOf(power, 1e-20))
        }

    companion object {
        const val FFT = 4096

        /**
         * Measures [input] at [rate]: one pass for peak, RMS, DC and clipping, one for loudness, and
         * a spectrum averaged over up to 600 windows spread through it. Null if cancelled.
         */
        fun measure(input: Samples, rate: Int, progress: (Float) -> Unit, cancelled: () -> Boolean): Stats? {
            val ch = input.channels
            val chunk = 16384
            val buf = FloatArray(chunk * ch)
            var peak = 0.0
            var squares = 0.0
            val sums = DoubleArray(ch)
            var clipped = 0L
            var at = 0L
            while (at < input.frames) {
                if (cancelled()) return null
                val n = minOf(input.frames - at, chunk.toLong()).toInt()
                input.read(at, n, buf)
                for (i in 0 until n * ch) {
                    val v = buf[i].toDouble()
                    val a = abs(v)
                    if (a > peak) peak = a
                    squares += v * v
                    sums[i % ch] += v
                    if (a >= CLIP_LEVEL) clipped++
                }
                at += n
                progress(at.toFloat() / input.frames / 3)
            }
            val total = maxOf(1L, input.frames * ch)
            val lufs = loudness(input, rate, { progress(1 / 3f + it / 3) }, cancelled) ?: return null

            // The spectrum: Hann windows, power averaged, scaled so a full-scale sine reads 0 dB.
            val fft = Fft(FFT)
            val window = DoubleArray(FFT) { 0.5 - 0.5 * cos(2 * PI * it / FFT) }
            val bins = FFT / 2 + 1
            val power = DoubleArray(bins)
            val count = ((input.frames - FFT) / (FFT / 2) + 1).coerceIn(1, 600).toInt()
            val step = maxOf(1L, (input.frames - FFT) / count)
            val win = FloatArray(FFT * ch)
            val re = DoubleArray(FFT)
            val im = DoubleArray(FFT)
            for (k in 0 until count) {
                if (cancelled()) return null
                input.read(k * step, FFT, win)
                for (c in 0 until ch) {
                    for (i in 0 until FFT) {
                        re[i] = win[i * ch + c] * window[i]
                        im[i] = 0.0
                    }
                    fft.transform(re, im)
                    for (b in 0 until bins) power[b] += re[b] * re[b] + im[b] * im[b]
                }
                if (k % 20 == 0) progress(2 / 3f + k.toFloat() / count / 3)
            }
            val fullScale = (FFT / 4.0).pow(2)
            val spectrum = DoubleArray(bins) { 10 * log10(maxOf(power[it] / (count * ch) / fullScale, 1e-20)) }
            return Stats(
                input.frames, rate, 20 * log10(maxOf(peak, 1e-10)),
                // RMS against a full-scale sine's, the usual convention, so a sine at 0 dBFS reads 0.
                20 * log10(maxOf(sqrt(squares / total) * sqrt(2.0), 1e-10)),
                lufs, DoubleArray(ch) { sums[it] / maxOf(1L, input.frames) }, clipped, spectrum, FFT,
            )
        }
    }
}
