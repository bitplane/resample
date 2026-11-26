package net.bitplane.android.resample.ui

import android.graphics.Bitmap
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import net.bitplane.android.resample.audio.Document
import net.bitplane.android.resample.fx.Fft
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow

/** A spectrogram drawn for [viewport] of [doc]: what the screen shows while the next is made. */
class SpectroImage(val bitmap: Bitmap, val viewport: Viewport, val doc: Document)

/**
 * Spectrograms: time across, frequency up on a log scale from 40 Hz to Nyquist, level as colour
 * from -100 dBFS (dark) to 0 (bright). One lane per channel, as the waveform has; more than two
 * channels are mixed into one.
 */
object Spectrogram {
    const val LOW_HZ = 40.0
    private const val SIZE = 1024
    private const val FLOOR_DB = -100.0

    /** Inferno-like colours: black, purple, red, orange, pale yellow. */
    private val PALETTE: IntArray = run {
        val stops = listOf(
            0.0 to 0xFF000004.toInt(), 0.15 to 0xFF1B0C41.toInt(), 0.35 to 0xFF6A176E.toInt(),
            0.55 to 0xFFBB3754.toInt(), 0.75 to 0xFFF4761B.toInt(), 0.9 to 0xFFFBB61A.toInt(), 1.0 to 0xFFFCFFA4.toInt(),
        )
        IntArray(256) { i ->
            val t = i / 255.0
            val k = stops.indexOfLast { it.first <= t }.coerceAtMost(stops.size - 2)
            val (t0, c0) = stops[k]
            val (t1, c1) = stops[k + 1]
            val u = ((t - t0) / (t1 - t0)).coerceIn(0.0, 1.0)
            fun mix(shift: Int) = (((c0 shr shift) and 0xFF) * (1 - u) + ((c1 shr shift) and 0xFF) * u).toInt()
            (0xFF shl 24) or (mix(16) shl 16) or (mix(8) shl 8) or mix(0)
        }
    }

    /** The frequency at height [y] of a lane [h] pixels tall, top being Nyquist. */
    fun frequencyAt(y: Float, h: Float, rate: Int): Double {
        val top = rate / 2.0
        return LOW_HZ * (top / LOW_HZ).pow(1 - (y / h).toDouble())
    }

    /** Where [hz] sits in a lane [h] tall: the inverse of [frequencyAt]. */
    fun heightOf(hz: Double, h: Float, rate: Int): Float {
        val top = rate / 2.0
        return (h * (1 - ln(hz / LOW_HZ) / ln(top / LOW_HZ))).toFloat()
    }

    /** Makes the image for [vp], [height] pixels tall, using every core. */
    suspend fun make(doc: Document, vp: Viewport, height: Int): SpectroImage? = coroutineScope {
        val width = vp.width
        if (width <= 0 || height <= 0 || doc.frames == 0L) return@coroutineScope null
        val lanes = if (doc.channels <= 2) doc.channels else 1
        val laneHeight = height / lanes
        val pixels = IntArray(width * height)
        val workers = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
        (0 until workers).map { w ->
            async {
                val from = width * w / workers
                val to = width * (w + 1) / workers
                Columns(doc, laneHeight, lanes).draw(vp, from, to, pixels, width) { ensureActive() }
            }
        }.awaitAll()
        val bitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        SpectroImage(bitmap, vp, doc)
    }

    /** One worker's FFT and buffers. */
    private class Columns(private val doc: Document, private val laneHeight: Int, private val lanes: Int) {
        private val fft = Fft(SIZE)
        private val window = DoubleArray(SIZE) { 0.5 - 0.5 * cos(2 * PI * it / SIZE) }
        private val ch = doc.channels
        private val buf = FloatArray(SIZE * ch)
        private val re = DoubleArray(SIZE)
        private val im = DoubleArray(SIZE)
        private val levels = Array(lanes) { DoubleArray(SIZE / 2 + 1) }
        private val hop = SIZE / 4
        /** For each row of a lane, the range of FFT bins it covers. */
        private val rowLow = DoubleArray(laneHeight)
        private val rowHigh = DoubleArray(laneHeight)

        init {
            for (y in 0 until laneHeight) {
                rowHigh[y] = frequencyAt(y.toFloat(), laneHeight.toFloat(), doc.sampleRate) * SIZE / doc.sampleRate
                rowLow[y] = frequencyAt(y + 1f, laneHeight.toFloat(), doc.sampleRate) * SIZE / doc.sampleRate
            }
        }

        fun draw(vp: Viewport, from: Int, to: Int, pixels: IntArray, width: Int, check: () -> Unit) {
            var last = Long.MIN_VALUE
            for (x in from until to) {
                check()
                val centre = vp.frameAt(x + 0.5f)
                if (centre < 0 || centre >= doc.frames) continue
                // Columns closer together than a hop share a transform.
                val index = floor(centre / hop).toLong()
                if (index != last) {
                    transform(index * hop)
                    last = index
                }
                for (lane in 0 until lanes) {
                    val lv = levels[lane]
                    for (y in 0 until laneHeight) {
                        val lo = rowLow[y]
                        val hi = rowHigh[y]
                        // Several bins to a row: the loudest. Less than one: interpolate.
                        val db = if (hi - lo >= 1) {
                            var m = Double.NEGATIVE_INFINITY
                            for (b in lo.toInt()..minOf(hi.toInt(), lv.size - 1)) m = max(m, lv[b])
                            m
                        } else {
                            val f = (lo + hi) / 2
                            val b = f.toInt().coerceAtMost(lv.size - 2)
                            val t = f - b
                            lv[b] * (1 - t) + lv[b + 1] * t
                        }
                        val i = ((db - FLOOR_DB) / -FLOOR_DB * 255).toInt().coerceIn(0, 255)
                        pixels[(lane * laneHeight + y) * width + x] = PALETTE[i]
                    }
                }
            }
        }

        private fun transform(centre: Long) {
            doc.read(centre - SIZE / 2, SIZE, buf)
            // Scaled so a full-scale sine reads 0 dB.
            val fullScale = SIZE / 4.0
            for (lane in 0 until lanes) {
                for (i in 0 until SIZE) {
                    val v = if (lanes == ch) buf[i * ch + lane].toDouble() else (0 until ch).sumOf { buf[i * ch + it].toDouble() } / ch
                    re[i] = v * window[i]
                    im[i] = 0.0
                }
                fft.transform(re, im)
                val lv = levels[lane]
                for (b in lv.indices) {
                    val p = (re[b] * re[b] + im[b] * im[b]) / (fullScale * fullScale)
                    lv[b] = 10 * log10(maxOf(p, 1e-12))
                }
            }
        }
    }
}
