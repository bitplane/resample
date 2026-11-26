package net.bitplane.android.resample

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.bitplane.android.resample.audio.Document
import net.bitplane.android.resample.audio.Encoding
import net.bitplane.android.resample.audio.Store
import net.bitplane.android.resample.fx.Effects
import net.bitplane.android.resample.fx.Kind
import net.bitplane.android.resample.fx.NoiseReduction
import net.bitplane.android.resample.fx.Padded
import net.bitplane.android.resample.fx.Empty
import net.bitplane.android.resample.fx.Range
import net.bitplane.android.resample.fx.Values
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.random.Random

/** Every effect must run comfortably faster than real time on a phone, or preview stutters. */
@RunWith(AndroidJUnit4::class)
class SpeedTest {
    @Test fun everyEffectIsFasterThanRealTime() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(context.cacheDir, "speed-test").apply { deleteRecursively(); mkdirs() }
        val rate = 48000
        val seconds = 10
        val r = Random(1)
        val data = FloatArray(seconds * rate * 2) { (r.nextFloat() * 2 - 1) * 0.3f }
        val source = Store(dir).writer(2, rate, Encoding.F32).apply { write(data, seconds * rate) }.finish()
        val range = Range(Document.of(source), 0, source.frames)
        val slow = ArrayList<String>()
        val buf = FloatArray(4096 * 2)
        for (e in Effects.all) {
            val v = Values(e)
            // Settings that make each one actually work: speed and pitch away from 1.
            when (e.id) {
                "speed" -> v["speed"] = 150.0
                "tempo" -> v["tempo"] = 130.0
                "pitch" -> v["semitones"] = 5.0
            }
            val analysis = when {
                e.learns -> NoiseReduction.learn(Range(range.doc, 0, rate.toLong()), rate) { false }
                e.analyses -> e.analyse(range, rate, v, {}, { false })
                else -> null
            }
            val input = if (e.kind == Kind.Generate) Padded(Empty(2), range.frames) else range
            val out = e.output(input, rate, v, 0, analysis)
            val t0 = System.nanoTime()
            var at = 0L
            while (at < out.frames) {
                val n = minOf(out.frames - at, 4096L).toInt()
                out.read(at, n, buf)
                at += n
            }
            val took = (System.nanoTime() - t0) / 1e9
            // Preview plays the output in real time: what matters is output made per second.
            val factor = out.frames.toDouble() / rate / took
            Log.i("SpeedTest", "%-18s %6.1fx real time".format(e.id, factor))
            if (factor < 3) slow += "${e.id} ${"%.1f".format(factor)}x"
        }
        assertTrue("Too slow for live preview: $slow", slow.isEmpty())
    }
}
