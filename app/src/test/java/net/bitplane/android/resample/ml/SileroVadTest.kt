package net.bitplane.android.resample.ml

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The Kotlin port against the official ONNX model's output (tools/silero_reference.py). */
class SileroVadTest {
    private fun floats(name: String): FloatArray {
        val b = ByteBuffer.wrap(javaClass.getResourceAsStream("/silero/$name")!!.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        return FloatArray(b.remaining()).also { b.get(it) }
    }

    @Test fun matchesOnnxRuntime() {
        val weights = File("src/main/assets/models/silero_vad.bin").inputStream().use { SileroWeights.read(it) }
        val vad = SileroVad(weights)
        val input = floats("input.f32")
        val want = floats("probabilities.f32")
        for (k in want.indices) {
            val got = vad.process(input, k * SileroVad.CHUNK)
            assertEquals("chunk $k", want[k], got, 1e-4f)
        }
    }
}

class SpeechMapTest {
    @Test fun rangesHoldOnPadAndJoin() {
        // 16 kHz, so each step is 512 frames. Speech at steps 2-4 and 6-7 (a one-step dip between).
        val p = floatArrayOf(0f, 0f, 0.9f, 0.9f, 0.9f, 0.4f, 0.9f, 0.9f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)
        val map = SpeechMap(p, 16000)
        // 0.4 is above 0.5 - 0.15: the detector holds on through it.
        assertEquals(listOf(1024L until 4096L), map.ranges(8192, 0.5f, 0, 0))
        // Padding of 100 each side.
        assertEquals(listOf(924L until 4196L), map.ranges(8192, 0.5f, 100, 0))
        // With a lower hold, the dip splits it, and a gap allowance joins it back.
        val split = SpeechMap(floatArrayOf(0f, 0f, 0.9f, 0.9f, 0.9f, 0.1f, 0.9f, 0.9f, 0f), 16000)
        assertEquals(2, split.ranges(4608, 0.5f, 0, 0).size)
        assertEquals(1, split.ranges(4608, 0.5f, 0, 1000).size)
    }
}
