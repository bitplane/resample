package net.bitplane.android.resample

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.storage.StorageManager
import android.util.Log
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.bitplane.android.resample.audio.Document
import net.bitplane.android.resample.audio.Encoding
import net.bitplane.android.resample.audio.History
import net.bitplane.android.resample.audio.Interleaved
import net.bitplane.android.resample.audio.Listening
import net.bitplane.android.resample.audio.Part
import net.bitplane.android.resample.audio.PendingRecording
import net.bitplane.android.resample.audio.Piece
import net.bitplane.android.resample.audio.Project
import net.bitplane.android.resample.audio.Samples
import net.bitplane.android.resample.audio.Selection
import net.bitplane.android.resample.audio.Session
import net.bitplane.android.resample.audio.Source
import net.bitplane.android.resample.audio.State
import net.bitplane.android.resample.audio.Store
import net.bitplane.android.resample.audio.Track
import net.bitplane.android.resample.audio.mixOf
import net.bitplane.android.resample.audio.zeroCrossingNear
import net.bitplane.android.resample.fx.Cropped
import net.bitplane.android.resample.fx.Effect
import net.bitplane.android.resample.fx.Empty
import net.bitplane.android.resample.fx.Info
import net.bitplane.android.resample.fx.Kind
import net.bitplane.android.resample.fx.Mixed
import net.bitplane.android.resample.fx.Padded
import net.bitplane.android.resample.fx.Preset
import net.bitplane.android.resample.fx.Range
import net.bitplane.android.resample.fx.Resampled
import net.bitplane.android.resample.fx.Silence
import net.bitplane.android.resample.fx.Switch
import net.bitplane.android.resample.fx.TailMix
import net.bitplane.android.resample.fx.ToMono
import net.bitplane.android.resample.fx.ToStereo
import net.bitplane.android.resample.fx.Values
import net.bitplane.android.resample.io.ExportOptions
import net.bitplane.android.resample.io.Exporter
import net.bitplane.android.resample.io.Importer
import net.bitplane.android.resample.io.RecordConfig
import net.bitplane.android.resample.io.Recorder
import net.bitplane.android.resample.play.Player
import net.bitplane.android.resample.render.Playable
import net.bitplane.android.resample.render.Policy
import net.bitplane.android.resample.render.Render
import net.bitplane.android.resample.render.StoredSpeeds
import net.bitplane.android.resample.render.drain
import net.bitplane.android.resample.fx.ChoiceParam
import net.bitplane.android.resample.ui.Viewport
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import kotlin.math.ceil
import kotlin.math.floor

/** History labels: stored as these keys, shown in the user's language. */
object Labels {
    const val NEW = "new"
    const val OPEN = "open"
    const val CUT = "cut"
    const val DELETE = "delete"
    const val PASTE = "paste"
    const val TRIM = "trim"
    const val SILENCE = "silence"
    const val RECORD = "record"
    const val INSERT = "insert"
    const val RECOVERED = Session.RECOVERED
    const val EFFECT = "fx:"
    /** A track's name, gain or pan changed: followed by its id. */
    const val TRACK = "track:"
    const val SPLIT = "split"
    const val JOIN = "join"
    const val DUPLICATE = "duplicate"
    const val DELETE_TRACK = "delete_track"
    const val MOVE_TRACK = "move_track"
}

/** The effect panel's output for the waveform: min and max per pixel column, per channel. */
class Ghost(val viewport: Viewport, val firstColumn: Int, val columns: Array<FloatArray>)

/**
 * The editor's state: the undo history (whose current step is the document), the view, the
 * selection, playback, recording and effects. Lives as long as the process, so leaving the screen
 * keeps it, and saves itself as it changes, so the process dying doesn't lose it.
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
    private val sessionFile = File(store.data, "session")
    private val player = Player()
    /** How fast effects render on this phone, remembered. */
    private val speeds = StoredSpeeds(context)
    /** Where renders keep what doesn't fit in memory. Nothing in it outlives the process. */
    private val spill = File(context.cacheDir, "render").apply { deleteRecursively() }
    private val audio = context.getSystemService(AudioManager::class.java)

    private fun text(@StringRes id: Int, vararg args: Any) = context.getString(id, *args)

    var history by mutableStateOf(blank())
        private set

    /** The tracks as the current step left them. */
    val project: Project get() = history.current.project

    /**
     * The tracks (by index) the selection covers, or the cursor is on: where edits, effects and
     * recording go.
     */
    var lanes by mutableStateOf(0..0)
        private set

    /** [lanes], kept within the tracks there are. */
    private val selectedLanes: IntRange
        get() {
            val last = project.tracks.size - 1
            val a = lanes.first.coerceIn(0, last)
            return a..lanes.last.coerceIn(a, last)
        }

    /** The cursor's track. */
    val lane get() = selectedLanes.first

    /**
     * The tracks as shown: the current step's, with the take so far while recording, or just the
     * file being opened.
     */
    val shownTracks: List<Track>
        get() {
            opening?.let { return listOf(Track(-1, it.document)) }
            val tracks = project.tracks
            val l = live ?: return tracks
            return tracks.toMutableList().also { it[l.lane] = it[l.lane].copy(document = l.document) }
        }

    /** The cursor's track's document, as shown. */
    val document: Document get() = shownTracks.let { it[lane.coerceAtMost(it.size - 1)].document }

    /** What's muted and soloed: not edits, so not in the history, but saved. */
    var listening by mutableStateOf(Listening.ALL)
        private set

    val title: String get() = history.current.name ?: text(R.string.untitled)

    /** What was copied: one document per track it came from. */
    var clipboard by mutableStateOf<List<Document>>(emptyList())
        private set
    var viewport by mutableStateOf(Viewport())
    var selection by mutableStateOf<Selection?>(null)
        private set
    var cursor by mutableLongStateOf(0L)
        private set

    /** False until the saved session has been loaded. */
    var ready by mutableStateOf(false)
        private set

    /** The frame being heard, while playing or previewing. Updated every screen frame by the UI. */
    var playhead by mutableLongStateOf(-1L)
        private set
    var playing by mutableStateOf(false)
        private set
    /**
     * While playing: how near it is to sound, 0 to 1, if it's waiting for rendering; null if it's
     * playing. Before it's started that's preparing; after, catching up.
     */
    var playWaiting by mutableStateOf<Float?>(null)
        private set
    var playStarted by mutableStateOf(false)
        private set
    var looping by mutableStateOf(false)

    /** Whether the app is on screen; the service leaves a paused notification when it isn't. */
    var visible = false
        set(v) {
            field = v
            if (v && !playing && !recording) AudioService.clear(context)
        }

    /** 0 to 1 while a file is being opened or an effect applied, else null. */
    var busy by mutableStateOf<Float?>(null)
        private set
    var error by mutableStateOf<String?>(null)
    /** A short note to show and let go, like "Copied". */
    var note by mutableStateOf<String?>(null)

    private var job: Job? = null

    init {
        scope.launch {
            val session = withContext(saver) { Session.load(sessionFile, store) }
            if (session != null) {
                history = session.history
                clipboard = session.clipboard
                listening = session.listening
                restore(history.current)
                if (session.history.current.label == Labels.RECOVERED) note = text(R.string.note_recovered)
            }
            ready = true
            save()
        }
    }

    private fun blank(): History {
        val (rate, channels) = settings.newFormat()
        return History.start(State(Labels.NEW, Project.of(Document.empty(rate, channels)), null, 0, null))
    }

    // Editing

    /** Records an edit: [project] becomes current, with the cursor, selection and lanes as given. */
    private fun edit(
        label: String, project: Project, cursor: Long, selection: Selection?,
        name: String? = history.current.name, lanes: IntRange = this.lanes,
    ) {
        stop()
        history = history.amend(here()).push(State(label, project, name, cursor, selection, lanes))
        restore(history.current)
        save()
    }

    /** The current step, with the cursor, selection and lanes as they are now. */
    private fun here() = history.current.copy(cursor = cursor, selection = selection, lanes = lanes)

    /** Records an edit to each selected track: [change] makes its new document from its old. */
    private fun editLanes(label: String, cursor: Long, selection: Selection?, change: (Document) -> Document) {
        var p = project
        for (i in selectedLanes) p = p.replace(i, change(p.tracks[i].document))
        edit(label, p, cursor, selection)
    }

    /** Shows [state]: its tracks, cursor, selection and lanes. */
    private fun restore(state: State) {
        selection = state.selection
        cursor = state.cursor
        lanes = state.lanes
        viewport = viewport.resized(viewport.width, state.project.frames)
    }

    val canUndo get() = history.canUndo && !recording && busy == null
    val canRedo get() = history.canRedo && !recording && busy == null

    fun undo() = jump(history.index - 1)
    fun redo() = jump(history.index + 1)

    /** Goes to step [index] of the history. */
    fun jump(index: Int) {
        if (recording || busy != null || index !in history.states.indices || index == history.index) return
        stop()
        history = history.amend(here()).jump(index)
        restore(history.current)
        save()
    }

    /** The selected part of each selected track. */
    private fun copied(sel: Selection) = selectedLanes.map { project.tracks[it].document.crop(sel.start, sel.end) }

    fun copy() {
        val sel = selection ?: return
        clipboard = copied(sel)
        note = text(R.string.note_copied)
        save()
    }

    fun cut() {
        if (busy != null) return
        val sel = selection ?: return
        clipboard = copied(sel)
        editLanes(Labels.CUT, sel.start, null) { it.delete(sel.start, sel.end) }
    }

    fun delete() {
        if (busy != null) return
        val sel = selection ?: return
        editLanes(Labels.DELETE, sel.start, null) { it.delete(sel.start, sel.end) }
    }

    /**
     * Pastes over the selection, or at the cursor, and selects what was pasted, ready to hear.
     * What's copied from a file of another format is converted to this one first.
     */
    fun paste() {
        if (busy != null || clipboard.isEmpty()) return
        insert(clipboard, Labels.PASTE)
    }

    /**
     * Puts [clips] over the selection or at the cursor, and selects what went in. One clip goes
     * into every selected track; several go into the cursor's track and those below it, one each.
     * Each is converted to its track's format if that differs.
     */
    private fun insert(clips: List<Document>, label: String) {
        val p = project
        val first = clips.first()
        if (p.tracks.size == 1 && p.tracks[0].document.frames == 0L) {
            // Nothing here yet: take the clip's format.
            edit(label, p.replace(0, Document(first.sampleRate, first.channels, first.pieces)), 0, Selection.between(0, first.frames))
            return
        }
        val a = selection?.start ?: cursor
        val b = selection?.end ?: cursor
        val rate = p.sampleRate
        val targets = if (clips.size == 1) selectedLanes.map { it to first }
        else clips.mapIndexedNotNull { k, c -> (lane + k).takeIf { it < p.tracks.size }?.let { it to c } }
        // Each track as the clip goes in: an empty one takes the clip's channels, and a shorter one
        // is lengthened with silence to where it goes.
        val into = targets.map { (i, c) ->
            val d = p.tracks[i].document
            (if (d.frames == 0L) Document.empty(rate, c.channels) else d).padded(a)
        }
        val converting = targets.indices.filter { k -> targets[k].second.let { it.sampleRate != rate || it.channels != into[k].channels } }
        fun finish(converted: Map<Int, Source>) {
            var q = p
            var longest = 0L
            for ((k, t) in targets.withIndex()) {
                val pieces = converted[k]?.let { listOf(Piece(it, 0, it.frames)) } ?: t.second.pieces
                q = q.replace(t.first, into[k].replace(a, b, pieces))
                longest = maxOf(longest, pieces.sumOf { it.frames })
            }
            edit(label, q, a, Selection.between(a, a + longest), lanes = targets.first().first..targets.last().first)
        }
        if (converting.isEmpty()) return finish(emptyMap())
        val inputs = converting.map { k ->
            val c = targets[k].second
            val channels = into[k].channels
            renderOf("convert", rate) { convert(Range(c, 0, c.frames), c.sampleRate, rate, channels) }
        }
        render(inputs, rate) { sources ->
            note = text(R.string.note_converted, format(into[converting.first()]))
            finish(converting.zip(sources).toMap())
        }
    }

    /** [input], at [from] Hz, as samples in another format. */
    private fun convert(input: Samples, from: Int, rate: Int, channels: Int): Samples {
        var s = input
        val none = Values(ToMono)
        if (channels == 1 && input.channels != 1) s = ToMono.output(s, from, none, 0)
        if (channels == 2 && input.channels != 2) s = ToStereo.output(s, from, none, 0)
        if (rate != from) s = Resampled(s, from.toDouble() / rate)
        return s
    }

    /**
     * Keeps only the selection in the selected tracks. When that's every track, what's left starts
     * at 0; otherwise those tracks keep their place against the others.
     */
    fun trim() {
        if (busy != null) return
        val sel = selection ?: return
        if (selectedLanes == project.tracks.indices) {
            editLanes(Labels.TRIM, 0, null) { it.crop(sel.start, sel.end) }
        } else {
            editLanes(Labels.TRIM, sel.start, sel) { Document(it.sampleRate, it.channels, listOf(Piece.silence(sel.start)) + it.slice(sel.start, sel.end)) }
        }
    }

    fun insertSilence(frames: Long) {
        if (frames <= 0 || busy != null) return
        val a = selection?.start ?: cursor
        val b = selection?.end ?: cursor
        editLanes(Labels.SILENCE, a, Selection.between(a, a + frames)) { it.padded(a).replace(a, b, listOf(Piece.silence(frames))) }
    }

    /** A fresh, blank document, as a step that can be undone. */
    fun newDocument() {
        if (recording || busy != null) return
        val (rate, channels) = settings.newFormat()
        edit(Labels.NEW, Project.of(Document.empty(rate, channels)), 0, null, name = null, lanes = 0..0)
    }

    // Tracks

    /** Track [i]'s name, or "Track 2" and so on. */
    fun trackName(i: Int): String = project.tracks.getOrNull(i)?.name ?: text(R.string.track_n, i + 1)

    /** Selects all of track [i]. */
    fun selectTrack(i: Int) {
        if (recording || i !in project.tracks.indices) return
        val frames = project.tracks[i].document.frames
        if (frames == 0L) placeCursor(cursor, i) else select(Selection(0, frames), i..i)
    }

    /**
     * Changes track [i] to [t]: its name, gain or pan. Changes to one track in a row are one step,
     * so dragging a slider doesn't fill the history. Playback carries on.
     */
    fun changeTrack(i: Int, t: Track) {
        if (recording || busy != null || i !in project.tracks.indices) return
        val p = project.with(i, t)
        val cur = history.current
        val label = Labels.TRACK + t.id
        history = if (cur.label == label && !history.canRedo) history.amend(cur.copy(project = p))
        else history.amend(here()).push(State(label, p, cur.name, cursor, selection, lanes))
        save()
    }

    fun isMuted(i: Int) = project.tracks.getOrNull(i)?.let { it.id in listening.muted } == true
    fun isSoloed(i: Int) = project.tracks.getOrNull(i)?.let { it.id in listening.soloed } == true

    /** Mutes or unmutes track [i]: heard straight away, and not an undo step. */
    fun toggleMute(i: Int) {
        val id = project.tracks.getOrNull(i)?.id ?: return
        listening = listening.copy(muted = listening.muted.toggled(id))
        save()
    }

    /** Solos track [i], or stops soloing it. Several can be soloed. */
    fun toggleSolo(i: Int) {
        val id = project.tracks.getOrNull(i)?.id ?: return
        listening = listening.copy(soloed = listening.soloed.toggled(id))
        save()
    }

    private fun Set<Int>.toggled(id: Int) = if (id in this) this - id else this + id

    /** A copy of track [i], below it. */
    fun duplicateTrack(i: Int) {
        if (recording || busy != null) return
        val p = project
        val t = p.tracks.getOrNull(i) ?: return
        val tracks = p.tracks.toMutableList().apply { add(i + 1, t.copy(id = p.nextId)) }
        edit(Labels.DUPLICATE, Project(tracks), cursor, selection, lanes = i + 1..i + 1)
    }

    fun deleteTrack(i: Int) {
        if (recording || busy != null) return
        val p = project
        if (p.tracks.size < 2 || i !in p.tracks.indices) return
        val next = Project(p.tracks.toMutableList().apply { removeAt(i) })
        val at = minOf(i, next.tracks.size - 1)
        edit(Labels.DELETE_TRACK, next, cursor.coerceAtMost(next.frames), null, lanes = at..at)
    }

    /** Moves track [i] up (-1) or down (1) a place. */
    fun moveTrack(i: Int, by: Int) {
        val p = project
        val j = i + by
        if (recording || busy != null || i !in p.tracks.indices || j !in p.tracks.indices) return
        val tracks = p.tracks.toMutableList().apply { add(j, removeAt(i)) }
        edit(Labels.MOVE_TRACK, Project(tracks), cursor, selection, lanes = j..j)
    }

    /** Whether track [i] is stereo, so can be split. */
    fun canSplit(i: Int) = project.tracks.getOrNull(i)?.document?.channels == 2

    /**
     * Splits stereo track [i] into two mono tracks, its left and right channels, panned hard left
     * and right so it sounds the same. Instant: they read the same audio, a channel each.
     */
    fun splitStereo(i: Int) {
        if (recording || busy != null || !canSplit(i)) return
        val p = project
        val t = p.tracks[i]
        val d = t.document
        fun channel(c: Int) = Document(d.sampleRate, 1, d.pieces.map { if (it.source == null) it else it.copy(channel = c) })
        val left = t.copy(document = channel(0), name = text(R.string.track_left), pan = -1.0)
        val right = Track(p.nextId, channel(1), text(R.string.track_right), t.gain, 1.0)
        val tracks = p.tracks.toMutableList().apply {
            set(i, left)
            add(i + 1, right)
        }
        edit(Labels.SPLIT, Project(tracks), cursor, selection, lanes = i..i + 1)
    }

    /** Whether track [i] and the one below are both mono, so can be joined. */
    fun canJoin(i: Int) = project.tracks.let { i in 0 until it.size - 1 && it[i].document.channels == 1 && it[i + 1].document.channels == 1 }

    /**
     * Joins mono track [i] (as the left) and the one below (the right) into one stereo track.
     * Instant if they're still the two channels of the same audio, piece for piece; else it's
     * made once, like an effect.
     */
    fun joinStereo(i: Int) {
        if (recording || busy != null || !canJoin(i)) return
        val p = project
        val l = p.tracks[i]
        val r = p.tracks[i + 1]
        fun finish(doc: Document) {
            val gain = if (l.gain == r.gain) l.gain else 1.0
            val tracks = p.tracks.toMutableList().apply {
                set(i, Track(l.id, doc, null, gain))
                removeAt(i + 1)
            }
            edit(Labels.JOIN, Project(tracks), cursor, selection, lanes = i..i)
        }
        val a = l.document.pieces
        val b = r.document.pieces
        val same = a.size == b.size && a.zip(b).all { (x, y) ->
            if (x.source == null) y.source == null && x.frames == y.frames
            else x.source === y.source && x.source.channels == 2 && x.start == y.start && x.frames == y.frames &&
                x.channel == 0 && y.channel == 1
        }
        if (same) return finish(Document(p.sampleRate, 2, a.map { it.copy(channel = Piece.ALL) }))
        render(listOf(renderOf("join", p.sampleRate) { Interleaved(l.document, r.document) }), p.sampleRate) { (source) -> finish(Document.of(source)) }
    }

    fun format(d: Document) = text(R.string.format_line, net.bitplane.android.resample.ui.kiloHertz(d.sampleRate), channelsName(d.channels))

    fun channelsName(channels: Int): String = when (channels) {
        1 -> text(R.string.mono)
        2 -> text(R.string.stereo)
        else -> context.resources.getQuantityString(R.plurals.n_channels, channels, channels)
    }

    // Opening

    fun open(uri: Uri) {
        if (recording || busy != null) return
        stop()
        error = null
        busy = 0f
        job = scope.launch {
            val me = coroutineContext[Job]!!
            try {
                val (source, title) = withContext(Dispatchers.IO) {
                    importer.import(uri, progress(me), { !me.isActive }) { source, expected ->
                        // Show it as it decodes, laid out for the length it's expected to be.
                        scope.launch { if (job === me) startOpening(source, expected) }
                    } to importer.name(uri)
                }
                opening = null
                edit(Labels.OPEN, Project.of(Document.of(source)), 0, null, name = title, lanes = 0..0)
                store.unpin(source.id)
                zoomToFit()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Opening $uri", e)
                error = text(R.string.error_open, e.message ?: e.javaClass.simpleName)
            } finally {
                if (job === me) {
                    busy = null
                    opening = null
                }
            }
        }
    }

    /** A file being opened: shown as it decodes. */
    private class Opening(val source: Source, val expected: Long) {
        var document by mutableStateOf(Document.of(source))
    }

    private var opening by mutableStateOf<Opening?>(null)

    /** Whether a file is being opened, and so being drawn as it arrives. */
    val isOpening get() = opening != null

    private fun startOpening(source: Source, expected: Long?) {
        val o = Opening(source, expected ?: 0L)
        opening = o
        selection = null
        cursor = 0
        viewport = Viewport(width = viewport.width, total = maxOf(o.expected, 1L)).fit()
    }

    /** Inserts a file at the cursor, or over the selection, converting it to this format if needed. */
    fun insertFile(uri: Uri) {
        if (recording || busy != null) return
        stop()
        error = null
        busy = 0f
        job = scope.launch {
            val me = coroutineContext[Job]!!
            try {
                val source = withContext(Dispatchers.IO) { importer.import(uri, progress(me), { !me.isActive }) }
                busy = null
                insert(listOf(Document.of(source)), Labels.INSERT)
                store.unpin(source.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Inserting $uri", e)
                error = text(R.string.error_open, e.message ?: e.javaClass.simpleName)
            } finally {
                if (job === me) busy = null
            }
        }
    }

    // Exporting

    /** A file ready to hand to the share sheet; the UI takes it and sets this back to null. */
    var shareFile by mutableStateOf<File?>(null)

    /**
     * Exports the mix of the selection, or of everything, as [options] say, named [name]. Then
     * copies it to [destination] if given, or offers it to share.
     */
    fun export(options: ExportOptions, name: String, selectionOnly: Boolean, destination: Uri?) {
        if (recording || busy != null) return
        stop()
        val p = project
        val heard = listening
        val mixChannels = p.mix { heard }.channels
        val sel = selection
        val (a, b) = if (selectionOnly && sel != null) sel.start to sel.end else 0L to p.frames
        if (b <= a) return
        val rate = options.rateFor(p.sampleRate)
        val samples = renderOf("export", rate) { convert(Cropped(p.mix { heard }, a, b), p.sampleRate, rate, options.channelsFor(mixChannels)) }
        val file = File(File(context.cacheDir, "exports").apply { mkdirs() }, name)
        error = null
        busy = 0f
        working = listOf(samples)
        job = scope.launch {
            val me = coroutineContext[Job]!!
            try {
                withContext(Dispatchers.IO) {
                    File(context.cacheDir, "exports").listFiles()?.forEach { if (it != file) it.delete() }
                    Exporter.export(samples, rate, options, file, progress(me)) { !me.isActive }
                    if (destination != null) {
                        context.contentResolver.openOutputStream(destination, "wt")!!.use { out ->
                            file.inputStream().use { it.copyTo(out, 1 shl 16) }
                        }
                        file.delete()
                    }
                }
                if (destination != null) note = text(R.string.note_saved, name) else shareFile = file
            } catch (e: CancellationException) {
                file.delete()
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Exporting", e)
                error = text(R.string.error_export, e.message ?: e.javaClass.simpleName)
            } finally {
                samples.close()
                if (job === me) busy = null
            }
        }
    }

    /** Progress for [busy], posting only visible changes rather than one per buffer. */
    private fun progress(me: Job): (Float) -> Unit {
        var shown = 0f
        return { p ->
            if (p - shown >= 0.01f) {
                shown = p
                scope.launch { if (job === me) busy = p }
            }
        }
    }

    /** Stops whatever is opening, applying or exporting. */
    fun cancel() {
        job?.cancel()
        job = null
        busy = null
        // Ends any wait for rendering at once, rather than after the chunk being made.
        working.forEach { it.close() }
        working = emptyList()
    }

    /** Renders being written or exported, closed by [cancel]. */
    private var working: List<Render> = emptyList()

    /** A render of something that isn't an effect: the mix, a change of format, a join. Not kept. */
    private fun renderOf(key: String, rate: Int, live: Boolean = false, make: () -> Samples) =
        Render(key, rate, speeds, keep = false, live = live, spill = spill, make = make)

    /**
     * Writes each of [renders] to a new source in the background, with progress and cancel, then
     * calls [done] with them, in order, on the main thread. Closes the renders when it's done.
     */
    private fun render(renders: List<Render>, rate: Int, effect: Boolean = false, done: (List<Source>) -> Unit) {
        stop()
        busy = 0f
        working = renders
        job = scope.launch {
            val me = coroutineContext[Job]!!
            val progress = progress(me)
            val total = maxOf(1L, renders.sumOf { it.frames })
            val made = ArrayList<Source>()
            try {
                withContext(Dispatchers.Default) {
                    var before = 0L
                    for (r in renders) {
                        made += store.writer(r.channels, rate, Encoding.F32, effect).use { w ->
                            // One track at a time, each as fast as it can go.
                            r.whole = true
                            r.drain({ buffer, n -> w.write(buffer, n) }, { at -> progress((before + at).toFloat() / total) }, { !me.isActive })
                            w.finish()
                        }
                        before += r.frames
                    }
                }
                done(made)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Rendering", e)
                error = e.message ?: e.javaClass.simpleName
            } finally {
                renders.forEach { it.close() }
                if (working === renders) working = emptyList()
                for (source in made) store.unpin(source.id)
                if (job === me) busy = null
            }
        }
    }

    // Playback

    private var focus: AudioFocusRequest? = null

    fun togglePlay() = if (playing) stop() else play()

    /** Plays the mix: the selection, or from the cursor to the end. */
    fun play() {
        if (recording || playing || busy != null) return
        val p = project
        if (p.frames == 0L) return
        val sel = selection
        var from = sel?.start ?: cursor
        val to = sel?.end ?: p.frames
        if (from >= to) from = 0
        // Muting and soloing are heard as it plays.
        val mix = renderOf("mix", p.sampleRate, live = true) { p.mix { listening } }
        start(Playable.of(mix), p.sampleRate, from, to, if (looping) sel?.start ?: 0 else null, offset = 0)
        playRender = mix
    }

    /** The render of the mix being played, if that's what's playing. */
    private var playRender: Render? = null

    /** Starts the player. The playhead shows frame [offset] plus the player's position. */
    private fun start(samples: Playable, rate: Int, from: Long, to: Long, loopFrom: Long?, offset: Long) {
        dropPlayRender()
        if (!requestFocus()) return
        playing = true
        playOffset = offset
        playhead = offset + from
        player.play(samples, rate, from, to, loopFrom) {
            scope.launch { if (playing && !player.isPlaying) stopped() }
        }
        updateService()
    }

    private var playOffset = 0L

    /** Stops playing or previewing. Without a selection, the cursor stays where playback got to. */
    fun stop() {
        if (!playing) return
        val at = player.position()
        player.stop()
        if (!previewing && selection == null && at >= 0) cursor = at
        stopped()
    }

    private fun dropPlayRender() {
        playRender?.close()
        playRender = null
    }

    private fun stopped() {
        dropPlayRender()
        playing = false
        previewing = false
        previewSwitch = null
        playhead = -1
        playWaiting = null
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

    // Effects

    var effectsOpen by mutableStateOf(false)
        private set
    /** The effect whose panel is open, or null for the browser. */
    var effect by mutableStateOf<Effect?>(null)
        private set
    var values by mutableStateOf<Values?>(null)
        private set
    /** Bumped when values change, so the panel redraws. */
    var valuesVersion by mutableIntStateOf(0)
        private set
    var previewing by mutableStateOf(false)
        private set
    /** A/B: hearing the original rather than the effect. */
    var bypass by mutableStateOf(false)
        private set
    /** What the open effect will do to the part in view, by track index. */
    var ghosts by mutableStateOf<Map<Int, Ghost>>(emptyMap())
        private set
    private var previewSwitch: Switch? = null
    private var ghostJob: Job? = null

    fun openEffects() {
        if (recording || busy != null) return
        stop()
        effectsOpen = true
        effect = null
    }

    fun closeEffects() {
        browse()
        effectsOpen = false
    }

    fun choose(e: Effect) {
        stop()
        effect = e
        values = Values(e)
        valuesVersion++
        bypass = false
        settings.used(e.id)
        forgetAnalysis()
        dropRenders()
        measure()
        updateGhost()
        watch()
    }

    /** Back from the panel to the browser. */
    fun browse() {
        stop()
        effect = null
        values = null
        ghosts = emptyMap()
        applyEstimate = null
        watchJob?.cancel()
        dropRenders()
        forgetAnalysis()
    }

    /** What the open effect measured over each track it works on, by index; null until done. */
    private var analyses by mutableStateOf<Map<Int, Any>?>(null)
    /** 0 to 1 while the open effect measures its target. */
    var measuring by mutableStateOf<Float?>(null)
        private set
    /** What effects that learn have learned, by effect id: kept while the app runs. */
    private val learned = mutableStateMapOf<String, Any>()
    var learning by mutableStateOf(false)
        private set
    private var analysisKey: Any? = null
    private var analysisJob: Job? = null

    private fun forgetAnalysis() {
        analysisJob?.cancel()
        analysisJob = null
        analysisKey = null
        analyses = null
        measuring = null
    }

    /** Whether the open effect has what it needs: its measurements, or what it learns. */
    val effectReady: Boolean
        get() {
            val e = effect ?: return false
            return when {
                // Something learned is used as soon as it's there; else a measurement, if it measures.
                e.learns && learned[e.id] != null -> true
                e.analyses -> analyses != null && measuring == null
                e.learns -> false
                else -> true
            }
        }

    /** What [e] uses on track [lane]: what it learned, or what it [measured] there. */
    private fun analysisFor(e: Effect, lane: Int, measured: Map<Int, Any>? = analyses): Any? =
        (if (e.learns) learned[e.id] else null) ?: measured?.get(lane)

    /** Whether the open effect is using something learned rather than measured. */
    val usingLearned get() = effect?.let { it.learns && learned[it.id] != null } == true

    /** Goes back to measuring, for effects that can learn instead. */
    fun forgetLearned() {
        val e = effect ?: return
        learned.remove(e.id)
        updateGhost()
    }

    /** A line about the open effect's input on the cursor's track, from what it measured or learned. */
    fun effectInfo(): Info? {
        val e = effect ?: return null
        val d = project.tracks[lane].document
        return e.info(analysisFor(e, lane), d.sampleRate, d.channels)
    }

    /** The tracks [e] works on: the selected ones, or all of them for a change of sample rate. */
    private fun lanesFor(e: Effect, v: Values): IntRange =
        if (e.kind == Kind.Format && e.outRate(project.sampleRate, v) != project.sampleRate) project.tracks.indices else selectedLanes

    /** What [e] works on in track [lane]: frames [a, b) of its document. */
    private fun target(e: Effect, lane: Int): Pair<Long, Long> {
        val doc = project.tracks[lane].document
        val sel = selection
        return when (e.kind) {
            Kind.Format -> 0L to doc.frames
            Kind.Generate -> (sel?.start ?: cursor) to (sel?.end ?: cursor)
            else -> if (sel != null) minOf(sel.start, doc.frames) to minOf(sel.end, doc.frames) else 0L to doc.frames
        }
    }

    /** Each track [e] works on, with its target; tracks the selection is past the end of are left out. */
    private fun targets(e: Effect, v: Values): List<Pair<Int, Pair<Long, Long>>> =
        lanesFor(e, v).map { it to target(e, it) }.filter { (_, t) -> e.kind == Kind.Generate || e.kind == Kind.Format || t.second > t.first }

    /**
     * Measures the open effect's targets in the background, if it measures and anything it depends
     * on has changed. Waits a moment first, so dragging a slider doesn't start it over and over.
     */
    private fun measure() {
        val e = effect ?: return
        val v = values ?: return
        if (!e.analyses) return
        val p = project
        val targets = targets(e, v)
        val key = listOf(p, targets, e.id, e.analysisKey(v))
        if (key == analysisKey) return
        analysisJob?.cancel()
        analysisKey = key
        analyses = null
        measuring = 0f
        ghosts = emptyMap()
        if (previewing) stop()
        analysisJob = scope.launch {
            val me = coroutineContext[Job]!!
            delay(150)
            val result = withContext(Dispatchers.Default) {
                measureAll(e, v, p, targets, me) { pr -> scope.launch { if (analysisJob === me) measuring = pr } }
            }
            if (analysisJob === me && result != null) {
                analyses = result
                measuring = null
                updateGhost()
            }
        }
    }

    /** Measures [e]'s [targets] in [p], one track after another; null if cancelled. */
    private fun measureAll(
        e: Effect, v: Values, p: Project, targets: List<Pair<Int, Pair<Long, Long>>>, me: Job, progress: (Float) -> Unit,
    ): Map<Int, Any>? {
        val out = HashMap<Int, Any>()
        var shown = 0f
        for ((k, t) in targets.withIndex()) {
            val (lane, ab) = t
            val doc = p.tracks[lane].document
            val r = e.analyse(Range(doc, ab.first, ab.second), doc.sampleRate, v, { pr ->
                val all = (k + pr) / targets.size
                if (all - shown >= 0.02f) {
                    shown = all
                    progress(all)
                }
            }, { !me.isActive }) ?: return null
            out[lane] = r
        }
        return out
    }

    /** Learns from the selection on the cursor's track, for effects that need a sample: noise reduction's noise. */
    fun learn() {
        val e = effect ?: return
        val sel = selection ?: return
        if (!e.learns || learning) return
        val doc = project.tracks[lane].document
        learning = true
        scope.launch {
            val result = withContext(Dispatchers.Default) { e.learn(Range(doc, sel.start, sel.end), doc.sampleRate) { false } }
            if (result != null) learned[e.id] = result
            learning = false
            note = text(R.string.note_learned)
            updateGhost()
        }
    }

    fun setValue(id: String, value: Double) {
        val v = values ?: return
        v[id] = value
        changed()
    }

    fun setText(id: String, value: String) {
        val v = values ?: return
        v.setText(id, value)
        changed()
    }

    fun applyPreset(p: Preset?) {
        val v = values ?: return
        if (p == null) v.reset() else v.apply(p)
        changed()
    }

    private fun changed() {
        valuesVersion++
        val e = effect ?: return
        val v = values ?: return
        measure()
        // Preview starts again, once the slider settles rather than on every step of a drag, when
        // the output's length or make-up changed; or when it renders slowly from the start, as
        // played on, the change would be heard late.
        val reshaped = builtKey != null && shapeOf(e, v, analyses) != builtKey
        if (previewing && (reshaped || built.any { !it.render.anywhere && !it.render.fast })) {
            restartJob?.cancel()
            restartJob = scope.launch {
                delay(250)
                if (previewing) preview()
            }
        }
        updateGhost()
    }

    private var restartJob: Job? = null

    private fun tailOf(e: Effect, v: Values) = if (e.hasTail && v.toggle("ring")) e.tail(v, project.sampleRate) else 0L

    /** What the panel says it'll work on. */
    fun targetDescription(): String {
        val e = effect ?: return ""
        val sel = selection
        return when {
            e.kind == Kind.Format -> text(R.string.target_format, format(document))
            e.kind == Kind.Generate -> when {
                sel == null -> text(R.string.target_cursor)
                mixing(e) -> text(R.string.target_mix_selection)
                else -> text(R.string.target_replace_selection)
            }
            sel != null -> text(R.string.target_selection, seconds(sel.frames))
            else -> text(R.string.target_whole)
        }
    }

    /** Whether a generator is set to mix into the selection rather than replace it. */
    private fun mixing(e: Effect, v: Values? = values) =
        selection != null && e.params.any { it.id == "how" } && v?.choice("how") == 1

    /**
     * The open effect's output on track [lane]: frames [a, b) of it, made into [render], at [rate]
     * (which differs from the track's for a change of sample rate).
     */
    private class Built(val lane: Int, val rate: Int, val a: Long, val b: Long, val render: Render)

    /** The open effect's renders, following the sliders: what preview, the ghost and Apply use. */
    private var built: List<Built> = emptyList()
    /** What [built] was made from: see [shapeOf]. */
    private var builtKey: Any? = null

    /**
     * Everything [e]'s output is made from besides the settings it reads as it goes: the tracks,
     * targets, what it measured, the tail, and for effects whose length or make-up follows their
     * settings, the settings themselves.
     */
    private fun shapeOf(e: Effect, v: Values, measured: Map<Int, Any>?): List<Any?> {
        val t = targets(e, v)
        return listOf(
            project, e, t, t.map { analysisFor(e, it.first, measured) }, tailOf(e, v), mixing(e, v),
            if (e.kind == Kind.Process) null else v.state(),
        )
    }

    /** The open effect's renders, made again if anything they're made from has changed. */
    private fun renders(): List<Built> {
        val e = effect
        val v = values
        if (e == null || v == null || !effectReady) return dropRenders()
        val key = shapeOf(e, v, analyses)
        if (key == builtKey) return built
        dropRenders()
        built = make(e, v, analyses, live = true)
        builtKey = key
        return built
    }

    private fun dropRenders(): List<Built> {
        if (previewing) stop()
        built.forEach { it.render.close() }
        built = emptyList()
        builtKey = null
        return built
    }

    /** Whether [e], as it starts, has been measured slower than real time on this phone. */
    fun slowHere(e: Effect): Boolean = speeds.get(speedKey(e, Values(e)))?.let { it < 1.0 } == true

    /** Remembered speeds are per effect and per choice, as choices tend to pick the method: Quick or Thorough. */
    private fun speedKey(e: Effect, v: Values) =
        e.id + e.params.filterIsInstance<ChoiceParam>().joinToString("") { ":" + v.choice(it.id) }

    /**
     * Renders of [e] with [v]alues, using what it [measured], one for each track it works on. Live
     * ones follow the sliders as they move; the others are for values that won't change.
     */
    private fun make(e: Effect, v: Values, measured: Map<Int, Any>?, live: Boolean): List<Built> {
        val p = project
        val tail = tailOf(e, v)
        val mix = mixing(e, v)
        val key = speedKey(e, v)
        return targets(e, v).map { (lane, t) ->
            val (a, b) = t
            val doc = p.tracks[lane].document
            val analysis = analysisFor(e, lane, measured)
            val rate = if (e.kind == Kind.Format) e.outRate(doc.sampleRate, v) else doc.sampleRate
            val r = Render(key, rate, speeds, keep = true, live = live, spill = spill, version = { v.version }) {
                output(e, v, doc, a, b, analysis, tail, mix)
            }
            Built(lane, rate, a, b, r)
        }
    }

    /** [e]'s output over frames [a, b) of [doc]. Made once for each worker rendering it. */
    private fun output(e: Effect, v: Values, doc: Document, a: Long, b: Long, analysis: Any?, tail: Long, mix: Boolean): Samples {
        val rate = doc.sampleRate
        return when (e.kind) {
            Kind.Process -> {
                val wet = e.output(Range(doc, a, b), rate, v, tail, analysis)
                if (tail > 0) TailMix(wet, doc, a, b - a) else wet
            }
            Kind.Resize -> e.output(Range(doc, a, b), rate, v, 0, analysis)
            Kind.Generate -> {
                // Its own length if it has one, else as long as the selection, or the Length setting.
                val frames = e.fixedLength(v, rate) ?: if (b > a) b - a else (v.number("duration") * rate).toLong()
                val made = e.output(Padded(Empty(doc.channels), frames), rate, v, 0)
                if (b > a && mix) Mixed(Range(doc, a, b), made) else made
            }
            Kind.Format -> e.output(Range(doc, 0, doc.frames), rate, v, 0)
        }
    }

    fun togglePreview() = if (previewing) stop() else preview()

    /**
     * Loops the effect's output: live, so slider changes are heard as soon as they're rendered.
     * With several tracks selected, it's their outputs mixed. Waits to start, and waits again
     * rather than stutter, as rendering needs.
     */
    fun preview() {
        val e = effect ?: return
        val v = values ?: return
        if (!effectReady) return
        if (playing) {
            player.stop()
            playing = false
        }
        val built = renders()
        if (built.isEmpty() || built.all { it.render.frames == 0L }) return
        val p = project
        fun part(b: Built, s: Samples) = p.tracks[b.lane].let { Part(s, it.gain, it.pan) }
        val wet = mixOf(built.map { part(it, it.render.now) })
        val dry = mixOf(built.map { part(it, Range(p.tracks[it.lane].document, it.a, it.a + it.render.frames)) })
        val switch = Switch(wet, dry).also { it.useDry = bypass && e.kind != Kind.Format }
        start(Playable(switch, built.map { it.render }), built[0].rate, 0, wet.frames, 0, offset = built[0].a)
        previewing = true
        previewSwitch = switch
    }

    fun toggleBypass() {
        bypass = !bypass
        previewSwitch?.useDry = bypass
    }

    /** Applies the open effect, as a step in the history, and selects what it made. */
    fun applyEffect() {
        val e = effect ?: return
        val v = values ?: return
        if (!effectReady) return
        // Freeze the values: the sliders can move while it renders.
        val frozen = v.copy()
        lastApplied = frozen
        apply(e, frozen, analyses)
    }

    /** The last effect applied and its settings, for Apply again; kept while the app runs. */
    var lastApplied by mutableStateOf<Values?>(null)
        private set

    /** Whether Apply again can run on the tracks as they are. */
    val canApplyAgain: Boolean
        get() {
            val e = lastApplied?.effect ?: return false
            if (recording || busy != null || !ready) return false
            // Noise reduction and the like need what they learned; it's kept, but check.
            if (e.learns && !e.analyses && learned[e.id] == null) return false
            return e.kind == Kind.Generate || project.frames > 0
        }

    /**
     * Applies the last effect again, with the same settings, to the selection (or whatever it
     * works on). Effects that measure their input measure the new one first.
     */
    fun applyAgain() {
        val v = lastApplied ?: return
        val e = v.effect
        if (!canApplyAgain) return
        stop()
        val frozen = v.copy()
        val known = if (e.learns) learned[e.id] else null
        if (known != null || !e.analyses) return apply(e, frozen, null)
        val p = project
        val targets = targets(e, frozen)
        busy = 0f
        job = scope.launch {
            val me = coroutineContext[Job]!!
            val result = try {
                withContext(Dispatchers.Default) { measureAll(e, frozen, p, targets, me, progress(me)) }
            } finally {
                if (job === me) busy = null
            }
            if (job === me && result != null && project === p) apply(e, frozen, result)
        }
    }

    /** Applies [e] with [v]alues, and what it [measured], to each track it works on. */
    private fun apply(e: Effect, v: Values, measured: Map<Int, Any>?) {
        stop()
        val p = project
        val label = Labels.EFFECT + e.id
        if (e === Silence) {
            val a = selection?.start ?: cursor
            val b = selection?.end ?: cursor
            val frames = if (b > a) b - a else (v.number("duration") * p.sampleRate).toLong()
            editLanes(label, a, Selection.between(a, a + frames)) { it.padded(a).replace(a, b, listOf(Piece.silence(frames))) }
            return
        }
        val made = make(e, v, measured, live = false)
        if (made.isEmpty()) return
        // Whatever preview has already made with these same settings is used rather than made again.
        val live = values
        if (effect === e && live != null && live.sameAs(v) && builtKey == shapeOf(e, v, measured)) {
            for ((m, b) in made.zip(built)) m.render.adopt(b.render)
        }
        // Generators make new audio rather than replace what's there, so their joins can blend.
        render(made.map { it.render }, made[0].rate, effect = e.kind != Kind.Generate) { sources ->
            val tracks = p.tracks.toMutableList()
            for ((b, source) in made.zip(sources)) {
                val piece = listOf(Piece(source, 0, source.frames))
                val d = tracks[b.lane].document.padded(b.a)
                val next = when (e.kind) {
                    Kind.Format -> Document.of(source)
                    Kind.Process -> d.replace(b.a, minOf(b.a + source.frames, d.frames), piece)
                    else -> d.replace(b.a, b.b, piece)
                }
                tracks[b.lane] = tracks[b.lane].copy(document = next)
            }
            val format = e.kind == Kind.Format
            val a = made[0].a
            val sel = if (format) null else Selection.between(a, a + sources.maxOf { it.frames })
            edit(label, Project(tracks), if (format) 0 else a, sel)
            updateGhost()
        }
    }

    /**
     * Seconds it would take to make the rest of the open effect's output, at this phone's speed for
     * it, if that's known and long enough to mention; else null. Nothing once preview has made it all.
     */
    var applyEstimate by mutableStateOf<Double?>(null)
        private set

    /** Shows the renders what's on screen, and redraws the ghosts from what they've made, shortly. */
    fun updateGhost() {
        ghostJob?.cancel()
        val e = effect
        if (e == null || values == null || !effectReady) {
            ghosts = emptyMap()
            dropRenders()
            return
        }
        val vp = viewport
        if (vp.width <= 0) return
        ghostJob = scope.launch {
            delay(40)
            // While previewing, a change of shape waits for preview to start again.
            val built = if (previewing) built else renders()
            if (e.kind == Kind.Format) {
                ghosts = emptyMap()
                return@launch
            }
            for (b in built) b.render.show(floor(vp.start).toLong() - b.a, ceil(vp.end).toLong() - b.a)
            ghosts = withContext(Dispatchers.Default) { built.mapNotNull { b -> ghostOf(b, vp)?.let { b.lane to it } }.toMap() }
        }
    }

    /**
     * While an effect is open: redraws the ghosts as its renders make more, and keeps the estimate
     * up to date. Ten times a second, and only when something's changed.
     */
    private fun watch() {
        watchJob?.cancel()
        watchJob = scope.launch {
            var seen = -1L
            while (true) {
                delay(100)
                val b = built
                val revision = b.sumOf { it.render.revision.toLong() } + b.size
                applyEstimate = if (b.isEmpty() || b.any { !it.render.speedKnown }) null
                else b.sumOf { it.render.secondsLeft() }.takeIf { it > Policy.NOTEWORTHY }
                if (revision == seen || ghostJob?.isActive == true || effect?.kind == Kind.Format) continue
                seen = revision
                val vp = viewport
                ghosts = withContext(Dispatchers.Default) { b.mapNotNull { x -> ghostOf(x, vp)?.let { x.lane to it } }.toMap() }
            }
        }
    }

    private var watchJob: Job? = null

    /** The ghost of [built] over [vp], from what's been rendered so far; null if none of it is on screen. */
    private fun ghostOf(built: Built, vp: Viewport): Ghost? {
        val out = built.render
        val a = built.a
        val j0 = maxOf(0L, floor(vp.start).toLong() - a)
        val j1 = minOf(out.frames, ceil(vp.end).toLong() - a)
        if (j1 <= j0) return null
        val ch = out.channels
        val x0 = maxOf(0, floor(vp.xOf(a + j0)).toInt())
        val x1 = minOf(vp.width, ceil(vp.xOf(a + j1)).toInt())
        if (x1 <= x0) return null
        val cols = Array(ch) { FloatArray((x1 - x0) * 2) { i -> if (i % 2 == 0) Float.POSITIVE_INFINITY else Float.NEGATIVE_INFINITY } }
        out.peek(j0, j1) { start, buf, n ->
            for (f in 0 until n) {
                val j = start + f
                if (j < j0 || j >= j1) continue
                val x = vp.xOf(a + j).toInt() - x0
                if (x < 0 || x >= x1 - x0) continue
                for (c in 0 until ch) {
                    val s = buf[f * ch + c]
                    if (s < cols[c][2 * x]) cols[c][2 * x] = s
                    if (s > cols[c][2 * x + 1]) cols[c][2 * x + 1] = s
                }
            }
        }
        return Ghost(vp, x0, cols)
    }

    // Recording

    /** A recording under way into track [lane]: frames [a, b) of [base] are being replaced by the take. */
    private class Live(val writer: Source.Writer, val recorder: Recorder, val base: Document, val a: Long, val b: Long, val lane: Int) {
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
        val free = runCatching { storage.getAllocatableBytes(storage.getUuidForPath(store.data)) }
            .getOrDefault(store.data.usableSpace)
        secondsLeft = free / (s.channels * s.encoding.bytes * s.sampleRate.toLong())
    }

    /**
     * Starts recording at the cursor, or over the selection (punch-in). The caller must have the
     * microphone permission.
     */
    @Suppress("MissingPermission")
    fun startRecording() {
        if (recording || !ready || busy != null) return
        if (effectsOpen) closeEffects()
        stop()
        val p = project
        val lane = this.lane
        var base = p.tracks[lane].document
        if (base.frames == 0L && p.tracks.size == 1) {
            // Nothing yet: record in the format the settings ask for.
            val (rate, channels) = settings.newFormat()
            base = Document.empty(rate, channels)
        }
        val a = selection?.start ?: cursor
        val b = selection?.end ?: a
        // A track shorter than where the cursor is gets silence up to it.
        base = base.padded(a)
        val writer = store.writer(base.channels, base.sampleRate, settings.encoding)
        val config = RecordConfig(
            settings.micMode.source, settings.inputDevice(), settings.noiseSuppression, settings.autoGain,
            settings.soundActivated, settings.triggerDb.toDouble(), settings.hangTenths / 10.0,
        )
        val recorder = try {
            Recorder.start(context, writer, config) { message -> scope.launch { recordingFailed(message) } }
        } catch (e: Exception) {
            writer.close()
            error = text(R.string.error_record_start, e.message ?: "")
            return
        }
        history = history.amend(here())
        live = Live(writer, recorder, base, a, b, lane)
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

    /** Sound-activated recording waiting for sound. */
    var recordingWaiting by mutableStateOf(false)
        private set

    /** Switches sound activation on or off, during a recording too. */
    fun toggleSoundActivated() {
        settings.soundActivated = !settings.soundActivated
        live?.recorder?.trigger?.enabled = settings.soundActivated
    }

    /** The trigger level as a fraction of full scale, for the meter. */
    val triggerLevel get() = Math.pow(10.0, settings.triggerDb / 20.0).toFloat()

    /** Stops recording and keeps the take as a step in the history, selected. */
    fun stopRecording() {
        val l = live ?: return
        l.recorder.stop()
        val source = l.writer.finish()
        live = null
        recordingPaused = false
        recordingWaiting = false
        level = 0f
        if (source.frames > 0) {
            val doc = l.base.replace(l.a, l.b, listOf(Piece(source, 0, source.frames)))
            // The take, selected: play hears it, and recording again re-takes it.
            val take = Selection(l.a, l.a + source.frames)
            history = history.push(State(Labels.RECORD, project.replace(l.lane, doc), history.current.name, l.a, take, l.lane..l.lane))
            restore(history.current)
            viewport = if (doc.frames == source.frames) viewport.fit() else viewport.showing(take.start, take.end)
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
        error = text(R.string.error_record_stopped, message)
    }

    /** Called every screen frame while playing, recording or opening. */
    fun tick() {
        opening?.let { o ->
            o.document = Document.of(o.source)
            if (o.source.frames > viewport.total) viewport = viewport.copy(total = o.source.frames)
        }
        if (playing) {
            val at = player.position()
            if (at >= 0) {
                playhead = playOffset + at
                if (!previewing) viewport = viewport.following(playhead)
            }
            playWaiting = if (player.waiting) player.readiness() else null
            playStarted = player.started
        }
        val l = live ?: return
        val s = l.source
        val take = Piece(s, 0, s.frames)
        l.document = l.base.replace(l.a, l.b, listOf(take))
        val head = l.a + take.frames
        cursor = head
        level = maxOf(l.recorder.takeLevel(), level * 0.9f)
        clipped = l.recorder.clipped
        val waiting = l.recorder.trigger.waiting
        if (waiting != recordingWaiting) {
            recordingWaiting = waiting
            updateService()
        }
        checkSpace(l)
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
        return Viewport(s, per, vp.width, total = maxOf(live?.document?.frames ?: 0L, project.frames, ceil(s + width * per).toLong()))
    }

    /** The take so far, while recording: shown as a growing region. */
    val take: Selection? get() = live?.let { Selection.between(it.a, it.a + it.source.frames) }

    // Moving about

    /** How long what's shown is: the longest track. */
    val shownFrames get() = shownTracks.maxOf { it.document.frames }

    /** Puts the cursor at [frame] on track [lane], dropping the selection. Playback jumps there too. */
    fun placeCursor(frame: Long, lane: Int = this.lane) {
        if (recording) return
        cursor = frame.coerceIn(0, shownFrames)
        lanes = lane..lane
        selection = null
        if (playing && !previewing) {
            player.stop()
            playing = false
            play()
        }
        selectionMoved()
    }

    /** Changes the selection, on tracks [lanes]. Playback of the old one stops. */
    fun select(sel: Selection?, lanes: IntRange = this.lanes) {
        if (recording) return
        if ((sel != selection || lanes != this.lanes) && playing && (selection != null || previewing)) stop()
        selection = sel
        this.lanes = lanes
        sel?.let { cursor = it.start }
        selectionMoved()
    }

    private fun selectionMoved() {
        if (effect != null) {
            measure()
            updateGhost()
        }
    }

    /** Selects the stretch of sound, or silence, around [frame] on track [lane]. */
    fun selectStretch(frame: Long, lane: Int = this.lane) {
        val p = project
        val doc = p.tracks.getOrNull(lane)?.document ?: return
        scope.launch {
            val range = withContext(Dispatchers.Default) { doc.stretchAround(frame) }
            if (project === p && !range.isEmpty()) select(Selection(range.first, range.last + 1), lane..lane)
        }
    }

    fun toStart() {
        val target = selection?.start ?: 0
        if (selection == null) placeCursor(0)
        viewport = viewport.following(target)
    }

    /** Selects everything, on every track. */
    fun selectAll() = select(Selection.between(0, project.frames), project.tracks.indices)

    fun zoomToSelection() {
        val sel = selection ?: return
        viewport = viewport.showing(sel.start, sel.end)
    }

    /** Whether the editor shows a spectrogram rather than the waveform. Remembered. */
    var spectrogramView: Boolean
        get() = settings.spectrogram
        set(v) {
            settings.spectrogram = v
        }

    /** Selection edges and the cursor, set by hand, land on the nearest zero crossing. */
    var snapToZero: Boolean
        get() = settings.snapToZero
        set(v) {
            settings.snapToZero = v
        }

    /** [frame] on track [lane], moved to the nearest zero crossing within 25 ms if snapping is on. */
    fun snapped(frame: Long, lane: Int = this.lane): Long {
        if (!snapToZero) return frame
        val doc = shownTracks.getOrNull(lane)?.document ?: return frame
        return doc.zeroCrossingNear(frame, (doc.sampleRate * SNAP_SECONDS).toInt())
    }

    // Analysing

    /** What the Analyse sheet shows, once measured; null while measuring or before. */
    var stats by mutableStateOf<net.bitplane.android.resample.audio.Stats?>(null)
        private set
    /** 0 to 1 while measuring for the Analyse sheet. */
    var statsProgress by mutableStateOf<Float?>(null)
        private set
    private var statsJob: Job? = null

    /** Measures the selection, or the whole file, for the Analyse sheet. */
    fun analyse() {
        statsJob?.cancel()
        val doc = document
        val sel = selection
        val (a, b) = if (sel != null) sel.start to sel.end else 0L to doc.frames
        stats = null
        statsProgress = 0f
        statsJob = scope.launch {
            val me = coroutineContext[Job]!!
            var shown = 0f
            val result = withContext(Dispatchers.Default) {
                net.bitplane.android.resample.audio.Stats.measure(Range(doc, a, b), doc.sampleRate, { p ->
                    if (p - shown >= 0.02f) {
                        shown = p
                        scope.launch { if (statsJob === me) statsProgress = p }
                    }
                }, { !me.isActive })
            }
            if (statsJob === me) {
                stats = result
                statsProgress = null
            }
        }
    }

    fun closeAnalysis() {
        statsJob?.cancel()
        statsJob = null
        stats = null
        statsProgress = null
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
            history.amend(here()),
            clipboard,
            l?.let { PendingRecording(it.source.id, it.a, it.b, project.tracks[it.lane].id) },
            listening,
        )
        scope.launch(saver) {
            try {
                session.save(sessionFile)
                store.arrange(session.current, session.sources)
            } catch (e: Exception) {
                Log.w(TAG, "Saving the session", e)
            }
        }
    }

    private var serviceUp = false

    private fun updateService() {
        val needed = (playing && !previewing) || recording
        if (needed || serviceUp) AudioService.update(context, needed)
        serviceUp = needed
    }

    private companion object {
        const val TAG = "Editor"
        /** How far snapping looks for a zero crossing: half a cycle at 20 Hz. */
        const val SNAP_SECONDS = 0.025
    }
}
