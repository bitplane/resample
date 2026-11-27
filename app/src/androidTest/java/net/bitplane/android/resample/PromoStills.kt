package net.bitplane.android.resample

import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaPlayer
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.bitplane.android.resample.audio.Selection
import net.bitplane.android.resample.fx.EQ_BANDS
import net.bitplane.android.resample.fx.Effect
import net.bitplane.android.resample.fx.GraphicEq
import net.bitplane.android.resample.fx.Reverb
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Not a test: takes the store screenshots in the real app, each screen set up the way a person
 * would leave it. Writes promo-stills/NAME.png to the app's external files.
 *
 * Run with -e class net.bitplane.android.resample.PromoStills -e split SECONDS (where "re" ends in
 * the lead voice). Needs promo-voices/ (emma_resample.wav, record_demo.wav, soundtrack.wav) in
 * the app's external files.
 */
@RunWith(AndroidJUnit4::class)
class PromoStills {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val app = context.applicationContext as ResampleApp
    private val editor get() = app.editor
    private val voices = File(context.getExternalFilesDir(null), "promo-voices")
    private val out = File(context.getExternalFilesDir(null), "promo-stills").apply { mkdirs() }

    @Test
    fun shoot() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Only when asked for", args.getString("class")?.contains("PromoStills") == true)
        val split = args.getString("split")!!.toDouble()
        val only = args.getString("stills")?.split(",")?.toSet()
        fun wanted(name: String) = only == null || name in only

        context.startActivity(Intent(context, ResampleActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        Thread.sleep(2000)
        val wasSpectrogram = editor.spectrogramView
        main { editor.spectrogramView = false }

        // Recording, mid-phrase: the waveform growing, the meter lit.
        if (wanted("record")) {
            main { editor.closeEffects(); editor.stop(); editor.newDocument() }
            Thread.sleep(800)
            main { editor.startRecording() }
            Thread.sleep(300)
            val player = MediaPlayer.create(context, Uri.fromFile(File(voices, "record_demo.wav")))
            player.start()
            Thread.sleep(3300)
            shot("record")
            Thread.sleep(500)
            player.release()
            main { editor.stopRecording() }
            Thread.sleep(800)
        }

        // An effect on "sample", previewing, its result drawn over the waveform.
        fun effect(name: String, e: Effect, vararg set: Pair<String, Double>) {
            if (!wanted(name)) return
            open("emma_resample.wav")
            main {
                val rate = editor.document.sampleRate
                editor.select(Selection((split * rate).toLong(), editor.document.frames))
                editor.openEffects()
                editor.choose(e)
                for ((id, v) in set) editor.setValue(id, v)
            }
            Thread.sleep(400)
            main { editor.preview() }
            Thread.sleep(1500)
            shot(name)
            main { editor.closeEffects(); editor.stop() }
        }
        val radio = listOf(-12.0, -12.0, -6.0, 0.0, 2.0, 4.0, 2.0, 0.0, -8.0, -12.0)
        effect("equalizer", GraphicEq, *EQ_BANDS.zip(radio) { f, db -> "b$f" to db }.toTypedArray())
        effect("reverb", Reverb, "room" to 85.0, "wet" to -3.0)

        // The spectrogram, on the promo soundtrack's "re-re-re" build.
        if (wanted("spectrogram")) {
            open("soundtrack.wav")
            main {
                editor.spectrogramView = true
                val rate = editor.document.sampleRate
                editor.select(Selection((19.2 * rate).toLong(), (21.0 * rate).toLong()))
                editor.viewport = editor.viewport.showing((14.4 * rate).toLong(), (21.6 * rate).toLong())
            }
            Thread.sleep(2500)
            shot("spectrogram")
        }

        main { editor.spectrogramView = wasSpectrogram; editor.select(null) }
        Log.i(TAG, "done: ${out.list()?.sorted()}")
    }

    private fun shot(name: String) {
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: error("No screenshot")
        File(out, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        Log.i(TAG, "shot $name ${bitmap.width}x${bitmap.height}")
    }

    private fun main(block: () -> Unit) = instrumentation.runOnMainSync(block)

    private fun open(file: String) {
        main { editor.closeEffects(); editor.stop(); editor.open(Uri.fromFile(File(voices, file))) }
        Thread.sleep(300)
        val until = SystemClock.uptimeMillis() + 15_000
        while (SystemClock.uptimeMillis() < until) {
            var done = false
            main { done = editor.busy == null && !editor.isOpening }
            if (done) break
            Thread.sleep(50)
        }
        main { editor.selectAll(); editor.zoomToSelection(); editor.select(null) }
        Thread.sleep(600)
    }

    private companion object {
        const val TAG = "PromoStills"
    }
}
