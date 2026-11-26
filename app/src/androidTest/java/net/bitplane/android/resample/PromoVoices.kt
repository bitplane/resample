package net.bitplane.android.resample

import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Not a test: speaks the promo video's words with the phone's text-to-speech, in each of its
 * English voices that are on the phone, into the app's external files (promo/voices/google/).
 * Run on its own, with -e class net.bitplane.android.resample.PromoVoices, then adb pull.
 */
@RunWith(AndroidJUnit4::class)
class PromoVoices {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun speak() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Only when asked for", args.getString("class")?.contains("PromoVoices") == true)
        val ready = CountDownLatch(1)
        var ok = false
        lateinit var tts: TextToSpeech
        tts = TextToSpeech(context, { status -> ok = status == TextToSpeech.SUCCESS; ready.countDown() }, "com.google.android.tts")
        ready.await(20, TimeUnit.SECONDS)
        check(ok) { "No Google text-to-speech" }
        val out = File(context.getExternalFilesDir(null), "promo-voices").apply { mkdirs() }
        val voices = tts.voices.filter {
            it.locale.language == "en" && it.locale.country in setOf("GB", "US", "AU", "IN") &&
                !it.isNetworkConnectionRequired && "notInstalled" !in it.features
        }.sortedBy { it.name }
        Log.i(TAG, "voices: ${voices.joinToString { it.name }}")
        // "Ree-sample": spelt plainly, it comes out as "risample".
        val words = mapOf("resample" to "Ree-sample.", "resample_excited" to "Ree-sample!", "sample" to "Sample.", "re" to "Ree!")
        for (v in voices) {
            tts.voice = v
            for ((word, text) in words) {
                val done = CountDownLatch(1)
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) = done.countDown()
                    @Deprecated("Deprecated in Java")
                    override fun onError(id: String?) = done.countDown()
                })
                val file = File(out, "${v.name}_$word.wav")
                tts.synthesizeToFile(text, null, file, word)
                done.await(20, TimeUnit.SECONDS)
            }
        }
        tts.shutdown()
        Log.i(TAG, "wrote ${out.list()?.size} files to $out")
    }

    private companion object {
        const val TAG = "PromoVoices"
    }
}
