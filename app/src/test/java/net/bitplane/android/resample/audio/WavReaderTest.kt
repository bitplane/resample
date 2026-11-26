package net.bitplane.android.resample.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Fixtures come from tools/make_fixtures.sh: sox and ffmpeg decode each one for the expected values. */
class WavReaderTest {
    private fun resource(name: String) = javaClass.getResourceAsStream("/wav/$name")!!.readBytes()

    private fun expected(name: String): FloatArray {
        val b = ByteBuffer.wrap(resource("$name.f32")).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        return FloatArray(b.remaining()).also { b.get(it) }
    }

    private fun check(name: String, channels: Int, tolerance: Float = 1e-7f) {
        val reader = WavReader(resource("$name.wav").inputStream())
        assertEquals(channels, reader.channels)
        assertEquals(44100, reader.sampleRate)
        val want = expected(name)
        assertEquals(want.size / channels.toLong(), reader.frames)
        // Read in odd-sized pieces, to cross buffer boundaries.
        val got = FloatArray(want.size)
        val chunk = FloatArray(333 * channels)
        var at = 0
        while (true) {
            val n = reader.read(chunk, 333)
            if (n == 0) break
            chunk.copyInto(got, at, 0, n * channels)
            at += n * channels
        }
        assertEquals(want.size, at)
        for (i in want.indices) assertEquals("$name sample $i", want[i], got[i], tolerance)
    }

    @Test fun unsigned8() = check("u8", 2)
    @Test fun signed16() = check("s16", 2)
    @Test fun signed24() = check("s24", 2)
    @Test fun signed24Extensible() = check("s24ext", 2)
    @Test fun signed32() = check("s32", 2)
    @Test fun float32WithFactChunk() = check("f32", 2)
    @Test fun float64() = check("f64", 2)
    @Test fun mono() = check("mono", 1)
    @Test fun threeChannels() = check("three", 3)
    @Test fun rf64WithListChunk() = check("rf64", 2)

    @Test fun recognisesWavHeaders() {
        assertTrue(WavReader.looksLikeWav(resource("s16.wav").copyOf(12)))
        assertTrue(WavReader.looksLikeWav(resource("rf64.wav").copyOf(12)))
        assertFalse(WavReader.looksLikeWav("ID3\u0004 not a wav!".toByteArray()))
    }

    @Test fun streamedDataSizeReadsToTheEnd() {
        // A header written before the length was known: data size 0xFFFFFFFF.
        val bytes = resource("s16.wav")
        val data = String(bytes, Charsets.ISO_8859_1).indexOf("data")
        for (i in 4..7) bytes[data + i] = 0xFF.toByte()
        val reader = WavReader(bytes.inputStream())
        assertEquals(null, reader.frames)
        val out = FloatArray(100_000)
        assertEquals(expected("s16").size / 2, reader.read(out, 50_000))
    }

    @Test(expected = UnsupportedOperationException::class)
    fun aLawIsLeftToThePlatform() {
        val bytes = resource("s16.wav")
        bytes[20] = 6 // format tag: A-law
        WavReader(ByteArrayInputStream(bytes))
    }
}
