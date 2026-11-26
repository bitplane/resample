package net.bitplane.android.resample.ml

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Silero VAD v6.3's 16 kHz weights (MIT, https://github.com/snakers4/silero-vad), from the flat file
 * tools/silero_weights.py makes.
 */
class SileroWeights private constructor(floats: FloatArray) {
    private var at = 0
    private val all = floats
    private fun take(n: Int) = all.copyOfRange(at, at + n).also { at += n }

    val stft = take(258 * 256)
    val conv1 = take(128 * 129 * 3)
    val conv1b = take(128)
    val conv2 = take(64 * 128 * 3)
    val conv2b = take(64)
    val conv3 = take(64 * 64 * 3)
    val conv3b = take(64)
    val conv4 = take(128 * 64 * 3)
    val conv4b = take(128)
    val wih = take(512 * 128)
    val whh = take(512 * 128)
    val bih = take(512)
    val bhh = take(512)
    val outW = take(128)
    val outB = take(1)

    init {
        require(at == all.size) { "Silero weights: ${all.size} floats, expected $at" }
    }

    companion object {
        fun read(input: InputStream): SileroWeights {
            val bytes = input.readBytes()
            val fb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            return SileroWeights(FloatArray(fb.remaining()).also { fb.get(it) })
        }
    }
}

/**
 * Silero's voice activity detector, run here in plain Kotlin rather than through an ML runtime: it's
 * small (310k weights, about 0.7 million multiply-adds per 32 ms), so this is quick, needs nothing
 * extra in the app, and tests on the JVM against the official model's own output.
 *
 * Feed it 16 kHz mono, [CHUNK] samples at a time; it gives the chance each chunk is speech. Like
 * Silero's own wrapper, each chunk is seen with the last [CONTEXT] samples of the one before.
 *
 * The network: an STFT as a convolution (258 filters of 256, stride 128, the input reflect-padded
 * by 64 on the right), magnitudes, four Conv1d+ReLU layers (129→128→64→64→128 channels, kernel 3,
 * strides 1, 2, 2, 1), one LSTM cell step, then ReLU, a 1×1 convolution and a sigmoid.
 */
class SileroVad(private val w: SileroWeights) {
    private val context = FloatArray(CONTEXT)
    private val h = FloatArray(128)
    private val c = FloatArray(128)

    // Working space, sized for one chunk.
    private val padded = FloatArray(CONTEXT + CHUNK + 64)
    private val mag = FloatArray(129 * 4)
    private val e1 = FloatArray(128 * 4)
    private val e2 = FloatArray(64 * 2)
    private val e3 = FloatArray(64 * 1)
    private val e4 = FloatArray(128 * 1)
    private val gates = FloatArray(512)
    private val re = DoubleArray(256)
    private val im = DoubleArray(256)

    fun reset() {
        context.fill(0f)
        h.fill(0f)
        c.fill(0f)
    }

    /** The probability that [chunk] (exactly [CHUNK] samples at 16 kHz) is speech. */
    fun process(chunk: FloatArray, offset: Int = 0): Float {
        val n = CONTEXT + CHUNK
        context.copyInto(padded, 0)
        chunk.copyInto(padded, CONTEXT, offset, offset + CHUNK)
        // Reflect padding: x[n], x[n+1]... mirror x[n-2], x[n-3]... (the edge itself isn't repeated).
        for (i in 0 until 64) padded[n + i] = padded[n - 2 - i]
        padded.copyInto(context, 0, n - CONTEXT, n)

        // The STFT. The model does it as a convolution whose filters are exactly a periodic Hann
        // window times the DFT (checked to 1e-7 against the weights), so an FFT gives the same
        // magnitudes for a fraction of the work.
        val frames = (n + 64 - 256) / 128 + 1
        for (t in 0 until frames) {
            val base = t * 128
            for (j in 0 until 256) {
                re[j] = (padded[base + j] * HANN[j]).toDouble()
                im[j] = 0.0
            }
            FFT.transform(re, im)
            for (k in 0 until 129) mag[k * frames + t] = sqrt(re[k] * re[k] + im[k] * im[k]).toFloat()
        }
        conv(mag, 129, frames, w.conv1, w.conv1b, 128, 1, e1)
        val t2 = (frames - 1) / 2 + 1
        conv(e1, 128, frames, w.conv2, w.conv2b, 64, 2, e2)
        val t3 = (t2 - 1) / 2 + 1
        conv(e2, 64, t2, w.conv3, w.conv3b, 64, 2, e3)
        conv(e3, 64, t3, w.conv4, w.conv4b, 128, 1, e4)

        // One LSTM step on the first (only) frame: gates are input, forget, cell, output.
        for (g in 0 until 512) {
            var s = w.bih[g] + w.bhh[g]
            val row = g * 128
            for (i in 0 until 128) s += w.wih[row + i] * e4[i * t3] + w.whh[row + i] * h[i]
            gates[g] = s
        }
        var out = w.outB[0]
        for (i in 0 until 128) {
            val ig = sigmoid(gates[i])
            val fg = sigmoid(gates[128 + i])
            val gg = tanh(gates[256 + i])
            val og = sigmoid(gates[384 + i])
            c[i] = fg * c[i] + ig * gg
            h[i] = og * tanh(c[i])
            out += w.outW[i] * maxOf(0f, h[i])
        }
        return sigmoid(out)
    }

    /**
     * Conv1d with kernel 3, padding 1, [stride], then ReLU: [inC] channels of [inT] steps in, laid
     * out channel by channel, [outC] channels out.
     */
    private fun conv(x: FloatArray, inC: Int, inT: Int, weight: FloatArray, bias: FloatArray, outC: Int, stride: Int, y: FloatArray) {
        val outT = (inT - 1) / stride + 1
        // Each input channel's three weights once, then across time: fewer loads in the hot loop.
        for (o in 0 until outC) {
            val yb = o * outT
            for (t in 0 until outT) y[yb + t] = bias[o]
            for (i in 0 until inC) {
                val wb = (o * inC + i) * 3
                val w0 = weight[wb]
                val w1 = weight[wb + 1]
                val w2 = weight[wb + 2]
                val xb = i * inT
                for (t in 0 until outT) {
                    val c = t * stride
                    var s = w1 * x[xb + c]
                    if (c > 0) s += w0 * x[xb + c - 1]
                    if (c + 1 < inT) s += w2 * x[xb + c + 1]
                    y[yb + t] += s
                }
            }
            for (t in 0 until outT) if (y[yb + t] < 0f) y[yb + t] = 0f
        }
    }

    private fun sigmoid(v: Float) = 1f / (1f + exp(-v))

    companion object {
        const val RATE = 16000
        private val FFT = net.bitplane.android.resample.fx.Fft(256)
        private val HANN = FloatArray(256) { (0.5 - 0.5 * kotlin.math.cos(2 * Math.PI * it / 256)).toFloat() }
        const val CHUNK = 512
        const val CONTEXT = 64
    }
}
