package net.bitplane.android.resample.audio

import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder

/** A recording under way: source [id] going in at frames [a, b) of track [track]'s document. */
data class PendingRecording(val id: String, val a: Long, val b: Long, val track: Int = 0)

/**
 * Everything needed to carry on after the app is killed: the undo history, the clipboard, what's
 * muted and soloed, and any recording that was under way. Saved as text next to the sources,
 * written to a temporary file and renamed so a crash mid-save leaves the last good one.
 */
class Session(
    val history: History,
    /** What was copied: one document per track it came from. */
    val clipboard: List<Document> = emptyList(),
    val recording: PendingRecording? = null,
    val listening: Listening = Listening.ALL,
) {
    /** Sources the current tracks, the clipboard and a recording under way need: the user's work. */
    val current get() = history.current.project.sources.map { it.id }.toSet() +
        clipboard.flatMap { it.sources }.map { it.id } + listOfNotNull(recording?.id)

    /** Every source the session needs, the undo history's included. */
    val sources get() = current + history.sources.map { it.id }

    fun save(file: File) {
        val text = buildString {
            appendLine("resample-session 2")
            appendLine("index ${history.index}")
            line("listen", ids(listening.muted), ids(listening.soloed))
            for (s in history.states) {
                val sel = s.selection
                line("state", enc(s.label), enc(s.name ?: ""), s.cursor, sel?.start ?: -1, sel?.end ?: -1, s.lanes.first, s.lanes.last)
                for (t in s.project.tracks) {
                    val d = t.document
                    line("track", t.id, d.sampleRate, d.channels, t.gain, t.pan, enc(t.name ?: ""))
                    pieces(d)
                }
            }
            for (c in clipboard) {
                line("clipboard", c.sampleRate, c.channels)
                pieces(c)
            }
            recording?.let { line("recording", it.id, it.a, it.b, it.track) }
        }
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
    }

    private fun StringBuilder.pieces(doc: Document) {
        for (p in doc.pieces) {
            if (p.channel == Piece.ALL) line("piece", p.source?.id ?: "-", p.start, p.frames)
            else line("piece", p.source?.id ?: "-", p.start, p.frames, p.channel)
        }
    }

    private fun StringBuilder.line(vararg parts: Any) {
        parts.joinTo(this, " ")
        append('\n')
    }

    companion object {
        /** The history label of a recording recovered after a crash. */
        const val RECOVERED = "recovered"

        private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").ifEmpty { "-" }
        private fun dec(s: String) = if (s == "-") "" else URLDecoder.decode(s, "UTF-8")
        private fun ids(set: Set<Int>) = set.joinToString(",").ifEmpty { "-" }
        private fun ids(s: String) = if (s == "-") emptySet() else s.split(',').map { it.toInt() }.toSet()

        /**
         * Reads a saved session, opening its sources from [store]. A source that's gone becomes
         * silence of the same length, so timings stay right. A recording that was under way is
         * recovered as far as it got, as a new step. Null if there's no usable session.
         */
        fun load(file: File, store: Store): Session? {
            if (!file.exists()) return null
            return runCatching { parse(file.readLines(), store) }.getOrNull()
        }

        /** Reads version 2, and version 1 (one document per state, from before tracks). */
        private fun parse(lines: List<String>, store: Store): Session? {
            val version = when (lines.firstOrNull()) {
                "resample-session 1" -> 1
                "resample-session 2" -> 2
                else -> return null
            }
            var index = 0
            var listening = Listening.ALL
            val states = ArrayList<State>()
            val clipboard = ArrayList<Document>()
            var recording: PendingRecording? = null
            /** Indexes of states with audio missing. A state's tracks and pieces come after its line. */
            val broken = HashSet<Int>()

            // The thing pieces are being collected for, and the state tracks are being collected for.
            var pieces = ArrayList<Piece>()
            var finishPieces: (() -> Unit)? = null
            var tracks = ArrayList<Track>()
            var finishState: (() -> Unit)? = null
            fun closePieces() {
                finishPieces?.invoke()
                finishPieces = null
                pieces = ArrayList()
            }
            fun closeState() {
                closePieces()
                finishState?.invoke()
                finishState = null
                tracks = ArrayList()
            }
            fun track(id: Int, rate: Int, channels: Int, gain: Double, pan: Double, name: String?) {
                closePieces()
                val mine = pieces
                val into = tracks
                finishPieces = { into += Track(id, Document(rate, channels, mine), name, gain, pan) }
            }

            for (line in lines.drop(1)) {
                val f = line.split(' ')
                when (f[0]) {
                    "index" -> index = f[1].toInt()
                    "listen" -> listening = Listening(ids(f[1]), ids(f[2]))
                    "state" -> {
                        closeState()
                        val selStart = f[4].toLong()
                        val selEnd = f[5].toLong()
                        val mine = tracks
                        finishState = {
                            val project = Project(mine.toList())
                            val sel = if (selStart >= 0) Selection.between(selStart, selEnd.coerceAtMost(project.frames)) else null
                            val last = project.tracks.size - 1
                            val first = if (version == 1) 0 else f.getOrNull(6)?.toInt()?.coerceIn(0, last) ?: 0
                            val lanes = first..(if (version == 1) 0 else f.getOrNull(7)?.toInt()?.coerceIn(first, last) ?: first)
                            states += State(dec(f[1]), project, dec(f[2]).ifEmpty { null }, f[3].toLong().coerceIn(0, project.frames), sel, lanes)
                        }
                        // Version 1: the state's document follows directly, as its one track.
                        if (version == 1) track(0, f[6].toInt(), f[7].toInt(), 1.0, 0.0, null)
                    }
                    "track" -> track(f[1].toInt(), f[2].toInt(), f[3].toInt(), f[4].toDouble(), f[5].toDouble(), dec(f[6]).ifEmpty { null })
                    "clipboard" -> {
                        closeState()
                        val mine = pieces
                        finishPieces = { clipboard += Document(f[1].toInt(), f[2].toInt(), mine) }
                    }
                    "piece" -> {
                        val start = f[2].toLong()
                        val frames = f[3].toLong()
                        val source = if (f[1] == "-") null else store.get(f[1])
                        val channel = f.getOrNull(4)?.toInt() ?: Piece.ALL
                        pieces += if (source != null && start + frames <= source.frames && channel < source.channels) {
                            Piece(source, start, frames, channel)
                        } else {
                            if (f[1] != "-") broken += states.size
                            Piece.silence(frames)
                        }
                    }
                    "recording" -> recording = PendingRecording(f[1], f[2].toLong(), f[3].toLong(), f.getOrNull(4)?.toInt() ?: 0)
                }
            }
            closeState()
            if (states.isEmpty()) return null
            // Steps whose audio the system cleared from the cache are dropped, and with them every
            // step before (undoing past a gap would jump). The current step stays: its audio is kept.
            val at = index.coerceIn(states.indices)
            val lost = broken.filter { it != at }
            val from = (lost.filter { it < at }.maxOrNull() ?: -1) + 1
            val to = lost.filter { it > at }.minOrNull() ?: states.size
            var history = History(states.subList(from, to).toList(), at - from)
            recording?.let { r ->
                val source = store.get(r.id)
                val cur = history.current
                val i = cur.project.tracks.indexOfFirst { it.id == r.track }.coerceAtLeast(0)
                val doc = cur.project.tracks[i].document
                if (source != null && source.frames > 0 && source.channels == doc.channels && source.sampleRate == doc.sampleRate) {
                    val project = cur.project.replace(i, doc.replace(r.a, r.b, listOf(Piece(source, 0, source.frames))))
                    history = history.push(State(RECOVERED, project, cur.name, r.a, Selection.between(r.a, r.a + source.frames), i..i))
                }
            }
            return Session(history, clipboard, listening = listening)
        }
    }
}
