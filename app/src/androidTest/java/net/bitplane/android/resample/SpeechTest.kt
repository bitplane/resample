package net.bitplane.android.resample

import android.net.Uri
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.bitplane.android.resample.audio.Document
import net.bitplane.android.resample.audio.Piece
import net.bitplane.android.resample.audio.Store
import net.bitplane.android.resample.fx.Range
import net.bitplane.android.resample.io.Importer
import net.bitplane.android.resample.ml.Models
import net.bitplane.android.resample.ml.SpeechMap
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The speech detector on real speech, made by the phone's own text-to-speech. */
@RunWith(AndroidJUnit4::class)
class SpeechTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun speak(text: String, file: File): Boolean {
        val ready = CountDownLatch(1)
        var ok = false
        lateinit var tts: TextToSpeech
        tts = TextToSpeech(context) { status -> ok = status == TextToSpeech.SUCCESS; ready.countDown() }
        ready.await(10, TimeUnit.SECONDS)
        if (!ok) return false
        tts.language = Locale.UK
        val done = CountDownLatch(1)
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) = done.countDown()
            @Deprecated("Deprecated in Java") override fun onError(id: String?) = done.countDown()
        })
        tts.synthesizeToFile(text, null, file, "test")
        done.await(30, TimeUnit.SECONDS)
        tts.shutdown()
        return file.length() > 1000
    }

    @Test fun findsSpeechAndNotSilence() {
        Models.open = { context.assets.open(it) }
        val dir = File(context.cacheDir, "speech-test").apply { deleteRecursively(); mkdirs() }
        val wav = File(dir, "speech.wav")
        assumeTrue("no text-to-speech here", speak("The quick brown fox jumps over the lazy dog, twice, while I keep talking for a while.", wav))
        val store = Store(File(dir, "sources"))
        val source = Importer(context, store).import(Uri.fromFile(wav), {}, { false })
        val rate = source.sampleRate
        // Speech, two seconds of silence, speech.
        val doc = Document(rate, source.channels, listOf(Piece(source, 0, source.frames), Piece.silence(2L * rate), Piece(source, 0, source.frames)))
        val t0 = System.nanoTime()
        val map = SpeechMap.of(Range(doc, 0, doc.frames), rate, {}, { false })!!
        val seconds = (System.nanoTime() - t0) / 1e9
        Log.i("SpeechTest", "%.1f s of audio in %.2f s: %.0fx real time".format(doc.frames / rate.toDouble(), seconds, doc.frames / rate / seconds))
        val speech = map.ranges(doc.frames, 0.5f, 0, (0.3 * rate).toLong())
        Log.i("SpeechTest", "speech at " + speech.joinToString { "%.2f-%.2f".format(it.first / rate.toDouble(), (it.last + 1) / rate.toDouble()) })
        // Nothing in the middle of the silence; most of each spoken part found.
        val gap = source.frames + rate / 2 until source.frames + 3L * rate / 2
        assertTrue(speech.none { it.first < gap.last && it.last > gap.first })
        val found = speech.sumOf { r -> (r.last + 1 - r.first) }
        assertTrue("found ${found / rate.toDouble()} s of speech", found > source.frames)
    }

    @Test fun anHourGoesQuickly() {
        Models.open = { context.assets.open(it) }
        val dir = File(context.cacheDir, "speech-speed").apply { deleteRecursively(); mkdirs() }
        val rate = 44100
        val r = kotlin.random.Random(1)
        val minute = FloatArray(60 * rate) { (r.nextFloat() * 2 - 1) * 0.1f }
        val source = Store(dir).writer(1, rate, net.bitplane.android.resample.audio.Encoding.F32).apply { write(minute, minute.size) }.finish()
        // Ten minutes, by repeating the same minute.
        val doc = Document(rate, 1, List(10) { Piece(source, 0, source.frames) })
        val t0 = System.nanoTime()
        SpeechMap.of(Range(doc, 0, doc.frames), rate, {}, { false })!!
        val seconds = (System.nanoTime() - t0) / 1e9
        Log.i("SpeechTest", "ten minutes at 44.1 kHz in %.1f s: %.0fx real time".format(seconds, 600 / seconds))
        assertTrue(600 / seconds > 25)
    }
}
