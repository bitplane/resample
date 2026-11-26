package net.bitplane.android.resample.audio

import net.bitplane.android.resample.fx.Range
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.math.PI
import kotlin.math.sin

class StatsTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun aSineMeasuresAsItShould() {
        val rate = 48000
        // A 1 kHz sine at -6 dBFS, with one clipped sample and a small DC offset.
        val amp = Math.pow(10.0, -6.0 / 20)
        val data = FloatArray(4 * rate) { (amp * sin(2 * PI * 1000 * it / rate) + 0.01).toFloat() }
        data[1000] = 1f
        val s = Store(tmp.root).writer(1, rate, Encoding.F32).apply { write(data, data.size) }.finish()
        val d = Document.of(s)
        val stats = Stats.measure(Range(d, 0, d.frames), rate, {}, { false })!!
        assertEquals(0.0, stats.peakDb, 0.01)
        assertEquals(-6.0, stats.rmsDb, 0.1)
        assertEquals(0.01, stats.dc[0], 0.001)
        assertEquals(1L, stats.clipped)
        // The spectrum peaks at 1 kHz, near -6 dB.
        val peakBin = stats.spectrum.indices.maxBy { stats.spectrum[it] }
        assertEquals(1000.0, peakBin * rate.toDouble() / stats.fftSize, rate.toDouble() / stats.fftSize)
        assertEquals(-6.0, stats.spectrum[peakBin], 1.5)
        // And so does the third-octave band around it.
        val band = stats.thirdOctaves().maxBy { it.second }
        assertEquals(1000.0, band.first, 10.0)
        assertTrue(band.second > -8)
    }
}
