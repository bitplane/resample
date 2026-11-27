package net.bitplane.android.resample

import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.bitplane.android.resample.audio.Selection
import net.bitplane.android.resample.fx.Bitcrush
import net.bitplane.android.resample.fx.Distortion
import net.bitplane.android.resample.fx.EQ_BANDS
import net.bitplane.android.resample.fx.Echo
import net.bitplane.android.resample.fx.Effect
import net.bitplane.android.resample.fx.Flanger
import net.bitplane.android.resample.fx.GraphicEq
import net.bitplane.android.resample.fx.Normalize
import net.bitplane.android.resample.fx.Paulstretch
import net.bitplane.android.resample.fx.Phaser
import net.bitplane.android.resample.fx.PitchShift
import net.bitplane.android.resample.fx.Repeat
import net.bitplane.android.resample.fx.Reverb
import net.bitplane.android.resample.fx.RingModulator
import net.bitplane.android.resample.fx.RobotVoice
import net.bitplane.android.resample.fx.WahWah
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Not a test: films the promo video's scenes in the real app, each its own screen recording, by
 * setting the editor's state the way the score (promo/out/cues.tsv) does: opening each voice,
 * selecting "sample" or "re", opening effects and moving their sliders to the values the soundtrack
 * used, previewing. Writes promo-video/NAME.mp4 and promo-video/scenes.tsv (when, in each
 * recording, its action starts) to the app's external files.
 *
 * Run with -e class net.bitplane.android.resample.PromoVideo -e split SECONDS (where "re" ends in
 * the lead voice, from cues.tsv). The voices must be in the app's external files, promo-voices/.
 */
@RunWith(AndroidJUnit4::class)
class PromoVideo {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val app = context.applicationContext as ResampleApp
    private val editor get() = app.editor
    private val voices = File(context.getExternalFilesDir(null), "promo-voices")
    private val out = File(context.getExternalFilesDir(null), "promo-video").apply { mkdirs() }
    private val log = StringBuilder("scene\taction\n")

    @Test
    fun film() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Only when asked for", args.getString("class")?.contains("PromoVideo") == true)
        val split = args.getString("split")!!.toDouble()
        val only = args.getString("scenes")?.split(",")?.toSet()

        context.startActivity(Intent(context, ResampleActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        Thread.sleep(2000)

        val lead = "emma_resample.wav"
        fun scene(name: String, file: String, body: () -> Unit) {
            if (only != null && name !in only) return
            main { editor.closeEffects(); editor.stop() }
            open(file)
            record(name, body)
        }

        // The word recorded: a real recording in the app, of the voice played out of the speaker.
        if (only == null || "record" in only) {
            main { editor.closeEffects(); editor.stop(); editor.newDocument() }
            Thread.sleep(800)
            record("record") {
                main { editor.startRecording() }
                Thread.sleep(200)
                val player = MediaPlayer.create(context, Uri.fromFile(File(voices, lead)))
                player.start()
                Thread.sleep(1400)
                player.release()
                main { editor.stopRecording() }
                Thread.sleep(800)
            }
        }

        // Then the clean word, played through, and "sample" selected and looped.
        scene("open", lead) { main { editor.play() }; Thread.sleep(1500) }
        scene("select", lead) {
            val rate = editor.document.sampleRate
            val a = (split * rate).toLong()
            val end = editor.document.frames
            animate(600) { t -> editor.select(Selection(a, a + maxOf(1L, ((end - a) * t).toLong()))) }
            main { editor.looping = true; editor.play() }
            Thread.sleep(2500)
        }

        // "sample" through each effect, sliders moving to the soundtrack's values.
        fun effect(name: String, file: String, e: Effect, select: (Long, Int) -> Selection?, vararg moves: Triple<String, Double, Double>) =
            scene(name, file) {
                main {
                    editor.select(select(editor.document.frames, editor.document.sampleRate))
                    editor.openEffects()
                    editor.choose(e)
                    for ((id, from, _) in moves) editor.setValue(id, from)
                }
                Thread.sleep(500)
                main { editor.preview() }
                animate(900) { t -> for ((id, from, to) in moves) editor.setValue(id, from + (to - from) * smooth(t)) }
                Thread.sleep(1500)
            }
        val sample = { frames: Long, rate: Int -> Selection((split * rate).toLong(), frames) }
        val re = { _: Long, rate: Int -> Selection(0, (split * rate).toLong()) }
        val all = { frames: Long, _: Int -> Selection(0, frames) }
        effect("echo", lead, Echo, sample, Triple("delay", 80.0, 300.0), Triple("feedback", 0.0, 45.0))
        effect("pitch", lead, PitchShift, sample, Triple("semitones", 0.0, 7.0))
        val radio = EQ_BANDS.zip(listOf(-12.0, -12.0, -6.0, 0.0, 2.0, 4.0, 2.0, 0.0, -8.0, -12.0)) { f, db -> Triple("b$f", 0.0, db) }
        effect("graphic_eq", lead, GraphicEq, sample, *radio.toTypedArray())
        effect("robot", lead, RobotVoice, sample, Triple("pitch", 300.0, 110.0))
        effect("flanger", lead, Flanger, sample, Triple("depth", 20.0, 90.0), Triple("feedback", 0.0, 70.0))
        effect("bitcrush", lead, Bitcrush, sample, Triple("bits", 16.0, 4.0), Triple("downsample", 1.0, 6.0))
        effect("reverb", lead, Reverb, sample, Triple("room", 20.0, 85.0), Triple("wet", -24.0, -3.0))

        // "re": selected and zoomed to, repeated more and more, then pitched up an octave.
        scene("re", lead) {
            val rate = editor.document.sampleRate
            val b = (split * rate).toLong()
            animate(500) { t -> editor.select(Selection(0, maxOf(1L, (b * t).toLong()))) }
            Thread.sleep(400)
            main { editor.zoomToSelection(); editor.looping = true; editor.play() }
            Thread.sleep(2000)
        }
        scene("search", lead) {
            main {
                editor.select(re(0, editor.document.sampleRate))
                editor.zoomToSelection()
                editor.openEffects()
            }
            Thread.sleep(700)
            val field = editable() ?: error("No search field")
            Thread.sleep(200)
            val word = "repeat"
            for (i in 1..word.length) {
                val text = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, word.take(i)) }
                field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, text)
                Thread.sleep(150)
            }
            Thread.sleep(1200)
        }
        scene("repeat", lead) {
            main {
                editor.select(re(0, editor.document.sampleRate))
                editor.zoomToSelection()
                editor.openEffects()
                editor.choose(Repeat)
            }
            Thread.sleep(500)
            main { editor.preview() }
            animate(4200) { t -> editor.setValue("times", (2 + 14 * t).toInt().toDouble()) }
            Thread.sleep(800)
        }
        effect("rise", lead, PitchShift, re, Triple("semitones", 0.0, 12.0))

        // Flite's quiet take normalized, then the drop: each voice's whole word, through its effect.
        effect("normalize", "flite_resample.wav", Normalize, all, Triple("peak", -24.0, -1.0))
        effect("ring_mod", "flite_resample_loud.wav", RingModulator, all, Triple("freq", 30.0, 220.0))
        effect("distortion", "fable_resample_excited.wav", Distortion, all, Triple("drive", 0.0, 24.0))
        effect("wah", "en-gb-x-gba-local_resample_excited.wav", WahWah, all, Triple("depth", 0.0, 90.0))
        effect("phaser", "emma_resample_excited.wav", Phaser, all, Triple("depth", 0.0, 90.0), Triple("feedback", 0.0, 60.0))

        // The wash, and the word as it was.
        effect("paulstretch", lead, Paulstretch, all, Triple("stretch", 1.5, 3.0))
        scene("original", lead) { main { editor.select(null); editor.play() }; Thread.sleep(2500) }

        main { editor.closeEffects(); editor.stop() }
        File(out, "scenes.tsv").writeText(log.toString())
        Log.i(TAG, "done: ${out.list()?.sorted()}")
    }

    /** The first editable field on screen: the effects search box. */
    private fun editable(): AccessibilityNodeInfo? {
        fun find(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (n == null) return null
            if (n.isEditable) return n
            for (i in 0 until n.childCount) find(n.getChild(i))?.let { return it }
            return null
        }
        repeat(20) {
            find(instrumentation.uiAutomation.rootInActiveWindow)?.let { return it }
            Thread.sleep(100)
        }
        return null
    }

    private fun smooth(t: Double) = t * t * (3 - 2 * t)

    /** Runs [step] with t from 0 to 1 over [millis], a frame at a time, on the main thread. */
    private fun animate(millis: Long, step: (Double) -> Unit) {
        val start = SystemClock.uptimeMillis()
        while (true) {
            val t = ((SystemClock.uptimeMillis() - start).toDouble() / millis).coerceAtMost(1.0)
            main { step(t) }
            if (t >= 1.0) break
            Thread.sleep(16)
        }
    }

    private fun main(block: () -> Unit) = instrumentation.runOnMainSync(block)

    /** Opens [file] from the voices and waits until it's shown. */
    private fun open(file: String) {
        main { editor.open(Uri.fromFile(File(voices, file))) }
        Thread.sleep(300)
        val until = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < until) {
            var done = false
            main { done = editor.busy == null && !editor.isOpening }
            if (done) break
            Thread.sleep(50)
        }
        main { editor.selectAll(); editor.zoomToSelection(); editor.select(null) }
        Thread.sleep(600)
    }

    /**
     * Records the screen while [body] runs, after a second's lead-in, and logs how far into the
     * recording the body began (the recorder takes a moment to start, which the edit measures).
     */
    private fun record(name: String, body: () -> Unit) {
        val file = "/sdcard/Movies/promo-$name.mp4"
        instrumentation.uiAutomation.executeShellCommand("rm -f $file").close()
        val proc = instrumentation.uiAutomation.executeShellCommand("screenrecord --bit-rate 16000000 $file")
        val started = SystemClock.uptimeMillis()
        Thread.sleep(1000)
        log.append("$name\t${(SystemClock.uptimeMillis() - started) / 1000.0}\n")
        body()
        Thread.sleep(300)
        instrumentation.uiAutomation.executeShellCommand("pkill -INT screenrecord").close()
        Thread.sleep(1200)
        proc.close()
        main { editor.stop(); editor.looping = false }
        Log.i(TAG, "filmed $name")
    }

    private companion object {
        const val TAG = "PromoVideo"
    }
}
