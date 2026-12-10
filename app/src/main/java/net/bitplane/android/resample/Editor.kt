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
import net.bitplane.android.resample.audio.Listening
import net.bitplane.android.resample.audio.PendingRecording
import net.bitplane.android.resample.audio.Piece
import net.bitplane.android.resample.audio.Project
import net.bitplane.android.resample.audio.Samples
import net.bitplane.android.resample.audio.Selection
import net.bitplane.android.resample.audio.Session
import net.bitplane.android.resample.audio.Source
import net.bitplane.android.resample.audio.State
import net.bitplane.android.resample.audio.Store
import net.bitplane.android.resample.audio.zeroCrossingNear
import net.bitplane.android.resample.fx.Cropped
import net.bitplane.android.resample.fx.Effect
import net.bitplane.android.resample.fx.Empty
import net.bitplane.android.resample.fx.Info
import net.bitplane.android.resample.fx.Kind
import net.bitplane.android.resample.fx.Mixed
import net.bitplane.android.resample.fx.Padded
import net.bitplane.android.resample.fx.Preset
import net.bitplane.android.resample.fx.RandomAccess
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
    private val audio = context.getSystemService(AudioManager::class.java)

    private fun text(@StringRes id: Int, vararg args: Any) = context.getString(id, *args)

    var history by mutableStateOf(blank())
        private set

    /** The tracks as the current step left them. */
    val project: Project get() = history.current.project

    /** The track the cursor is on: where edits, effects and recording go. */
    private var lane = 0
    private val laneIndex get() = lane.coerceIn(project.tracks.indices)

    /**
     * The cursor's track's document as shown: the current step's, or while recording, that with
     * the take so far.
     */
    val document: Document get() = live?.document ?: opening?.document ?: project.tracks[laneIndex].document

    /** What's muted and soloed: not edits, so not in the history, but saved. */
    var listening by mutableStateOf(Listening.ALL)
        private set
    val title: String get() = history.current.name ?: text(R.string.untitled)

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

    /** The frame being heard, while playing or previewing. Updated every screen frame by the UI. */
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

    /** Records an edit to the cursor's track: [doc] becomes its document, with the cursor and selection as given. */
    private fun edit(label: String, doc: Document, cursor: Long, selection: Selection?, name: String? = history.current.name) =
        edit(label, project.replace(laneIndex, doc), cursor, selection, name)

    /** Records an edit: [project] becomes current, with the cursor and selection as given. */
    private fun edit(label: String, project: Project, cursor: Long, selection: Selection?, name: String? = history.current.name) {
        stop()
        history = history.amend(history.current.copy(cursor = this.cursor, selection = this.selection))
            .push(State(label, project, name, cursor, selection))
        restore(history.current)
        save()
    }

    /** Shows [state]: its tracks, cursor and selection. */
    private fun restore(state: State) {
        selection = state.selection
        cursor = state.cursor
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
        history = history.amend(history.current.copy(cursor = cursor, selection = selection)).jump(index)
        restore(history.current)
        save()
    }

    fun copy() {
        val sel = selection ?: return
        clipboard = document.crop(sel.start, sel.end)
        note = text(R.string.note_copied)
        save()
    }

    fun cut() {
        if (busy != null) return
        val sel = selection ?: return
        clipboard = document.crop(sel.start, sel.end)
        edit(Labels.CUT, document.delete(sel.start, sel.end), sel.start, null)
    }

    fun delete() {
        if (busy != null) return
        val sel = selection ?: return
        edit(Labels.DELETE, document.delete(sel.start, sel.end), sel.start, null)
    }

    /**
     * Pastes over the selection, or at the cursor, and selects what was pasted, ready to hear.
     * What's copied from a file of another format is converted to this one first.
     */
    fun paste() {
        if (busy != null) return
        insert(clipboard ?: return, Labels.PASTE)
    }

    /** Puts [clip] over the selection or at the cursor, converting its format if it differs. */
    private fun insert(clip: Document, label: String) {
        val doc = document
        if (doc.frames == 0L) {
            // Nothing here yet: take the clip's format.
            edit(label, Document(clip.sampleRate, clip.channels, clip.pieces), 0, Selection.between(0, clip.frames))
            return
        }
        val a = selection?.start ?: cursor
        val b = selection?.end ?: cursor
        if (clip.sampleRate == doc.sampleRate && clip.channels == doc.channels) {
            edit(label, doc.replace(a, b, clip.pieces), a, Selection.between(a, a + clip.frames))
            return
        }
        render(convert(Range(clip, 0, clip.frames), clip.sampleRate, doc.sampleRate, doc.channels), doc.sampleRate) { source ->
            note = text(R.string.note_converted, format(doc))
            edit(label, doc.replace(a, b, listOf(Piece(source, 0, source.frames))), a, Selection.between(a, a + source.frames))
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

    fun trim() {
        if (busy != null) return
        val sel = selection ?: return
        edit(Labels.TRIM, document.crop(sel.start, sel.end), 0, null)
    }

    fun insertSilence(frames: Long) {
        if (frames <= 0 || busy != null) return
        val a = selection?.start ?: cursor
        val b = selection?.end ?: cursor
        edit(Labels.SILENCE, document.replace(a, b, listOf(Piece.silence(frames))), a, Selection.between(a, a + frames))
    }

    /** A fresh, blank document, as a step that can be undone. */
    fun newDocument() {
        if (recording || busy != null) return
        val (rate, channels) = settings.newFormat()
        edit(Labels.NEW, Project.of(Document.empty(rate, channels)), 0, null, name = null)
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
                edit(Labels.OPEN, Project.of(Document.of(source)), 0, null, name = title)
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
                insert(Document.of(source), Labels.INSERT)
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
        val mix = p.mix(listening)
        val sel = selection
        val (a, b) = if (selectionOnly && sel != null) sel.start to sel.end else 0L to p.frames
        if (b <= a) return
        val rate = options.rateFor(p.sampleRate)
        val samples = convert(Cropped(mix, a, b), p.sampleRate, rate, options.channelsFor(mix.channels))
        val file = File(File(context.cacheDir, "exports").apply { mkdirs() }, name)
        error = null
        busy = 0f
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

    /** Stops whatever is opening or applying. */
    fun cancel() {
        job?.cancel()
        job = null
        busy = null
    }

    /**
     * Writes [samples] to a new source in the background, with progress and cancel, then calls
     * [done] with it on the main thread.
     */
    private fun render(samples: Samples, rate: Int, effect: Boolean = false, done: (Source) -> Unit) {
        stop()
        busy = 0f
        job = scope.launch {
            val me = coroutineContext[Job]!!
            val progress = progress(me)
            try {
                val source = withContext(Dispatchers.Default) {
                    store.writer(samples.channels, rate, Encoding.F32, effect).use { w ->
                        val chunk = 8192
                        val buffer = FloatArray(chunk * samples.channels)
                        var at = 0L
                        while (at < samples.frames) {
                            ensureActive()
                            val n = minOf(samples.frames - at, chunk.toLong()).toInt()
                            samples.read(at, n, buffer)
                            w.write(buffer, n)
                            at += n
                            progress(at.toFloat() / samples.frames)
                        }
                        w.finish()
                    }
                }
                done(source)
                store.unpin(source.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Rendering", e)
                error = e.message ?: e.javaClass.simpleName
            } finally {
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
        val mix = p.mix(listening)
        val sel = selection
        var from = sel?.start ?: cursor
        val to = sel?.end ?: p.frames
        if (from >= to) from = 0
        start(mix, p.sampleRate, from, to, if (looping) sel?.start ?: 0 else null, offset = 0)
    }

    /** Starts the player. The playhead shows frame [offset] plus the player's position. */
    private fun start(samples: Samples, rate: Int, from: Long, to: Long, loopFrom: Long?, offset: Long) {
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

    private fun stopped() {
        playing = false
        previewing = false
        previewSwitch = null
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
    var ghost by mutableStateOf<Ghost?>(null)
        private set
    private var previewSwitch: Switch? = null
    private var previewTail = 0L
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
        measure()
        updateGhost()
    }

    /** Back from the panel to the browser. */
    fun browse() {
        stop()
        effect = null
        values = null
        ghost = null
        forgetAnalysis()
    }

    /** What the open effect measured over its target, if it measures; null until done. */
    var analysis by mutableStateOf<Any?>(null)
        private set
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
        analysis = null
        measuring = null
    }

    /** Whether the open effect has what it needs: its measurement, or what it learns. */
    val effectReady: Boolean
        get() {
            val e = effect ?: return false
            return when {
                // Something learned is used as soon as it's there; else a measurement, if it measures.
                e.learns && learned[e.id] != null -> true
                e.analyses -> analysis != null && measuring == null
                e.learns -> false
                else -> true
            }
        }

    private fun analysisFor(e: Effect): Any? = (if (e.learns) learned[e.id] else null) ?: analysis

    /** Whether the open effect is using something learned rather than measured. */
    val usingLearned get() = effect?.let { it.learns && learned[it.id] != null } == true

    /** Goes back to measuring, for effects that can learn instead. */
    fun forgetLearned() {
        val e = effect ?: return
        learned.remove(e.id)
        updateGhost()
    }

    /** A line about the open effect's input, from what it measured or learned. */
    fun effectInfo(): Info? {
        val e = effect ?: return null
        return e.info(analysisFor(e), document.sampleRate, document.channels)
    }

    /**
     * Measures the open effect's target in the background, if it measures and anything it depends
     * on has changed. Waits a moment first, so dragging a slider doesn't start it over and over.
     */
    private fun measure() {
        val e = effect ?: return
        val v = values ?: return
        if (!e.analyses) return
        val doc = document
        val (a, b) = target(e)
        val key = listOf(doc, a, b, e.id, e.analysisKey(v))
        if (key == analysisKey) return
        analysisJob?.cancel()
        analysisKey = key
        analysis = null
        measuring = 0f
        ghost = null
        if (previewing) stop()
        analysisJob = scope.launch {
            val me = coroutineContext[Job]!!
            delay(150)
            var shown = 0f
            val result = withContext(Dispatchers.Default) {
                e.analyse(Range(doc, a, b), doc.sampleRate, v, { p ->
                    if (p - shown >= 0.02f) {
                        shown = p
                        scope.launch { if (analysisJob === me) measuring = p }
                    }
                }, { !me.isActive })
            }
            if (analysisJob === me && result != null) {
                analysis = result
                measuring = null
                updateGhost()
            }
        }
    }

    /** Learns from the selection, for effects that need a sample: noise reduction's noise. */
    fun learn() {
        val e = effect ?: return
        val sel = selection ?: return
        if (!e.learns || learning) return
        val doc = document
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
        // Things that change the output's length need the preview started again: once the slider
        // settles, not on every step of a drag.
        if (previewing && (e.kind != Kind.Process || (e.hasTail && tailOf(e, v) != previewTail))) {
            restartJob?.cancel()
            restartJob = scope.launch {
                delay(250)
                if (previewing) preview()
            }
        }
        updateGhost()
    }

    private var restartJob: Job? = null

    private fun tailOf(e: Effect, v: Values) = if (e.hasTail && v.toggle("ring")) e.tail(v, document.sampleRate) else 0L

    /** What the open effect works on: frames [a, b) of the document. */
    private fun target(e: Effect): Pair<Long, Long> {
        val doc = document
        val sel = selection
        return when (e.kind) {
            Kind.Format -> 0L to doc.frames
            Kind.Generate -> (sel?.start ?: cursor) to (sel?.end ?: cursor)
            else -> if (sel != null) sel.start to sel.end else 0L to doc.frames
        }
    }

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

    private class Built(val output: Samples, val rate: Int, val a: Long, val b: Long)

    /** The open effect's output with its current [v]alues. */
    private fun build(e: Effect, v: Values, analysis: Any? = analysisFor(e)): Built {
        val doc = document
        val rate = doc.sampleRate
        val (a, b) = target(e)
        val out = when (e.kind) {
            Kind.Process -> {
                val tail = tailOf(e, v)
                val wet = e.output(Range(doc, a, b), rate, v, tail, analysis)
                if (tail > 0) TailMix(wet, doc, a, b - a) else wet
            }
            Kind.Resize -> e.output(Range(doc, a, b), rate, v, 0, analysis)
            Kind.Generate -> {
                // Its own length if it has one, else as long as the selection, or the Length setting.
                val frames = e.fixedLength(v, rate) ?: if (b > a) b - a else (v.number("duration") * rate).toLong()
                val made = e.output(Padded(Empty(doc.channels), frames), rate, v, 0)
                if (b > a && mixing(e, v)) Mixed(Range(doc, a, b), made) else made
            }
            Kind.Format -> e.output(Range(doc, 0, doc.frames), rate, v, 0)
        }
        return Built(out, if (e.kind == Kind.Format) e.outRate(rate, v) else rate, a, b)
    }

    fun togglePreview() = if (previewing) stop() else preview()

    /** Loops the effect's output, live: slider changes are heard on the next block. */
    fun preview() {
        val e = effect ?: return
        val v = values ?: return
        if (!effectReady) return
        if (playing) {
            player.stop()
            playing = false
        }
        val built = build(e, v)
        if (built.output.frames == 0L) return
        val dry = Range(document, built.a, built.a + built.output.frames)
        val switch = Switch(built.output, dry).also { it.useDry = bypass && e.kind != Kind.Format }
        previewTail = tailOf(e, v)
        start(switch, built.rate, 0, built.output.frames, 0, offset = built.a)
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
        apply(e, frozen, analysisFor(e))
    }

    /** The last effect applied and its settings, for Apply again; kept while the app runs. */
    var lastApplied by mutableStateOf<Values?>(null)
        private set

    /** Whether Apply again can run on the document as it is. */
    val canApplyAgain: Boolean
        get() {
            val e = lastApplied?.effect ?: return false
            if (recording || busy != null || !ready) return false
            // Noise reduction and the like need what they learned; it's kept, but check.
            if (e.learns && !e.analyses && learned[e.id] == null) return false
            return e.kind == Kind.Generate || document.frames > 0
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
        if (known != null || !e.analyses) {
            apply(e, frozen, known)
            return
        }
        val doc = document
        val (a, b) = target(e)
        busy = 0f
        job = scope.launch {
            val me = coroutineContext[Job]!!
            val progress = progress(me)
            val result = try {
                withContext(Dispatchers.Default) {
                    e.analyse(Range(doc, a, b), doc.sampleRate, frozen, progress) { !me.isActive }
                }
            } finally {
                if (job === me) busy = null
            }
            if (job === me && result != null && document === doc) apply(e, frozen, result)
        }
    }

    /** Applies [e] with [v]alues, measured or learned [analysis], to its target. */
    private fun apply(e: Effect, v: Values, analysis: Any?) {
        stop()
        val doc = document
        val label = Labels.EFFECT + e.id
        if (e === Silence) {
            val (a, b) = target(e)
            val frames = if (b > a) b - a else (v.number("duration") * doc.sampleRate).toLong()
            edit(label, doc.replace(a, b, listOf(Piece.silence(frames))), a, Selection.between(a, a + frames))
            return
        }
        val built = build(e, v, analysis)
        // Generators make new audio rather than replace what's there, so their joins can blend.
        render(built.output, built.rate, effect = e.kind != Kind.Generate) { source ->
            val piece = listOf(Piece(source, 0, source.frames))
            val a = built.a
            val next = when (e.kind) {
                Kind.Format -> Document.of(source)
                Kind.Process -> doc.replace(a, minOf(a + source.frames, doc.frames), piece)
                else -> doc.replace(a, built.b, piece)
            }
            val sel = if (e.kind == Kind.Format) null else Selection.between(a, a + source.frames)
            edit(label, next, if (e.kind == Kind.Format) 0 else a, sel)
            updateGhost()
        }
    }

    /** Recomputes the ghost for the current view, shortly, if it's cheap enough. */
    fun updateGhost() {
        ghostJob?.cancel()
        val e = effect
        val v = values
        if (e == null || v == null || e.kind == Kind.Format || !effectReady) {
            ghost = null
            return
        }
        val vp = viewport
        if (vp.width <= 0) return
        val built = build(e, v)
        ghostJob = scope.launch {
            delay(40)
            ghost = withContext(Dispatchers.Default) { ghostOf(built, vp) }
        }
    }

    private suspend fun ghostOf(built: Built, vp: Viewport): Ghost? = kotlinx.coroutines.coroutineScope {
        val out = built.output
        val a = built.a
        val j0 = maxOf(0L, floor(vp.start).toLong() - a)
        val j1 = minOf(out.frames, ceil(vp.end).toLong() - a)
        if (j1 <= j0) return@coroutineScope null
        // Output with state has to be run from its start.
        val from = if (out is RandomAccess) j0 else 0L
        if (j1 - from > GHOST_LIMIT) return@coroutineScope null
        val ch = out.channels
        val x0 = maxOf(0, floor(vp.xOf(a + j0)).toInt())
        val x1 = minOf(vp.width, ceil(vp.xOf(a + j1)).toInt())
        if (x1 <= x0) return@coroutineScope null
        val cols = Array(ch) { FloatArray((x1 - x0) * 2) { i -> if (i % 2 == 0) Float.POSITIVE_INFINITY else Float.NEGATIVE_INFINITY } }
        val chunk = 4096
        val buf = FloatArray(chunk * ch)
        var at = from
        while (at < j1) {
            ensureActive()
            val n = minOf(j1 - at, chunk.toLong()).toInt()
            out.read(at, n, buf)
            for (f in 0 until n) {
                val j = at + f
                if (j < j0) continue
                val x = vp.xOf(a + j).toInt() - x0
                if (x < 0 || x >= x1 - x0) continue
                for (c in 0 until ch) {
                    val s = buf[f * ch + c]
                    if (s < cols[c][2 * x]) cols[c][2 * x] = s
                    if (s > cols[c][2 * x + 1]) cols[c][2 * x + 1] = s
                }
            }
            at += n
        }
        Ghost(vp, x0, cols)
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
        var base = document
        if (base.frames == 0L) {
            val (rate, channels) = settings.newFormat()
            base = Document.empty(rate, channels)
        }
        val a = selection?.start ?: cursor.coerceIn(0, base.frames)
        val b = selection?.end ?: a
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
            history = history.push(State(Labels.RECORD, project.replace(laneIndex, doc), history.current.name, l.a, take))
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
        return Viewport(s, per, vp.width, total = maxOf(live?.document?.frames ?: 0L, ceil(s + width * per).toLong()))
    }

    /** The take so far, while recording: shown as a growing region. */
    val take: Selection? get() = live?.let { Selection.between(it.a, it.a + it.source.frames) }

    // Moving about

    /** Puts the cursor at [frame], dropping the selection. Playback jumps there too. */
    fun placeCursor(frame: Long) {
        if (recording) return
        cursor = frame.coerceIn(0, document.frames)
        selection = null
        if (playing && !previewing) {
            player.stop()
            playing = false
            play()
        }
        selectionMoved()
    }

    /** Changes the selection. Playback of the old one stops. */
    fun select(sel: Selection?) {
        if (recording) return
        if (sel != selection && playing && (selection != null || previewing)) stop()
        selection = sel
        sel?.let { cursor = it.start }
        selectionMoved()
    }

    private fun selectionMoved() {
        if (effect != null) {
            measure()
            updateGhost()
        }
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

    /** [frame], moved to the nearest zero crossing within 25 ms if snapping is on. */
    fun snapped(frame: Long): Long {
        if (!snapToZero) return frame
        return document.zeroCrossingNear(frame, (document.sampleRate * SNAP_SECONDS).toInt())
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
            history.amend(history.current.copy(cursor = cursor, selection = selection)),
            clipboard,
            l?.let { PendingRecording(it.source.id, it.a, it.b, project.tracks[laneIndex].id) },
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
        /** Frames the ghost will read: about 40 seconds at 48 kHz. */
        const val GHOST_LIMIT = 2_000_000L
        /** How far snapping looks for a zero crossing: half a cycle at 20 Hz. */
        const val SNAP_SECONDS = 0.025
    }
}
