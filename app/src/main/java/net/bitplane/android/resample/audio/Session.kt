package net.bitplane.android.resample.audio

import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder

/** A recording under way: source [id] going in at frames [a, b) of the current document. */
data class PendingRecording(val id: String, val a: Long, val b: Long)

/**
 * Everything needed to carry on after the app is killed: the undo history, the clipboard, and any
 * recording that was under way. Saved as text next to the sources, written to a temporary file
 * and renamed so a crash mid-save leaves the last good one.
 */
class Session(
    val history: History,
    val clipboard: Document?,
    val recording: PendingRecording? = null,
) {
    /** Sources the current document, the clipboard and a recording under way need: the user's work. */
    val current get() = history.current.document.sources.map { it.id }.toSet() +
        (clipboard?.sources?.map { it.id } ?: emptySet()) + listOfNotNull(recording?.id)

    /** Every source the session needs, the undo history's included. */
    val sources get() = current + history.sources.map { it.id }

    fun save(file: File) {
        val text = buildString {
            appendLine("resample-session 1")
            appendLine("index ${history.index}")
            for (s in history.states) {
                val sel = s.selection
                line("state", enc(s.label), enc(s.name ?: ""), s.cursor, sel?.start ?: -1, sel?.end ?: -1, s.document.sampleRate, s.document.channels)
                pieces(s.document)
            }
            clipboard?.let {
                line("clipboard", it.sampleRate, it.channels)
                pieces(it)
            }
            recording?.let { line("recording", it.id, it.a, it.b) }
        }
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
    }

    private fun StringBuilder.pieces(doc: Document) {
        for (p in doc.pieces) line("piece", p.source?.id ?: "-", p.start, p.frames)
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

        /**
         * Reads a saved session, opening its sources from [store]. A source that's gone becomes
         * silence of the same length, so timings stay right. A recording that was under way is
         * recovered as far as it got, as a new step. Null if there's no usable session.
         */
        fun load(file: File, store: Store): Session? {
            if (!file.exists()) return null
            return runCatching { parse(file.readLines(), store) }.getOrNull()
        }

        private fun parse(lines: List<String>, store: Store): Session? {
            if (lines.firstOrNull() != "resample-session 1") return null
            var index = 0
            val states = ArrayList<State>()
            var clipboard: Document? = null
            var recording: PendingRecording? = null
            /** Indexes of states with audio missing. A state's pieces come after its line. */
            val broken = HashSet<Int>()

            // The thing pieces are being collected for.
            var pieces = ArrayList<Piece>()
            var finish: (() -> Unit)? = null
            fun close() {
                finish?.invoke()
                finish = null
                pieces = ArrayList()
            }

            for (line in lines.drop(1)) {
                val f = line.split(' ')
                when (f[0]) {
                    "index" -> index = f[1].toInt()
                    "state" -> {
                        close()
                        val (rate, channels) = f[6].toInt() to f[7].toInt()
                        val selStart = f[4].toLong()
                        val selEnd = f[5].toLong()
                        val mine = pieces
                        finish = {
                            val doc = Document(rate, channels, mine)
                            val sel = if (selStart >= 0) Selection.between(selStart, selEnd.coerceAtMost(doc.frames)) else null
                            states += State(dec(f[1]), doc, dec(f[2]).ifEmpty { null }, f[3].toLong().coerceIn(0, doc.frames), sel)
                        }
                    }
                    "clipboard" -> {
                        close()
                        val mine = pieces
                        finish = { clipboard = Document(f[1].toInt(), f[2].toInt(), mine) }
                    }
                    "piece" -> {
                        val start = f[2].toLong()
                        val frames = f[3].toLong()
                        val source = if (f[1] == "-") null else store.get(f[1])
                        pieces += if (source != null && start + frames <= source.frames) Piece(source, start, frames)
                        else {
                            if (f[1] != "-") broken += states.size
                            Piece.silence(frames)
                        }
                    }
                    "recording" -> recording = PendingRecording(f[1], f[2].toLong(), f[3].toLong())
                }
            }
            close()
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
                if (source != null && source.frames > 0 && source.channels == cur.document.channels &&
                    source.sampleRate == cur.document.sampleRate
                ) {
                    val doc = cur.document.replace(r.a, r.b, listOf(Piece(source, 0, source.frames)))
                    history = history.push(State(RECOVERED, doc, cur.name, r.a, Selection.between(r.a, r.a + source.frames)))
                }
            }
            return Session(history, clipboard)
        }
    }
}
