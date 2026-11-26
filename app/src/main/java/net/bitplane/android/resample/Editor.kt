package net.bitplane.android.resample

import android.net.Uri
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.bitplane.android.resample.audio.Document
import net.bitplane.android.resample.io.Importer
import net.bitplane.android.resample.play.Player
import net.bitplane.android.resample.ui.Viewport
import java.io.File
import java.util.concurrent.CancellationException

/** Frames [start] until [end] of the document, with start < end. */
data class Selection(val start: Long, val end: Long) {
    val frames get() = end - start

    companion object {
        /** The selection between two frames in either order, or null if they're the same. */
        fun between(a: Long, b: Long) = if (a == b) null else Selection(minOf(a, b), maxOf(a, b))
    }
}

/**
 * The editor's state: the document, the view, the selection and playback. Lives as long as the
 * process, so rotating or leaving the screen keeps it.
 */
class Editor(private val importer: Importer, private val sources: File) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val player = Player()

    var document by mutableStateOf<Document?>(null)
        private set
    var name by mutableStateOf<String?>(null)
        private set
    var viewport by mutableStateOf(Viewport())
    var selection by mutableStateOf<Selection?>(null)
    var cursor by mutableLongStateOf(0L)

    /** The frame being heard, while playing. Updated every screen frame by the UI. */
    var playhead by mutableLongStateOf(-1L)
        private set
    var playing by mutableStateOf(false)
        private set
    var looping by mutableStateOf(false)

    /** 0 to 1 while a file is being opened, else null. */
    var importing by mutableStateOf<Float?>(null)
        private set
    var error by mutableStateOf<String?>(null)

    private var importJob: Job? = null

    init {
        // There's no saved session yet, so last run's audio is of no use.
        sources.listFiles()?.forEach { it.delete() }
    }

    fun open(uri: Uri) {
        importJob?.cancel()
        stop()
        importing = 0f
        error = null
        importJob = scope.launch {
            val job = coroutineContext[Job]!!
            try {
                var shown = 0f
                val progress = { p: Float ->
                    // Only post visible changes, not one per decoded buffer.
                    if (p - shown >= 0.01f) {
                        shown = p
                        scope.launch { if (importJob === job) importing = p }
                    }
                }
                val (source, title) = withContext(Dispatchers.IO) {
                    importer.import(uri, progress, { !job.isActive }) to importer.name(uri)
                }
                val old = document
                document = Document.of(source)
                name = title
                selection = null
                cursor = 0
                viewport = Viewport().resized(viewport.width, source.frames)
                old?.pieces?.map { it.source }?.distinct()?.forEach { it.delete() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Opening $uri", e)
                error = e.message ?: e.javaClass.simpleName
            } finally {
                if (importJob === job) importing = null
            }
        }
    }

    fun togglePlay() = if (playing) stop() else play()

    fun play() {
        val doc = document ?: return
        val sel = selection
        var from = sel?.start ?: cursor
        val to = sel?.end ?: doc.frames
        if (from >= to) from = 0
        playing = true
        playhead = from
        player.play(doc, doc.sampleRate, from, to, if (looping) sel?.start ?: 0 else null) {
            scope.launch { if (playing && !player.isPlaying) stopped() }
        }
    }

    /** Stops playing. Without a selection, the cursor stays where playback got to. */
    fun stop() {
        if (!playing) return
        val at = player.position()
        player.stop()
        if (selection == null && at >= 0) cursor = at
        stopped()
    }

    private fun stopped() {
        playing = false
        playhead = -1
    }

    /** Called every screen frame while playing: moves the playhead, and the view to follow it. */
    fun tick() {
        if (!playing) return
        val at = player.position()
        if (at >= 0) {
            playhead = at
            viewport = viewport.following(at)
        }
    }

    /** Puts the cursor at [frame], dropping the selection. Playback jumps there too. */
    fun placeCursor(frame: Long) {
        val doc = document ?: return
        cursor = frame.coerceIn(0, doc.frames)
        selection = null
        if (playing) {
            player.stop()
            play()
        }
    }

    /** Changes the selection. Playback of the old one stops. */
    fun select(sel: Selection?) {
        if (sel != selection && playing && selection != null) stop()
        selection = sel
        sel?.let { cursor = it.start }
    }

    /** Selects the stretch of sound, or silence, around [frame]. */
    fun selectStretch(frame: Long) {
        val doc = document ?: return
        scope.launch {
            val range = withContext(Dispatchers.Default) { doc.stretchAround(frame) }
            if (document === doc && !range.isEmpty()) select(Selection(range.first, range.last + 1))
        }
    }

    fun toStart() {
        val target = selection?.start ?: 0
        if (selection == null) placeCursor(0)
        viewport = viewport.following(target)
    }

    fun selectAll() {
        val doc = document ?: return
        select(Selection.between(0, doc.frames))
    }

    fun zoomToSelection() {
        val sel = selection ?: return
        viewport = viewport.showing(sel.start, sel.end)
    }

    fun zoomToFit() {
        viewport = viewport.fit()
    }

    fun seconds(frames: Long) = frames / (document?.sampleRate ?: 1).toDouble()
    fun frames(seconds: Double) = (seconds * (document?.sampleRate ?: 1)).toLong()

    private companion object {
        const val TAG = "Editor"
    }
}
