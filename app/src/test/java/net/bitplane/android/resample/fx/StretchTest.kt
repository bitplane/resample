package net.bitplane.android.resample.fx

import net.bitplane.android.resample.audio.Document
import net.bitplane.android.resample.audio.Encoding
import net.bitplane.android.resample.audio.Samples
import net.bitplane.android.resample.audio.Store
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/** Pitch shifting and tempo change keep sounds where they were: no fade-in, no drift. */
class StretchTest {
    @get:Rule val tmp = TemporaryFolder()

    private val rate = 24000
    private val n = rate

    private fun doc(data: FloatArray) = Document.of(Store(tmp.root).writer(1, rate, Encoding.F32).apply { write(data, n) }.finish())

    /** RMS in each millisecond of [x]. */
    private fun levels(x: Samples): List<Double> {
        val out = FloatArray(n).also { x.read(0, n, it) }
        val w = rate / 1000
        return (0 until 1000).map { k -> sqrt((0 until w).sumOf { (out[k * w + it] * out[k * w + it]).toDouble() } / w) }
    }

    private fun shifted(x: Document, st: Double) =
        PitchShift.output(Range(x, 0, x.frames), rate, Values(PitchShift).also { it["semitones"] = st }, 0)

    @Test fun fullLevelFromTheFirstMillisecond() {
        val tone = doc(FloatArray(n) { (0.5 * sin(2 * PI * 220 * it / rate)).toFloat() })
        for (st in listOf(-12.0, -5.0, 3.0, 7.0, 12.0)) {
            val first = levels(shifted(tone, st)).take(10).average() / 0.3536
            assertTrue("$st st: first 10 ms at $first of full level", first > 0.85)
        }
    }

    @Test fun soundsStayWhereTheyWere() {
        val burst = doc(FloatArray(n) { if (it in rate / 10 until rate * 3 / 10) (0.5 * sin(2 * PI * 220 * it / rate)).toFloat() else 0f })
        for (st in listOf(-12.0, -5.0, 0.5, 7.0, 12.0)) {
            val l = levels(shifted(burst, st))
            val on = l.indexOfFirst { it > 0.17 }
            val off = l.indexOfLast { it > 0.17 }
            // WSOLA nudges each slice by up to 12 ms to join it smoothly: that much, and no more.
            assertTrue("$st st: burst from $on to $off ms, wanted 100 to 300", abs(on - 100) <= 15 && abs(off - 300) <= 15)
        }
    }
}
