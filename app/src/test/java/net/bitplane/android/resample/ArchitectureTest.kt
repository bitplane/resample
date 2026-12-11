package net.bitplane.android.resample

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rules about where things happen, checked over the source so they can't drift as features are
 * added. See docs/design.md, "Rendering".
 */
class ArchitectureTest {
    private val main = File("src/main/java/net/bitplane/android/resample")

    private fun sources(dir: String) = File(main, dir).walk().filter { it.isFile && it.extension == "kt" }.toList()

    /**
     * Audio made by effects, the mix and conversions reaches the player, the screen and files only
     * through a render: the editor, the UI and the player never read samples themselves. The
     * waveform and spectrogram read the document itself, to draw it, which is allowed.
     */
    @Test fun onlyRendersReadAudio() {
        val allowed = mapOf("ui/Waveform.kt" to "doc.read(", "ui/Spectrogram.kt" to "doc.read(", "play/Player.kt" to "playable.samples.read(")
        val files = listOf(File(main, "Editor.kt")) + sources("ui") + sources("play") + File(main, "io/Exporter.kt")
        val bad = files.flatMap { f ->
            val rel = f.relativeTo(main).path
            f.readLines().withIndex()
                .filter { (_, line) -> Regex("""\.read\(""").containsMatchIn(line) && !line.trimStart().startsWith("*") }
                .filter { (_, line) -> allowed[rel]?.let { it in line } != true }
                .map { (i, line) -> "$rel:${i + 1}: ${line.trim()}" }
        }
        assertTrue("Reading audio outside a render:\n" + bad.joinToString("\n"), bad.isEmpty())
    }

    /** The player takes only what renders give it, so it can wait for them. */
    @Test fun thePlayerPlaysOnlyRenders() {
        val player = File(main, "play/Player.kt").readText()
        assertTrue(Regex("""fun play\(samples: Playable""").containsMatchIn(player))
    }

    /** Effects don't do their own threading, caching or progress: rendering does that for all of them. */
    @Test fun effectsLeaveThreadsToRendering() {
        val bad = sources("fx").flatMap { f ->
            f.readLines().withIndex()
                .filter { (_, line) -> Regex("""\b(Thread\(|Executors\.|launch \{|async \{|Dispatchers\.)""").containsMatchIn(line) }
                .map { (i, line) -> "fx/${f.name}:${i + 1}: ${line.trim()}" }
        }
        assertTrue("Threads in effects:\n" + bad.joinToString("\n"), bad.isEmpty())
    }
}
