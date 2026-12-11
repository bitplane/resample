package net.bitplane.android.resample

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.bitplane.android.resample.audio.Document
import net.bitplane.android.resample.audio.Encoding
import net.bitplane.android.resample.audio.Store
import net.bitplane.android.resample.fx.Effects
import net.bitplane.android.resample.fx.Dereverb
import net.bitplane.android.resample.fx.ClipFix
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

    /**
     * The slow paths that are allowed to be slow, measured but not held to real time: the thorough
     * clip fix on heavily clipped audio, and learning a room for reverb reduction.
     */
    @Test fun slowPathsAreMeasured() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(context.cacheDir, "slow-test").apply { deleteRecursively(); mkdirs() }
        val rate = 48000
        val seconds = 10
        val r = Random(3)
        // Noise clipped hard: about half its samples flat.
        val data = FloatArray(seconds * rate * 2) { ((r.nextFloat() * 2 - 1) * 0.3f).coerceIn(-0.15f, 0.15f) }
        val source = Store(dir).writer(2, rate, Encoding.F32).apply { write(data, seconds * rate) }.finish()
        val range = Range(Document.of(source), 0, source.frames)
        val buf = FloatArray(4096 * 2)
        val v = Values(ClipFix).also { it["method"] = 1.0 }
        val out = ClipFix.output(Range(range.doc, 0, rate.toLong()), rate, v, 0)
        var t0 = System.nanoTime()
        var at = 0L
        while (at < out.frames) {
            val n = minOf(out.frames - at, 4096L).toInt()
            out.read(at, n, buf)
            at += n
        }
        Log.i("SpeedTest", "clip_fix thorough: %.2fx real time".format(1.0 / ((System.nanoTime() - t0) / 1e9)))
        t0 = System.nanoTime()
        Dereverb.analyse(range, rate, Values(Dereverb), {}, { false })
        Log.i("SpeedTest", "dereverb learning %d s: %.1f s".format(seconds, (System.nanoTime() - t0) / 1e9))
    }

    @Test fun spectrogramDrawsQuickly() = kotlinx.coroutines.runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(context.cacheDir, "spectro-test").apply { deleteRecursively(); mkdirs() }
        val rate = 48000
        val r = Random(2)
        val data = FloatArray(60 * rate * 2) { (r.nextFloat() * 2 - 1) * 0.3f }
        val doc = Document.of(Store(dir).writer(2, rate, Encoding.F32).apply { write(data, 60 * rate) }.finish())
        // A phone screen's worth: zoomed out to the minute, then in to a second.
        for ((label, perPixel) in listOf("minute" to 60.0 * rate / 1080, "second" to rate / 1080.0)) {
            val vp = net.bitplane.android.resample.ui.Viewport(0.0, perPixel, 1080, doc.frames)
            net.bitplane.android.resample.ui.Spectrogram.make(doc, vp, 1200)
            val t0 = System.nanoTime()
            repeat(3) { net.bitplane.android.resample.ui.Spectrogram.make(doc, vp, 1200) }
            val ms = (System.nanoTime() - t0) / 3e6
            Log.i("SpeedTest", "spectrogram $label: %.0f ms".format(ms))
            assertTrue("spectrogram $label took $ms ms", ms < 400)
        }
    }
}
