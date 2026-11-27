package net.bitplane.android.resample

import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Not a test: films what Play's foreground service declarations ask to see. In each, a tap starts
 * the work, the app goes to the background (to Display settings), the notification shade shows the
 * ongoing notification, and back in the app the work has carried on.
 *
 * - policy-playback.mp4: FOREGROUND_SERVICE_MEDIA_PLAYBACK, playback carrying on in the background.
 * - policy-recording.mp4: FOREGROUND_SERVICE_MICROPHONE, recording carrying on in the background.
 *
 * Run with -e class net.bitplane.android.resample.PolicyVideos; writes to /sdcard/Movies/. Needs
 * promo-voices/soundtrack.wav in the app's external files.
 */
@RunWith(AndroidJUnit4::class)
class PolicyVideos {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val app = context.applicationContext as ResampleApp
    private val editor get() = app.editor
    private val voices = File(context.getExternalFilesDir(null), "promo-voices")
    private val component = "net.bitplane.android.resample/.ResampleActivity"

    @Test
    fun film() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Only when asked for", args.getString("class")?.contains("PolicyVideos") == true)
        val touches = shell("settings get system show_touches").trim()
        shell("settings put system show_touches 1")
        try {
            playback()
            recording()
        } finally {
            shell("settings put system show_touches ${if (touches == "1") 1 else 0}")
        }
    }

    private fun playback() {
        context.startActivity(Intent(context, ResampleActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        Thread.sleep(1500)
        open("soundtrack.wav")
        record("policy-playback") {
            Thread.sleep(1500)
            tap(context.getString(R.string.play))
            Thread.sleep(3000)
            away()
            shell("am start -n $component")
            Thread.sleep(3500)
            tap(context.getString(R.string.pause))
            Thread.sleep(1500)
        }
    }

    private fun recording() {
        shell("am start -n $component")
        Thread.sleep(1000)
        main { editor.stop(); editor.newDocument() }
        Thread.sleep(1000)
        // Something for the microphone to hear.
        val player = MediaPlayer.create(context, Uri.fromFile(File(voices, "soundtrack.wav")))
        player.isLooping = true
        player.start()
        try {
            record("policy-recording") {
                Thread.sleep(1500)
                tap(context.getString(R.string.record))
                Thread.sleep(3000)
                away()
                shell("am start -n $component")
                Thread.sleep(3500)
                tap(context.getString(R.string.stop_recording))
                Thread.sleep(2000)
            }
        } finally {
            player.release()
        }
    }

    /** Leaves for Display settings, shows the notification shade, and closes it again. */
    private fun away() {
        // Display settings: somewhere else, with nothing personal on screen (the main Settings page
        // shows the account's name and photo).
        shell("am start -a android.settings.DISPLAY_SETTINGS")
        Thread.sleep(2500)
        shell("cmd statusbar expand-notifications")
        Thread.sleep(4500)
        shell("cmd statusbar collapse")
        Thread.sleep(2000)
    }

    /** Taps the on-screen control labelled [label], as a finger would. */
    private fun tap(label: String) {
        val node = find(label) ?: error("Nothing labelled $label on screen")
        val r = android.graphics.Rect().also { node.getBoundsInScreen(it) }
        shell("input tap ${r.centerX()} ${r.centerY()}")
    }

    private fun find(label: String): AccessibilityNodeInfo? {
        fun walk(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (n == null) return null
            if (n.contentDescription?.toString() == label || n.text?.toString() == label) return n
            for (i in 0 until n.childCount) walk(n.getChild(i))?.let { return it }
            return null
        }
        repeat(30) {
            walk(instrumentation.uiAutomation.rootInActiveWindow)?.let { return it }
            Thread.sleep(100)
        }
        return null
    }

    /** Runs a shell command and waits for it to finish. */
    private fun shell(command: String): String {
        val pfd = instrumentation.uiAutomation.executeShellCommand(command)
        return android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().readText()
    }

    private fun main(block: () -> Unit) = instrumentation.runOnMainSync(block)

    private fun open(file: String) {
        main { editor.stop(); editor.open(Uri.fromFile(File(voices, file))) }
        Thread.sleep(300)
        val until = SystemClock.uptimeMillis() + 15_000
        while (SystemClock.uptimeMillis() < until) {
            var done = false
            main { done = editor.busy == null && !editor.isOpening }
            if (done) break
            Thread.sleep(50)
        }
        main { editor.selectAll(); editor.zoomToSelection(); editor.select(null); editor.placeCursor(0) }
        Thread.sleep(600)
    }

    private fun record(name: String, body: () -> Unit) {
        val file = "/sdcard/Movies/$name.mp4"
        shell("rm -f $file")
        val proc = instrumentation.uiAutomation.executeShellCommand("screenrecord --bit-rate 12000000 $file")
        Thread.sleep(500)
        body()
        shell("pkill -INT screenrecord")
        Thread.sleep(1500)
        proc.close()
        Log.i(TAG, "filmed $name")
    }

    private companion object {
        const val TAG = "PolicyVideos"
    }
}
