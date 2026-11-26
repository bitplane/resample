package net.bitplane.android.resample.io

import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.security.MessageDigest
import kotlin.math.roundToLong

/** Takes float audio and writes a file. */
interface AudioWriter : Closeable {
    /** Writes [frames] interleaved frames from [data]. */
    fun write(data: FloatArray, frames: Int)

    /** Finishes the file: headers, lengths, checksums. */
    fun finish()
}

/**
 * Turns float samples into integers of [bits], with TPDF dither (two random values a step apart,
 * added before rounding) so quiet passages fade into noise rather than distortion.
 */
class Quantiser(private val bits: Int, private val dither: Boolean) {
    private val scale = (1L shl (bits - 1)).toDouble()
    private val max = (1L shl (bits - 1)) - 1
    private val min = -(1L shl (bits - 1))
    private var seed = 0x2545F4914F6CDD1DL

    private fun random(): Double {
        seed = seed xor (seed shl 13)
        seed = seed xor (seed ushr 7)
        seed = seed xor (seed shl 17)
        return (seed ushr 11) * (1.0 / (1L shl 53))
    }

    fun quantise(v: Float): Int {
        val d = if (dither) random() - random() else 0.0
        return (v * scale + d).roundToLong().coerceIn(min, max).toInt()
    }
}

/** Writes all of [buffer] to [channel] at its position. */
internal fun FileChannel.writeAll(buffer: ByteBuffer) {
    while (buffer.hasRemaining()) write(buffer)
}

/**
 * WAV: 16 or 24-bit integer, or 32-bit float. Leaves room for an RF64 header and uses it if the
 * data passes 4 GB, which plain WAV can't describe.
 */
class WavWriter(
    private val out: FileChannel,
    private val channels: Int,
    private val rate: Int,
    private val bits: Int,
    private val float: Boolean,
    dither: Boolean = true,
) : AudioWriter {
    private val bytesPerSample = bits / 8
    private val quantiser = Quantiser(bits, dither)
    private val extensible = channels > 2
    private val fmtSize = if (extensible) 40 else if (float) 18 else 16
    /** Where the data chunk's size goes, and the data starts. */
    private val dataSizeAt: Long
    private val dataAt: Long
    private val factAt: Long
    private var frames = 0L
    private var buffer = ByteBuffer.allocate(0)

    init {
        require(bits == 16 || bits == 24 || (bits == 32 && float))
        val h = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()).putInt(0).put("WAVE".toByteArray())
        // Space for a ds64 chunk, should the file need to become RF64.
        h.put("JUNK".toByteArray()).putInt(28).put(ByteArray(28))
        h.put("fmt ".toByteArray()).putInt(fmtSize)
        h.putShort((if (extensible) 0xFFFE else if (float) 3 else 1).toShort())
        h.putShort(channels.toShort()).putInt(rate).putInt(rate * channels * bytesPerSample)
        h.putShort((channels * bytesPerSample).toShort()).putShort(bits.toShort())
        if (extensible) {
            h.putShort(22).putShort(bits.toShort()).putInt(0)
            // The sub-format GUID: PCM or float, then the standard tail.
            h.putShort((if (float) 3 else 1).toShort())
            h.put(byteArrayOf(0, 0, 0, 0, 0x10, 0, 0x80.toByte(), 0, 0, 0xAA.toByte(), 0, 0x38, 0x9B.toByte(), 0x71))
        } else if (float) {
            h.putShort(0)
        }
        factAt = if (float) {
            h.put("fact".toByteArray()).putInt(4)
            h.position().toLong().also { h.putInt(0) }
        } else -1
        h.put("data".toByteArray())
        dataSizeAt = h.position().toLong()
        h.putInt(0)
        dataAt = h.position().toLong()
        h.flip()
        out.position(0)
        out.truncate(0)
        out.writeAll(h)
    }

    override fun write(data: FloatArray, frames: Int) {
        val n = frames * channels
        if (buffer.capacity() < n * bytesPerSample) buffer = ByteBuffer.allocate(n * bytesPerSample).order(ByteOrder.LITTLE_ENDIAN)
        buffer.clear()
        for (i in 0 until n) {
            when {
                float -> buffer.putFloat(data[i])
                bits == 16 -> buffer.putShort(quantiser.quantise(data[i]).toShort())
                else -> {
                    val v = quantiser.quantise(data[i])
                    buffer.put(v.toByte()).put((v shr 8).toByte()).put((v shr 16).toByte())
                }
            }
        }
        buffer.flip()
        out.writeAll(buffer)
        this.frames += frames
    }

    override fun finish() {
        val dataBytes = frames * channels * bytesPerSample
        // Odd-length data gets a pad byte.
        if (dataBytes % 2 == 1L) out.writeAll(ByteBuffer.wrap(byteArrayOf(0)))
        val riffSize = dataAt - 8 + dataBytes + dataBytes % 2
        val b = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN)
        fun put(at: Long, fill: ByteBuffer.() -> Unit) {
            b.clear()
            b.fill()
            b.flip()
            out.position(at)
            out.writeAll(b)
        }
        if (riffSize <= 0xFFFFFFFFL) {
            put(4) { putInt(riffSize.toInt()) }
            put(dataSizeAt) { putInt(dataBytes.toInt()) }
            if (factAt >= 0) put(factAt) { putInt(frames.toInt()) }
        } else {
            put(0) { put("RF64".toByteArray()).putInt(-1) }
            put(12) { put("ds64".toByteArray()).putInt(28).putLong(riffSize).putLong(dataBytes).putLong(frames).putInt(0) }
            put(dataSizeAt) { putInt(-1) }
            if (factAt >= 0) put(factAt) { putInt(-1) }
        }
        out.force(false)
    }

    override fun close() = out.close()
}

/**
 * FLAC, 16 or 24-bit, written here rather than by the platform's encoder, which can't do 24-bit
 * or fill in the header's length and checksum. Blocks of 4096 frames; each channel tries the
 * fixed predictors of order 0 to 4 and keeps the smallest, and stereo also tries left/side,
 * side/right and mid/side. Not as small as `flac -8`, much better than nothing.
 */
class FlacWriter(
    private val out: FileChannel,
    private val channels: Int,
    private val rate: Int,
    private val bits: Int,
    dither: Boolean = true,
) : AudioWriter {
    private val quantiser = Quantiser(bits, dither)
    private val pending = Array(channels) { IntArray(BLOCK) }
    private var filled = 0
    private var frameNumber = 0L
    private var total = 0L
    private var minFrame = Int.MAX_VALUE
    private var maxFrame = 0
    private val md5 = MessageDigest.getInstance("MD5")
    private val md5Bytes = ByteArray(BLOCK * channels * (bits / 8))
    private val bw = BitWriter()

    init {
        require(bits == 16 || bits == 24) { "FLAC at $bits bits" }
        require(channels in 1..8)
        out.position(0)
        out.truncate(0)
        out.writeAll(ByteBuffer.wrap(header()))
    }

    override fun write(data: FloatArray, frames: Int) {
        for (f in 0 until frames) {
            for (c in 0 until channels) pending[c][filled] = quantiser.quantise(data[f * channels + c])
            if (++filled == BLOCK) block()
        }
    }

    override fun finish() {
        if (filled > 0) block()
        out.position(0)
        out.writeAll(ByteBuffer.wrap(header()))
        out.force(false)
    }

    override fun close() = out.close()

    /** "fLaC" and the STREAMINFO block, with what's known so far. */
    private fun header(): ByteArray {
        val w = BitWriter()
        w.bits(0x664C6143, 32) // "fLaC"
        w.bits(1, 1) // Last metadata block.
        w.bits(0, 7) // STREAMINFO.
        w.bits(34, 24)
        w.bits(BLOCK.toLong(), 16)
        w.bits(BLOCK.toLong(), 16)
        w.bits(if (minFrame == Int.MAX_VALUE) 0 else minFrame.toLong(), 24)
        w.bits(maxFrame.toLong(), 24)
        w.bits(rate.toLong(), 20)
        w.bits((channels - 1).toLong(), 3)
        w.bits((bits - 1).toLong(), 5)
        w.bits(total, 36)
        val digest = if (total > 0) (md5.clone() as MessageDigest).digest() else ByteArray(16)
        for (byte in digest) w.bits(byte.toLong() and 0xFF, 8)
        return w.bytes()
    }

    private fun block() {
        val n = filled
        digest(n)
        bw.reset()
        val sizeCode = if (n == BLOCK) 12 else 7
        bw.bits(0xFFF8, 16)
        // Choose how to code the channels: independently, or stereo as a difference.
        val (assignment, subframes) = chooseChannels(n)
        bw.bits(sizeCode.toLong(), 4)
        bw.bits(0, 4) // Sample rate: as STREAMINFO says.
        bw.bits(assignment.toLong(), 4)
        bw.bits(if (bits == 16) 4 else 6, 3)
        bw.bits(0, 1)
        utf8(frameNumber++)
        if (sizeCode == 7) bw.bits((n - 1).toLong(), 16)
        bw.bits(crc8(bw.bytes()).toLong(), 8)
        for (s in subframes) s.write(bw)
        bw.align()
        val frame = bw.bytes()
        val crc = crc16(frame)
        val withCrc = frame + byteArrayOf((crc shr 8).toByte(), crc.toByte())
        out.writeAll(ByteBuffer.wrap(withCrc))
        minFrame = minOf(minFrame, withCrc.size)
        maxFrame = maxOf(maxFrame, withCrc.size)
        total += n
        filled = 0
    }

    /** The audio's MD5, as FLAC defines it: little-endian, interleaved, whole bytes. */
    private fun digest(n: Int) {
        val bytes = bits / 8
        var p = 0
        for (f in 0 until n) for (c in 0 until channels) {
            val v = pending[c][f]
            for (k in 0 until bytes) md5Bytes[p++] = (v shr (8 * k)).toByte()
        }
        md5.update(md5Bytes, 0, p)
    }

    private fun chooseChannels(n: Int): Pair<Int, List<Subframe>> {
        if (channels != 2) return (channels - 1) to (0 until channels).map { Subframe.best(pending[it], n, bits) }
        val l = pending[0]
        val r = pending[1]
        val side = IntArray(n) { l[it] - r[it] }
        val mid = IntArray(n) { (l[it] + r[it]) shr 1 }
        val sl = Subframe.best(l, n, bits)
        val sr = Subframe.best(r, n, bits)
        val ss = Subframe.best(side, n, bits + 1)
        val sm = Subframe.best(mid, n, bits)
        val options = listOf(
            1 to listOf(sl, sr), 8 to listOf(sl, ss), 9 to listOf(ss, sr), 10 to listOf(sm, ss),
        )
        return options.minBy { (_, s) -> s.sumOf { it.cost } }
    }

    /** The frame number in FLAC's UTF-8-like coding. */
    private fun utf8(v: Long) {
        if (v < 0x80) return bw.bits(v, 8)
        var bytes = 2
        while (v >= (1L shl (5 * bytes + 1))) bytes++
        bw.bits((0xFF00 shr bytes).toLong() and 0xFF or (v shr (6 * (bytes - 1))), 8)
        for (i in bytes - 2 downTo 0) bw.bits(0x80L or ((v shr (6 * i)) and 0x3F), 8)
    }

    /** One channel of one block, coded the cheapest way found. */
    private class Subframe(val cost: Long, val write: (BitWriter) -> Unit) {
        companion object {
            fun best(x: IntArray, n: Int, bits: Int): Subframe {
                if ((1 until n).all { x[it] == x[0] }) {
                    return Subframe(8L + bits) { w -> w.bits(0, 8); w.signed(x[0], bits) }
                }
                var best = Subframe(8L + n.toLong() * bits) { w ->
                    w.bits(2, 8) // VERBATIM
                    for (i in 0 until n) w.signed(x[i], bits)
                }
                val residual = IntArray(n)
                for (order in 0..minOf(4, n - 1)) {
                    fixedResidual(x, n, order, residual)
                    val r = residual.copyOf(n)
                    val coding = RiceCoding.best(r, n, order, bits > 16) ?: continue
                    val cost = 8L + order.toLong() * bits + coding.cost
                    if (cost < best.cost) {
                        best = Subframe(cost) { w ->
                            w.bits((0x08 or order).toLong() shl 1, 8) // FIXED (001xxx), no wasted bits.
                            for (i in 0 until order) w.signed(x[i], bits)
                            coding.write(w)
                        }
                    }
                }
                return best
            }

            private fun fixedResidual(x: IntArray, n: Int, order: Int, out: IntArray) {
                for (i in order until n) {
                    out[i] = when (order) {
                        0 -> x[i]
                        1 -> x[i] - x[i - 1]
                        2 -> x[i] - 2 * x[i - 1] + x[i - 2]
                        3 -> x[i] - 3 * x[i - 1] + 3 * x[i - 2] - x[i - 3]
                        else -> x[i] - 4 * x[i - 1] + 6 * x[i - 2] - 4 * x[i - 3] + x[i - 4]
                    }
                }
            }
        }
    }

    /** Partitioned Rice coding of a residual: the partition order and parameters that cost least. */
    private class RiceCoding(val cost: Long, val write: (BitWriter) -> Unit) {
        companion object {
            fun best(r: IntArray, n: Int, order: Int, wide: Boolean): RiceCoding? {
                val maxParam = if (wide) 30 else 14
                val u = LongArray(n) { if (it < order) 0 else zigzag(r[it]) }
                var best: RiceCoding? = null
                for (p in 0..8) {
                    if (n % (1 shl p) != 0 || (n shr p) <= order) break
                    val parts = 1 shl p
                    val len = n shr p
                    val params = IntArray(parts)
                    var cost = 2L + 4
                    for (k in 0 until parts) {
                        val from = if (k == 0) order else k * len
                        val to = (k + 1) * len
                        var sum = 0L
                        for (i in from until to) sum += u[i]
                        val count = to - from
                        var bestK = 0
                        var bestBits = Long.MAX_VALUE
                        val guess = if (count == 0 || sum == 0L) 0 else (63 - java.lang.Long.numberOfLeadingZeros(maxOf(1, sum / count)))
                        for (kk in maxOf(0, guess - 1)..minOf(maxParam, guess + 1)) {
                            var bitsUsed = 0L
                            for (i in from until to) bitsUsed += (u[i] shr kk) + 1 + kk
                            if (bitsUsed < bestBits) {
                                bestBits = bitsUsed
                                bestK = kk
                            }
                        }
                        params[k] = bestK
                        cost += (if (wide) 5 else 4) + bestBits
                    }
                    if (best == null || cost < best.cost) {
                        val pp = p
                        best = RiceCoding(cost) { w ->
                            w.bits(if (wide) 1 else 0, 2)
                            w.bits(pp.toLong(), 4)
                            for (k in 0 until parts) {
                                w.bits(params[k].toLong(), if (wide) 5 else 4)
                                val from = if (k == 0) order else k * len
                                for (i in from until (k + 1) * len) w.rice(u[i], params[k])
                            }
                        }
                    }
                }
                return best
            }

            private fun zigzag(v: Int): Long = ((v.toLong() shl 1) xor (v.toLong() shr 63))
        }
    }

    companion object {
        const val BLOCK = 4096

        private val CRC8 = IntArray(256) { i ->
            var c = i
            repeat(8) { c = if (c and 0x80 != 0) (c shl 1) xor 0x07 else c shl 1 }
            c and 0xFF
        }
        private val CRC16 = IntArray(256) { i ->
            var c = i shl 8
            repeat(8) { c = if (c and 0x8000 != 0) (c shl 1) xor 0x8005 else c shl 1 }
            c and 0xFFFF
        }

        fun crc8(b: ByteArray): Int {
            var c = 0
            for (x in b) c = CRC8[c xor (x.toInt() and 0xFF)]
            return c
        }

        fun crc16(b: ByteArray): Int {
            var c = 0
            for (x in b) c = ((c shl 8) xor CRC16[(c shr 8) xor (x.toInt() and 0xFF)]) and 0xFFFF
            return c
        }
    }
}

/** Bits, most significant first, into a growing byte array. */
internal class BitWriter {
    private var buf = ByteArray(1 shl 16)
    private var size = 0
    private var acc = 0L
    private var count = 0

    fun reset() {
        size = 0
        acc = 0
        count = 0
    }

    fun bits(value: Long, n: Int) {
        var left = n
        while (left > 0) {
            val take = minOf(left, 32)
            left -= take
            acc = (acc shl take) or ((value ushr left) and ((1L shl take) - 1))
            count += take
            while (count >= 8) {
                count -= 8
                put((acc ushr count).toInt())
            }
        }
    }

    fun signed(v: Int, n: Int) = bits(v.toLong() and ((1L shl n) - 1), n)

    fun rice(u: Long, k: Int) {
        var q = u ushr k
        while (q >= 32) {
            bits(0, 32)
            q -= 32
        }
        bits(1, q.toInt() + 1)
        if (k > 0) bits(u and ((1L shl k) - 1), k)
    }

    fun align() {
        if (count > 0) bits(0, 8 - count)
    }

    private fun put(b: Int) {
        if (size == buf.size) buf = buf.copyOf(size * 2)
        buf[size++] = b.toByte()
    }

    /** Whole bytes so far. */
    fun bytes(): ByteArray = buf.copyOf(size)
}
