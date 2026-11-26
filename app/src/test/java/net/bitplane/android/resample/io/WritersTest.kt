package net.bitplane.android.resample.io

import net.bitplane.android.resample.audio.WavReader
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random

/** Files written here are read back by our reader and, where installed, by flac, ffmpeg and sox. */
class WritersTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun signal(frames: Int, channels: Int): FloatArray {
        val r = Random(7)
        return FloatArray(frames * channels) { i ->
            val f = i / channels
            val c = i % channels
            (0.6 * sin(2 * PI * (220 + 110 * c) * f / 44100) + 0.05 * (r.nextFloat() - 0.5)).toFloat()
        }
    }

    private fun write(file: File, w: (java.nio.channels.FileChannel) -> AudioWriter, data: FloatArray, channels: Int) {
        RandomAccessFile(file, "rw").channel.use { ch ->
            val writer = w(ch)
            // Uneven chunks, to cross block boundaries.
            var at = 0
            val frames = data.size / channels
            var step = 1000
            while (at < frames) {
                val n = minOf(step, frames - at)
                writer.write(data.copyOfRange(at * channels, (at + n) * channels), n)
                at += n
                step = step * 7 % 5000 + 1
            }
            writer.finish()
        }
    }

    private fun readWav(file: File): Pair<WavReader, FloatArray> {
        val r = WavReader(file.inputStream().buffered())
        val out = FloatArray((r.frames!! * r.channels).toInt())
        var at = 0
        val buf = FloatArray(4096 * r.channels)
        while (true) {
            val n = r.read(buf, 4096)
            if (n == 0) break
            buf.copyInto(out, at, 0, n * r.channels)
            at += n * r.channels
        }
        return r to out
    }

    private fun tool(vararg cmd: String): Boolean = runCatching {
        ProcessBuilder(*cmd).redirectErrorStream(true).start().let { p -> p.inputStream.readBytes(); p.waitFor() == 0 }
    }.getOrDefault(false)

    private fun has(name: String) = tool("which", name)

    private fun rawFloats(file: File): FloatArray {
        val b = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        return FloatArray(b.remaining()).also { b.get(it) }
    }

    @Test fun wavRoundTrips() {
        val data = signal(10_000, 2)
        for ((bits, float) in listOf(16 to false, 24 to false, 32 to true)) {
            val f = File(tmp.root, "$bits.wav")
            write(f, { WavWriter(it, 2, 44100, bits, float, dither = false) }, data, 2)
            val (r, back) = readWav(f)
            assertEquals(2, r.channels)
            assertEquals(44100, r.sampleRate)
            assertEquals(10_000L, r.frames)
            val step = if (float) 0f else 1f / (1 shl (bits - 1))
            for (i in data.indices) assertEquals("$bits-bit sample $i", data[i], back[i], step)
        }
    }

    @Test fun multichannelWavIsExtensibleAndOthersCanReadIt() {
        val data = signal(3000, 3)
        val f = File(tmp.root, "three.wav")
        write(f, { WavWriter(it, 3, 44100, 24, false, dither = false) }, data, 3)
        assertEquals(3, readWav(f).first.channels)
        assumeTrue(has("sox"))
        assertTrue(tool("sox", f.path, "-n", "stat"))
    }

    @Test fun ditherIsTinyAndCentred() {
        val q = Quantiser(16, dither = true)
        val values = IntArray(100_000) { q.quantise(0f) }
        assertTrue(values.all { abs(it) <= 1 })
        assertEquals(0.0, values.average(), 0.01)
    }

    @Test fun flacIsLosslessAndValid() {
        for ((channels, bits) in listOf(1 to 16, 2 to 16, 2 to 24, 3 to 24)) {
            val frames = 3 * FlacWriter.BLOCK + 123
            val data = signal(frames, channels)
            val f = File(tmp.root, "t$channels-$bits.flac")
            write(f, { FlacWriter(it, channels, 44100, bits, dither = false) }, data, channels)
            // Smaller than raw PCM: it actually compressed.
            assertTrue("$channels ch $bits bit: ${f.length()}", f.length() < frames.toLong() * channels * bits / 8)
            if (has("flac")) assertTrue("flac -t on $f", tool("flac", "-t", "-s", f.path))
            if (has("ffmpeg")) {
                val raw = File(tmp.root, "t$channels-$bits.f32")
                assertTrue(tool("ffmpeg", "-loglevel", "error", "-y", "-i", f.path, "-f", "f32le", "-c:a", "pcm_f32le", raw.path))
                val back = rawFloats(raw)
                assertEquals(data.size, back.size)
                val step = 1f / (1 shl (bits - 1))
                // Quantised once by us; the decoded value must be that exact step.
                val q = Quantiser(bits, dither = false)
                for (i in data.indices) assertEquals("sample $i", q.quantise(data[i]) * step, back[i], step / 4)
            }
        }
    }

    @Test fun flacHandlesSilenceAndFullScale() {
        val data = FloatArray(5000 * 2) { i -> if (i < 4000) 0f else if (i % 2 == 0) 1f else -1f }
        val f = File(tmp.root, "edges.flac")
        write(f, { FlacWriter(it, 2, 48000, 16, dither = false) }, data, 2)
        assumeTrue(has("flac"))
        assertTrue(tool("flac", "-t", "-s", f.path))
    }

    @Test fun bitWriterPacksMostSignificantFirst() {
        val w = BitWriter()
        w.bits(0b101, 3)
        w.bits(0b11111, 5)
        w.rice(9, 2) // q = 2: "001", then "01".
        w.align()
        assertArrayEquals(byteArrayOf(0xBF.toByte(), 0x28), w.bytes())
    }
}

class OggTest {
    @Test fun crcMatchesTheOggPolynomial() {
        // "OggS" header bytes with a zero CRC field hash to a known value; a page is checked by
        // ffmpeg in the device tests, so here just the table's first entries.
        assertEquals(0, OggOpusWriter.crc(ByteArray(0)))
        assertEquals(0x04C11DB7, OggOpusWriter.crc(byteArrayOf(1)))
    }

    @Test fun packetDurationsFromTheTocByte() {
        // CELT 20 ms, one frame: config 31, code 0.
        assertEquals(960, OggOpusWriter.samples(byteArrayOf((31 shl 3).toByte())))
        // SILK 60 ms, two frames.
        assertEquals(5760, OggOpusWriter.samples(byteArrayOf(((3 shl 3) or 1).toByte())))
        // Code 3: count in the next byte.
        assertEquals(960 * 3, OggOpusWriter.samples(byteArrayOf(((31 shl 3) or 3).toByte(), 3)))
    }

    @Test fun preSkipFromAndroidsHeaderBlock() {
        val head = "AOPUSHDR".toByteArray() + ByteArray(8) + "OpusHead".toByteArray() + byteArrayOf(1, 1, 0x38, 0x01) + ByteArray(7)
        assertEquals(312, OggOpusWriter.preSkipFrom(head))
    }
}
