package net.bitplane.android.resample.ml

import net.bitplane.android.resample.audio.Samples
import net.bitplane.android.resample.fx.Resampled
import java.io.InputStream

/** The app's built-in models, read from its assets (or, in tests, from the source tree). */
object Models {
    /** Opens a model file by its path under assets. Set by the app at start-up. */
    @Volatile var open: (String) -> InputStream = { path -> java.io.File("src/main/assets/$path").inputStream() }

    val silero: SileroWeights by lazy { open("models/silero_vad.bin").use { SileroWeights.read(it) } }
}

/** How sure the detector is that there's speech, every 32 ms (512 samples at 16 kHz). */
class SpeechMap(val probabilities: FloatArray, val rate: Int) {
    /** Frames of the original audio each probability covers. */
    val framesPerStep get() = SileroVad.CHUNK.toDouble() * rate / SileroVad.RATE

    /**
     * Where the speech is, in frames of the original: on once a step reaches [threshold], off again
     * below 0.15 under it (so a word's tail doesn't flicker off), padded by [padding] frames each
     * side, and gaps shorter than [minGap] joined up.
     */
    fun ranges(total: Long, threshold: Float, padding: Long, minGap: Long): List<LongRange> {
        val raw = ArrayList<LongRange>()
        var on = false
        var start = 0L
        val step = framesPerStep
        for ((k, p) in probabilities.withIndex()) {
            if (!on && p >= threshold) {
                on = true
                start = (k * step).toLong()
            } else if (on && p < threshold - 0.15f) {
                on = false
                raw += start until (k * step).toLong()
            }
        }
        if (on) raw += start until total
        val out = ArrayList<LongRange>()
        for (r in raw) {
            val a = (r.first - padding).coerceAtLeast(0)
            val b = (r.last + 1 + padding).coerceAtMost(total)
            val last = out.lastOrNull()
            if (last != null && a - (last.last + 1) < minGap) out[out.size - 1] = last.first until maxOf(b, last.last + 1)
            else out += a until b
        }
        return out
    }

    companion object {
        /**
         * Runs the detector over [input] at [rate]: mixed to mono, resampled to 16 kHz. Null if
         * cancelled.
         */
        fun of(input: Samples, rate: Int, progress: (Float) -> Unit, cancelled: () -> Boolean): SpeechMap? {
            val total = (mono16k(input, rate).frames / SileroVad.CHUNK).toInt()
            val probs = FloatArray(total)
            // The detector's memory reaches back well under a second, so long audio splits into a
            // piece per core, each started a second early to settle, and those steps thrown away.
            val workers = if (total < 30 * STEPS_PER_SECOND) 1 else Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
            val done = java.util.concurrent.atomic.AtomicInteger()
            var failed: Throwable? = null
            val threads = (0 until workers).map { w ->
                Thread {
                    try {
                        val from = total * w / workers
                        val to = total * (w + 1) / workers
                        val warm = if (w == 0) 0 else minOf(from, STEPS_PER_SECOND)
                        val source = mono16k(input, rate)
                        val vad = SileroVad(Models.silero)
                        val chunk = FloatArray(SileroVad.CHUNK * 32)
                        var k = from - warm
                        while (k < to && !cancelled()) {
                            val n = minOf(32, to - k)
                            source.read(k.toLong() * SileroVad.CHUNK, n * SileroVad.CHUNK, chunk)
                            for (j in 0 until n) {
                                val p = vad.process(chunk, j * SileroVad.CHUNK)
                                if (k + j >= from) probs[k + j] = p
                            }
                            k += n
                            val sum = done.addAndGet(n)
                            if (w == 0) progress(sum.toFloat() / (total + warm * workers).coerceAtLeast(1))
                        }
                    } catch (e: Throwable) {
                        failed = e
                    }
                }.apply { start() }
            }
            threads.forEach { it.join() }
            failed?.let { throw it }
            return if (cancelled()) null else SpeechMap(probs, rate)
        }

        private const val STEPS_PER_SECOND = SileroVad.RATE / SileroVad.CHUNK

        /** [input] mixed to mono and resampled to 16 kHz. Each call makes its own, for its own thread. */
        private fun mono16k(input: Samples, rate: Int): Samples {
            val ch = input.channels
            val mono = object : Samples {
                override val channels = 1
                override val frames = input.frames
                private var buf = FloatArray(0)
                override fun read(start: Long, count: Int, out: FloatArray, offset: Int) {
                    if (buf.size < count * ch) buf = FloatArray(count * ch)
                    input.read(start, count, buf)
                    for (f in 0 until count) {
                        var s = 0f
                        for (c in 0 until ch) s += buf[f * ch + c]
                        out[offset + f] = s / ch
                    }
                }
            }
            return if (rate == SileroVad.RATE) mono else Resampled(mono, rate.toDouble() / SileroVad.RATE)
        }
    }
}
