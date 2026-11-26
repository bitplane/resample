package net.bitplane.android.resample

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.storage.StorageManager
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.bitplane.android.resample.audio.Document
import net.bitplane.android.resample.audio.History
import net.bitplane.android.resample.audio.PendingRecording
import net.bitplane.android.resample.audio.Piece
import net.bitplane.android.resample.audio.Selection
import net.bitplane.android.resample.audio.Session
import net.bitplane.android.resample.audio.Source
import net.bitplane.android.resample.audio.State
import net.bitplane.android.resample.audio.Store
import net.bitplane.android.resample.io.Importer
import net.bitplane.android.resample.io.RecordConfig
import net.bitplane.android.resample.io.Recorder
import net.bitplane.android.resample.play.Player
import net.bitplane.android.resample.ui.Viewport
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors

/**
 * The editor's state: the undo history (whose current step is the document), the view, the
 * selection, playback and recording. Lives as long as the process, so leaving the screen keeps it,
 * and saves itself as it changes, so the process dying doesn't lose it.
 */
class Editor(
    private val context: Context,
    private val store: Store,
    private val importer: Importer,
    private val settings: Settings,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    /** Saves in order, one at a time, off the main thread. */
    private val saver = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val sessionFile = File(store.dir, "session")
    private val player = Player()
    private val audio = context.getSystemService(AudioManager::class.java)

    var history by mutableStateOf(blank())
        private set

    /** The document as shown: the current step, or while recording, that with the take so far. */
    val document: Document get() = live?.document ?: history.current.document
    val title get() = history.current.name ?: "Untitled"

    var clipboard by mutableStateOf<Document?>(null)
        private set
    var viewport by mutableStateOf(Viewport())
    var selection by mutableStateOf<Selection?>(null)
        private set
    var cursor by mutableLongStateOf(0L)
        private set

    /** False until the saved session has been loaded. */
    var ready by mutableStateOf(false)
        private set

    /** The frame being heard, while playing. Updated every screen frame by the UI. */
    var playhead by mutableLongStateOf(-1L)
        private set
    var playing by mutableStateOf(false)
        private set
    var looping by mutableStateOf(false)

    /** Whether the app is on screen; the service leaves a paused notification when it isn't. */
    var visible = false
        set(v) {
            field = v
            if (v && !playing && !recording) AudioService.clear(context)
        }

    /** 0 to 1 while a file is being opened, else null. */
    var importing by mutableStateOf<Float?>(null)
        private set
    var error by mutableStateOf<String?>(null)
    /** A short note to show and let go, like "Copied". */
    var note by mutableStateOf<String?>(null)

    private var importJob: Job? = null

    init {
        scope.launch {
            val session = withContext(saver) { Session.load(sessionFile, store) }
            if (session != null) {
                history = session.history
                clipboard = session.clipboard
                restore(history.current)
                if (session.history.current.label == "Recording (recovered)") note = "Recovered the recording that was under way"
            }
            ready = true
            save()
        }
    }

    private fun blank(): History {
        val (rate, channels) = settings.newFormat()
        return History.start(State("New", Document.empty(rate, channels), null, 0, null))
    }

    // Editing

    /** Records an edit: [doc] becomes current, with the cursor and selection as given. */
    private fun edit(label: String, doc: Document, cursor: Long, selection: Selection?, name: String? = history.current.name) {
        stop()
        history = history.amend(history.current.copy(cursor = this.cursor, selection = this.selection))
            .push(State(label, doc, name, cursor, selection))
        restore(history.current)
        save()
    }

    /** Shows [state]: its document, cursor and selection. */
    private fun restore(state: State) {
        selection = state.selection
        cursor = state.cursor
        viewport = viewport.resized(viewport.width, state.document.frames)
    }

    val canUndo get() = history.canUndo && !recording
    val canRedo get() = history.canRedo && !recording

    fun undo() = jump(history.index - 1)
    fun redo() = jump(history.index + 1)

    /** Goes to step [index] of the history. */
    fun jump(index: Int) {
        if (recording || index !in history.states.indices || index == history.index) return
        stop()
        history = history.amend(history.current.copy(cursor = cursor, selection = selection)).jump(index)
        restore(history.current)
        save()
    }

    fun copy() {
        val sel = selection ?: return
        clipboard = document.crop(sel.start, sel.end)
        note = "Copied"
        save()
    }

    fun cut() {
        val sel = selection ?: return
        clipboard = document.crop(sel.start, sel.end)
        edit("Cut", document.delete(sel.start, sel.end), sel.start, null)
    }

    fun delete() {
        val sel = selection ?: return
        edit("Delete", document.delete(sel.start, sel.end), sel.start, null)
    }

    /** Pastes over the selection, or at the cursor. Selects what was pasted, ready to hear. */
    fun paste() {
        val clip = clipboard ?: return
        val doc = document
        if (doc.frames == 0L) {
            // Nothing here yet: take the clipboard's format.
            edit("Paste", Document(clip.sampleRate, clip.channels, clip.pieces), 0, Selection.between(0, clip.frames))
            return
        }
        if (clip.sampleRate != doc.sampleRate || clip.channels != doc.channels) {
            error = "What's copied is ${format(clip)} and this is ${format(doc)}. Converting between them comes with effects."
            return
        }
        val a = selection?.start ?: cursor
        val b = selection?.end ?: cursor
        edit("Paste", doc.replace(a, b, clip.pieces), a, Selection.between(a, a + clip.frames))
    }

    fun trim() {
        val sel = selection ?: return
        edit("Trim", document.crop(sel.start, sel.end), 0, null)
    }

    fun insertSilence(frames: Long) {
        if (frames <= 0) return
        val a = selection?.start ?: cursor
        val b = selection?.end ?: cursor
        edit("Silence", document.replace(a, b, listOf(Piece.silence(frames))), a, Selection.between(a, a + frames))
    }

    /** A fresh, blank document, as a step that can be undone. */
    fun newDocument() {
        if (recording) return
        val (rate, channels) = settings.newFormat()
        edit("New", Document.empty(rate, channels), 0, null, name = null)
    }

    private fun format(d: Document) = "${d.sampleRate / 1000.0} kHz ${if (d.channels == 1) "mono" else if (d.channels == 2) "stereo" else "${d.channels} channels"}"

    // Opening

    fun open(uri: Uri) {
        if (recording) return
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
                edit("Open", Document.of(source), 0, null, name = title)
                store.unpin(source.id)
                zoomToFit()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Opening $uri", e)
                error = "Couldn't open that: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                if (importJob === job) importing = null
            }
        }
    }

    // Playback

    private var focus: AudioFocusRequest? = null

    fun togglePlay() = if (playing) stop() else play()

    fun play() {
        if (recording || playing) return
        val doc = document
        if (doc.frames == 0L) return
        if (!requestFocus()) return
        val sel = selection
        var from = sel?.start ?: cursor
        val to = sel?.end ?: doc.frames
        if (from >= to) from = 0
        playing = true
        playhead = from
        player.play(doc, doc.sampleRate, from, to, if (looping) sel?.start ?: 0 else null) {
            scope.launch { if (playing && !player.isPlaying) stopped() }
        }
        updateService()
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
        focus?.let { audio.abandonAudioFocusRequest(it) }
        focus = null
        updateService()
    }

    private fun requestFocus(): Boolean {
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build(),
            )
            .setOnAudioFocusChangeListener { change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                    scope.launch { stop() }
                }
            }
            .build()
        val granted = audio.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (granted) focus = request
        return granted
    }

    // Recording

    private class Live(val writer: Source.Writer, val recorder: Recorder, val base: Document, val a: Long, val b: Long) {
        val source get() = writer.source
        var document by mutableStateOf(base)
    }

    private var live by mutableStateOf<Live?>(null)
    val recording get() = live != null
    var recordingPaused by mutableStateOf(false)
        private set
    /** The meter's level, 0 to 1, decaying. */
    var level by mutableFloatStateOf(0f)
        private set
    var clipped by mutableStateOf(false)
        private set

    /** Frames recorded so far. */
    val recorded get() = live?.source?.frames ?: 0L
    fun recordedMillis() = live?.let { it.source.frames * 1000 / it.source.sampleRate } ?: 0L

    /** Storage left for recording, in seconds at the current rate. Checked once a second. */
    var secondsLeft by mutableLongStateOf(0L)
        private set
    private var spaceChecked = 0L

    private fun checkSpace(l: Live) {
        val now = System.nanoTime()
        if (now - spaceChecked < 1_000_000_000L) return
        spaceChecked = now
        val s = l.source
        val storage = context.getSystemService(StorageManager::class.java)
        val free = runCatching { storage.getAllocatableBytes(storage.getUuidForPath(store.dir)) }
            .getOrDefault(store.dir.usableSpace)
        secondsLeft = free / (s.channels * s.encoding.bytes * s.sampleRate.toLong())
    }

    /**
     * Starts recording at the cursor, or over the selection (punch-in). The caller must have the
     * microphone permission.
     */
    @Suppress("MissingPermission")
    fun startRecording() {
        if (recording || !ready) return
        stop()
        var base = document
        if (base.frames == 0L) {
            val (rate, channels) = settings.newFormat()
            base = Document.empty(rate, channels)
        }
        val a = selection?.start ?: cursor.coerceIn(0, base.frames)
        val b = selection?.end ?: a
        val writer = store.writer(base.channels, base.sampleRate, settings.encoding)
        val config = RecordConfig(settings.micMode.source, settings.inputDevice(), settings.noiseSuppression, settings.autoGain)
        val recorder = try {
            Recorder.start(writer, config) { message -> scope.launch { recordingFailed(message) } }
        } catch (e: Exception) {
            writer.close()
            error = "Couldn't start recording: ${e.message}"
            return
        }
        history = history.amend(history.current.copy(cursor = cursor, selection = selection))
        live = Live(writer, recorder, base, a, b)
        recordingPaused = false
        clipped = false
        selection = null
        // Start about ten seconds wide, or closer if already zoomed in there.
        val tenSeconds = base.sampleRate * 10.0 / maxOf(viewport.width, 1)
        val per = if (base.frames == 0L) tenSeconds else minOf(viewport.perPixel, tenSeconds)
        viewport = recordingView(viewport.copy(perPixel = per), a, a)
        save()
        updateService()
    }

    fun toggleRecordingPause() {
        val l = live ?: return
        recordingPaused = !recordingPaused
        l.recorder.paused = recordingPaused
        updateService()
    }

    fun clearClip() {
        live?.recorder?.clearClip()
        clipped = false
    }

    /** Stops recording and keeps the take as a step in the history. */
    fun stopRecording() {
        val l = live ?: return
        l.recorder.stop()
        val source = l.writer.finish()
        live = null
        recordingPaused = false
        level = 0f
        if (source.frames > 0) {
            val doc = l.base.replace(l.a, l.b, listOf(Piece(source, 0, source.frames)))
            // The take, selected: play hears it, and recording again re-takes it.
            val takeSel = Selection(l.a, l.a + source.frames)
            history = history.push(State("Record", doc, history.current.name, l.a, takeSel))
            restore(history.current)
            viewport = if (doc.frames == source.frames) viewport.fit() else viewport.showing(takeSel.start, takeSel.end)
            save()
            store.unpin(source.id)
        } else {
            selection = history.current.selection
            store.unpin(source.id)
        }
        save()
        updateService()
    }

    private fun recordingFailed(message: String) {
        if (!recording) return
        stopRecording()
        error = "Recording stopped: $message"
    }

    /** Called every screen frame while playing or recording. */
    fun tick() {
        if (playing) {
            val at = player.position()
            if (at >= 0) {
                playhead = at
                viewport = viewport.following(at)
            }
        }
        val l = live ?: return
        val s = l.source
        val take = Piece(s, 0, s.frames)
        l.document = l.base.replace(l.a, l.b, listOf(take))
        val head = l.a + take.frames
        cursor = head
        level = maxOf(l.recorder.takeLevel(), level * 0.9f)
        checkSpace(l)
        clipped = l.recorder.clipped
        viewport = recordingView(viewport, l.a, head)
    }

    /**
     * The view while recording: the take from a little before its start, zoomed out by halves
     * whenever the head gets 90% of the way across. Steps rather than a smooth zoom, so the
     * waveform holds still between them.
     */
    private fun recordingView(vp: Viewport, a: Long, head: Long): Viewport {
        val width = maxOf(vp.width, 1)
        var per = vp.perPixel
        fun start(p: Double) = maxOf(0.0, a - width * p * 0.1)
        while (head > start(per) + width * per * 0.9) per *= 2
        val s = start(per)
        return Viewport(s, per, vp.width, total = maxOf(live?.document?.frames ?: 0L, kotlin.math.ceil(s + width * per).toLong()))
    }

    /** The take so far, while recording: shown as a growing region. */
    val take: Selection? get() = live?.let { Selection.between(it.a, it.a + it.source.frames) }

    // Moving about

    /** Puts the cursor at [frame], dropping the selection. Playback jumps there too. */
    fun placeCursor(frame: Long) {
        if (recording) return
        cursor = frame.coerceIn(0, document.frames)
        selection = null
        if (playing) {
            player.stop()
            playing = false
            play()
        }
    }

    /** Changes the selection. Playback of the old one stops. */
    fun select(sel: Selection?) {
        if (recording) return
        if (sel != selection && playing && selection != null) stop()
        selection = sel
        sel?.let { cursor = it.start }
    }

    /** Selects the stretch of sound, or silence, around [frame]. */
    fun selectStretch(frame: Long) {
        val doc = document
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

    fun selectAll() = select(Selection.between(0, document.frames))

    fun zoomToSelection() {
        val sel = selection ?: return
        viewport = viewport.showing(sel.start, sel.end)
    }

    fun zoomToFit() {
        viewport = viewport.fit()
    }

    fun seconds(frames: Long) = frames / document.sampleRate.toDouble()
    fun frames(seconds: Double) = (seconds * document.sampleRate).toLong()

    // Keeping things

    /** Saves the session, then deletes audio nothing refers to any more. */
    private fun save() {
        if (!ready) return
        val l = live
        val session = Session(
            history.amend(history.current.copy(cursor = cursor, selection = selection)),
            clipboard,
            l?.let { PendingRecording(it.source.id, it.a, it.b) },
        )
        scope.launch(saver) {
            try {
                session.save(sessionFile)
                // A take that's started since stays: it's live, or in a later session.
                val keep = session.sources + listOfNotNull(live?.source?.id)
                store.keepOnly(keep)
            } catch (e: Exception) {
                Log.w(TAG, "Saving the session", e)
            }
        }
    }

    private var serviceUp = false

    private fun updateService() {
        val needed = playing || recording
        if (needed || serviceUp) AudioService.update(context, needed)
        serviceUp = needed
    }

    private companion object {
        const val TAG = "Editor"
    }
}
