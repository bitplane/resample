package net.bitplane.android.resample.audio

import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/**
 * Reads WAV (RIFF, RF64 and BW64) as float, streaming. Handles integer PCM of 8 to 32 bits and
 * float of 32 or 64, plain or WAVE_FORMAT_EXTENSIBLE. Anything else throws
 * [UnsupportedOperationException], so the caller can fall back to the platform's decoders.
 *
 * Read ourselves rather than through MediaCodec, which hands 24-bit and float files back as
 * 16-bit on some devices.
 */
class WavReader(private val input: InputStream) {
    val channels: Int
    val sampleRate: Int
    /** Frames in the data chunk, or null when the header doesn't say (a stream still being written). */
    val frames: Long?

    private val bytesPerSample: Int
    /** Whether the samples are floating point. */
    val isFloat: Boolean
    /** Whether the samples fit 16 bits without loss. */
    val fits16 get() = !isFloat && bytesPerSample <= 2
    private val blockAlign: Int
    private var remaining = 0L
    private var buffer = ByteArray(0)

    init {
        val head = bytes(12)
        val riff = id(head, 0)
        if (riff !in listOf("RIFF", "RF64", "BW64") || id(head, 8) != "WAVE") throw IOException("Not a WAV file")
        var ds64DataSize = -1L
        var format: ByteArray? = null
        while (true) {
            val chunk = bytes(8)
            val name = id(chunk, 0)
            val size = u32(chunk, 4)
            when (name) {
                "ds64" -> {
                    val body = bytes(size.toInt())
                    ds64DataSize = le(body, 8, 8)
                    pad(size)
                }
                "fmt " -> {
                    format = bytes(size.toInt())
                    pad(size)
                }
                "data" -> {
                    remaining = when {
                        riff != "RIFF" && size == 0xFFFFFFFFL && ds64DataSize >= 0 -> ds64DataSize
                        size == 0L || size == 0xFFFFFFFFL -> Long.MAX_VALUE
                        else -> size
                    }
                    break
                }
                else -> skip(size + (size and 1))
            }
        }
        val f = format ?: throw IOException("WAV has no fmt chunk")
        var tag = u16(f, 0)
        channels = u16(f, 2)
        sampleRate = u32(f, 4).toInt()
        blockAlign = u16(f, 12)
        val bits = u16(f, 14)
        if (tag == EXTENSIBLE && f.size >= 26) tag = u16(f, 24)
        bytesPerSample = if (channels > 0) blockAlign / channels else 0
        isFloat = tag == FLOAT
        val ok = channels > 0 && sampleRate > 0 && bytesPerSample * channels == blockAlign && when (tag) {
            PCM -> bytesPerSample in 1..4 && bits <= bytesPerSample * 8
            FLOAT -> bytesPerSample == 4 || bytesPerSample == 8
            else -> false
        }
        if (!ok) throw UnsupportedOperationException("WAV format $tag, $bits bits, $channels channels")
        frames = if (remaining == Long.MAX_VALUE) null else remaining / blockAlign
    }

    /** Reads up to [count] frames into [out], interleaved. Returns how many, or 0 at the end. */
    fun read(out: FloatArray, count: Int): Int {
        val want = minOf(count.toLong(), remaining / blockAlign).toInt()
        if (want == 0) return 0
        val size = want * blockAlign
        if (buffer.size < size) buffer = ByteArray(size)
        var got = 0
        while (got < size) {
            val n = input.read(buffer, got, size - got)
            if (n < 0) break
            got += n
        }
        val n = got / blockAlign
        remaining = if (got < size) 0 else remaining - size
        convert(n * channels, out)
        return n
    }

    private fun convert(samples: Int, out: FloatArray) {
        val b = buffer
        var p = 0
        for (i in 0 until samples) {
            out[i] = when {
                isFloat && bytesPerSample == 4 -> Float.fromBits(le(b, p, 4).toInt())
                isFloat -> Double.fromBits(le(b, p, 8)).toFloat()
                bytesPerSample == 1 -> ((b[p].toInt() and 0xFF) - 128) / 128f
                else -> {
                    // Shift the sample to the top of an Int to sign-extend it.
                    val shift = 32 - bytesPerSample * 8
                    ((le(b, p, bytesPerSample).toInt() shl shift).toFloat() / 2147483648f)
                }
            }
            p += bytesPerSample
        }
    }

    private fun bytes(n: Int): ByteArray {
        val b = ByteArray(n)
        var got = 0
        while (got < n) {
            val r = input.read(b, got, n - got)
            if (r < 0) throw EOFException("WAV header cut short")
            got += r
        }
        return b
    }

    private fun pad(size: Long) {
        if (size and 1 == 1L) skip(1)
    }

    private fun skip(n: Long) {
        var left = n
        while (left > 0) {
            val s = input.skip(left)
            if (s <= 0) {
                if (input.read() < 0) throw EOFException("WAV cut short")
                left--
            } else left -= s
        }
    }

    companion object {
        private const val PCM = 1
        private const val FLOAT = 3
        private const val EXTENSIBLE = 0xFFFE

        /** Whether [head], the first 12 bytes of a file, look like a WAV. */
        fun looksLikeWav(head: ByteArray) =
            head.size >= 12 && id(head, 0) in listOf("RIFF", "RF64", "BW64") && id(head, 8) == "WAVE"

        private fun id(b: ByteArray, at: Int) = String(b, at, 4, Charsets.US_ASCII)
        private fun u16(b: ByteArray, at: Int) = le(b, at, 2).toInt()
        private fun u32(b: ByteArray, at: Int) = le(b, at, 4)

        private fun le(b: ByteArray, at: Int, n: Int): Long {
            var v = 0L
            for (i in n - 1 downTo 0) v = (v shl 8) or (b[at + i].toLong() and 0xFF)
            return v
        }
    }
}
