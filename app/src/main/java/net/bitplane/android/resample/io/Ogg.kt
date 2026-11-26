package net.bitplane.android.resample.io

import java.io.Closeable
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Opus in Ogg (RFC 7845), written here rather than by the platform's muxer, whose granule
 * positions put a strict decoder 312 frames out. The last page's granule marks the true end, so
 * the encoder's flush padding is trimmed off on playback and the length comes back exact.
 */
class OggOpusWriter(private val out: OutputStream, private val channels: Int, private val inputRate: Int) : Closeable {
    private val serial = 0x52534D50 // "RSMP"
    private var sequence = 0
    private val packets = ArrayList<ByteArray>()
    private var segments = 0
    /** Samples (at 48 kHz) of the packets written so far, pre-skip included. */
    private var granule = 0L
    private var preSkip = 312

    /** Writes the header pages. [codecConfig] is what the encoder gave as csd-0, if anything. */
    fun start(codecConfig: ByteArray?) {
        codecConfig?.let { preSkipFrom(it) }?.let { preSkip = it }
        val head = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
        head.put("OpusHead".toByteArray()).put(1).put(channels.toByte()).putShort(preSkip.toShort())
            .putInt(inputRate).putShort(0).put(0)
        page(listOf(head.array()), granule = 0, flags = BEGIN)
        val vendor = "Resample".toByteArray()
        val tags = ByteBuffer.allocate(8 + 4 + vendor.size + 4).order(ByteOrder.LITTLE_ENDIAN)
        tags.put("OpusTags".toByteArray()).putInt(vendor.size).put(vendor).putInt(0)
        page(listOf(tags.array()), granule = 0, flags = 0)
    }

    /** Adds one encoded packet. Pages go out about once a second. */
    fun packet(data: ByteArray) {
        val laces = data.size / 255 + 1
        if (segments + laces > 255) flush(0)
        packets += data
        segments += laces
        granule += samples(data)
        if (packets.size >= 50) flush(0)
    }

    /** Ends the stream, saying it's [frames] long (at the input rate), so the end trims exactly. */
    fun finish(frames: Long) {
        val end = preSkip + frames * 48000 / inputRate
        flush(END, minOf(granule, end))
        out.flush()
    }

    private fun flush(flags: Int, at: Long = granule) {
        if (packets.isEmpty() && flags != END) return
        page(packets.toList(), at, flags)
        packets.clear()
        segments = 0
    }

    private fun page(content: List<ByteArray>, granule: Long, flags: Int) {
        val lacing = ArrayList<Int>()
        for (p in content) {
            var n = p.size
            while (n >= 255) {
                lacing += 255
                n -= 255
            }
            lacing += n
        }
        val size = 27 + lacing.size + content.sumOf { it.size }
        val b = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        b.put("OggS".toByteArray()).put(0).put(flags.toByte()).putLong(granule).putInt(serial).putInt(sequence++)
        b.putInt(0) // CRC, filled in below.
        b.put(lacing.size.toByte())
        for (l in lacing) b.put(l.toByte())
        for (p in content) b.put(p)
        val bytes = b.array()
        val crc = crc(bytes)
        bytes[22] = crc.toByte()
        bytes[23] = (crc shr 8).toByte()
        bytes[24] = (crc shr 16).toByte()
        bytes[25] = (crc shr 24).toByte()
        out.write(bytes)
    }

    override fun close() = out.close()

    companion object {
        private const val BEGIN = 2
        private const val END = 4

        private val CRC = IntArray(256) { i ->
            var c = i shl 24
            repeat(8) { c = if (c and 0x80000000.toInt() != 0) (c shl 1) xor 0x04C11DB7 else c shl 1 }
            c
        }

        fun crc(b: ByteArray): Int {
            var c = 0
            for (x in b) c = (c shl 8) xor CRC[((c ushr 24) xor (x.toInt() and 0xFF)) and 0xFF]
            return c
        }

        /** Samples at 48 kHz in an Opus packet, from its table-of-contents byte (RFC 6716 3.1). */
        fun samples(packet: ByteArray): Int {
            if (packet.isEmpty()) return 0
            val toc = packet[0].toInt() and 0xFF
            val config = toc shr 3
            val frame = when {
                config < 12 -> intArrayOf(480, 960, 1920, 2880)[config and 3] // SILK
                config < 16 -> if (config and 1 == 0) 480 else 960 // Hybrid
                else -> intArrayOf(120, 240, 480, 960)[config and 3] // CELT
            }
            val count = when (toc and 3) {
                0 -> 1
                1, 2 -> 2
                else -> if (packet.size > 1) packet[1].toInt() and 0x3F else 0
            }
            return frame * count
        }

        /**
         * The pre-skip from the platform encoder's csd-0: either a bare OpusHead, or Android's
         * "AOPUSHDR" block holding one.
         */
        fun preSkipFrom(csd: ByteArray): Int? {
            val s = String(csd, Charsets.ISO_8859_1)
            val at = s.indexOf("OpusHead")
            if (at < 0 || at + 12 > csd.size) return null
            return (csd[at + 10].toInt() and 0xFF) or ((csd[at + 11].toInt() and 0xFF) shl 8)
        }
    }
}
