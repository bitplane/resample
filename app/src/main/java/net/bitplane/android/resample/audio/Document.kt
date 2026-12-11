package net.bitplane.android.resample.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max

/**
 * [frames] frames of [source] from [start], or of silence if [source] is null. All its channels, or
 * just [channel] if that's 0 or more: how a stereo track split in two reads its sources.
 */
data class Piece(val source: Source?, val start: Long, val frames: Long, val channel: Int = ALL) {
    init {
        require(start >= 0 && frames >= 0 && (source == null || start + frames <= source.frames)) { "$this" }
        require(channel == ALL || (source != null && channel < source.channels)) { "$this" }
    }

    /** How many channels it gives. */
    val channels get() = if (channel != ALL) 1 else source?.channels ?: 0

    /** Frames [from, to) of this piece, counted from its start. */
    fun part(from: Long, to: Long) = Piece(source, if (source == null) 0 else start + from, to - from, channel)

    /** This and [next] as one piece, if they're contiguous parts of the same thing. */
    fun join(next: Piece): Piece? = when {
        source == null && next.source == null -> Piece(null, 0, frames + next.frames)
        source != null && source === next.source && channel == next.channel && start + frames == next.start ->
            Piece(source, start, frames + next.frames, channel)
        else -> null
    }

    /**
     * Reads [count] of its frames, from [offset] on, into [out] at [at]: [channels] wide, or [width]
     * wide of silence for a gap. [offset] may run off either end, into the rest of its source.
     */
    fun read(offset: Long, count: Int, out: FloatArray, at: Int, width: Int) {
        val s = source
        if (s == null) {
            out.fill(0f, at, at + count * width)
            return
        }
        if (channel == ALL) {
            s.read(start + offset, count, out, at)
            return
        }
        val sc = s.channels
        val buf = scratch.get()!!.let { if (it.size >= count * sc) it else FloatArray(count * sc).also(scratch::set) }
        s.read(start + offset, count, buf, 0)
        for (f in 0 until count) out[at + f] = buf[f * sc + channel]
    }

    companion object {
        /** [channel] for a piece that reads all of its source's channels. */
        const val ALL = -1

        fun silence(frames: Long) = Piece(null, 0, frames)

        private val scratch = ThreadLocal.withInitial { FloatArray(0) }
    }
}

/**
 * What's being edited: pieces of sources, played one after another. Edits make a new document
 * rather than change this one, so the undo history is just a list of documents, and cutting or
 * pasting only rearranges pieces however long the audio is.
 */
class Document(val sampleRate: Int, override val channels: Int, pieces: List<Piece>) : Samples, RandomAccess {
    /** The pieces, with empty ones dropped and neighbours that join up joined. */
    val pieces: List<Piece> = buildList {
        for (p in pieces) {
            if (p.frames == 0L) continue
            val joined = lastOrNull()?.join(p)
            if (joined != null) set(size - 1, joined) else add(p)
        }
    }

    /** Where each piece starts in the document. */
    private val starts = LongArray(this.pieces.size + 1).also {
        for (i in this.pieces.indices) it[i + 1] = it[i] + this.pieces[i].frames
    }

    override val frames = starts[this.pieces.size]

    init {
        for (p in this.pieces) {
            val s = p.source ?: continue
            require(p.channels == channels && s.sampleRate == sampleRate) { "$p in a $channels ch $sampleRate Hz document" }
        }
    }

    /** The sources this document uses. */
    val sources get() = pieces.mapNotNull { it.source }.toSet()

    /** The index of the piece holding [frame], which must be in range. */
    private fun pieceAt(frame: Long): Int {
        var lo = 0
        var hi = pieces.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (starts[mid] <= frame) lo = mid else hi = mid - 1
        }
        return lo
    }

    override fun read(start: Long, count: Int, out: FloatArray, offset: Int) =
        readClipped(start, count, out, offset) { from, n, at ->
            var i = pieceAt(from)
            var f = from
            var done = 0
            while (done < n) {
                val p = pieces[i]
                val within = f - starts[i]
                val m = minOf((n - done).toLong(), p.frames - within).toInt()
                p.read(within, m, out, at + done * channels, channels)
                done += m
                f += m
                i++
            }
            crossfade(from, n, out, at)
        }

    /**
     * A blend where two pieces meet that weren't next to each other in the first place: over the
     * window, the audio before carries on past the join and fades out while the audio after fades
     * in, so there's no step to click. Nothing moves; the document's length and timings are the
     * same. Where a side has no audio beyond its piece (the start or end of a recording, say), that
     * side's carry-on is silence: a quick fade. Joins next to effect output stay hard.
     */
    private class Join(val at: Long, val a: Piece, val aStart: Long, val b: Piece, val bStart: Long, val half: Int)

    private val joins: List<Join> by lazy {
        // this.pieces: the merged list. Plain "pieces" here would be the constructor's, unmerged.
        val list = this.pieces
        val seconds = crossfadeSeconds
        if (seconds <= 0 || list.size < 2) return@lazy emptyList()
        val want = (seconds * sampleRate / 2).toLong()
        (1 until list.size).mapNotNull { i ->
            val a = list[i - 1]
            val b = list[i]
            if (a.source?.effect == true || b.source?.effect == true) return@mapNotNull null
            // No more than half of either piece, so windows from both ends never overlap.
            val half = minOf(want, a.frames / 2, b.frames / 2).toInt()
            if (half < 1) null else Join(starts[i], a, starts[i - 1], b, starts[i], half)
        }
    }

    private var fadeA = FloatArray(0)
    private var fadeB = FloatArray(0)

    private fun crossfade(from: Long, n: Int, out: FloatArray, at: Int) {
        if (joins.isEmpty()) return
        val to = from + n
        // The first join whose window reaches this read.
        var lo = 0
        var hi = joins.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (joins[mid].at + joins[mid].half <= from) lo = mid + 1 else hi = mid
        }
        synchronized(this) {
            var k = lo
            while (k < joins.size && joins[k].at - joins[k].half < to) {
                val j = joins[k++]
                val w0 = maxOf(from, j.at - j.half)
                val w1 = minOf(to, j.at + j.half)
                val len = (w1 - w0).toInt()
                if (len <= 0) continue
                if (fadeA.size < len * channels) {
                    fadeA = FloatArray(len * channels)
                    fadeB = FloatArray(len * channels)
                }
                extended(j.a, w0 - j.aStart, len, fadeA)
                extended(j.b, w0 - j.bStart, len, fadeB)
                val width = 2.0 * j.half
                for (f in 0 until len) {
                    val t = (w0 + f - (j.at - j.half) + 0.5) / width
                    val g = (0.5 - 0.5 * cos(PI * t)).toFloat()
                    val o = at + ((w0 - from + f) * channels).toInt()
                    for (c in 0 until channels) out[o + c] = fadeA[f * channels + c] * (1 - g) + fadeB[f * channels + c] * g
                }
            }
        }
    }

    /** [n] frames of [p] from [offset] (which may run off either end) into [out]: its source's audio, or silence. */
    private fun extended(p: Piece, offset: Long, n: Int, out: FloatArray) = p.read(offset, n, out, 0, channels)

    /** Widens [out] to cover frames [start, end) of [channel]. */
    fun minMax(channel: Int, start: Long, end: Long, out: MinMax) {
        val a = start.coerceAtLeast(0)
        val b = end.coerceAtMost(frames)
        if (a >= b) return
        var i = pieceAt(a)
        while (i < pieces.size && starts[i] < b) {
            val p = pieces[i]
            val from = max(a, starts[i]) - starts[i]
            val to = minOf(b, starts[i + 1]) - starts[i]
            if (p.source == null) out.add(0f)
            else p.source.peaks.minMax(if (p.channel == Piece.ALL) channel else p.channel, p.start + from, p.start + to, out)
            i++
        }
    }

    /**
     * Fills [out] with the min and max of [channel] for [count] columns of [perColumn] frames from
     * [start]: column i's min at 2i, max at 2i + 1. Columns with no audio get NaN.
     */
    fun columns(channel: Int, start: Double, perColumn: Double, count: Int, out: FloatArray, scratch: MinMax) {
        var a = floor(start).toLong()
        for (i in 0 until count) {
            val b = max(a + 1, floor(start + (i + 1) * perColumn).toLong())
            scratch.reset()
            minMax(channel, a, b, scratch)
            out[2 * i] = if (scratch.isEmpty) Float.NaN else scratch.min
            out[2 * i + 1] = if (scratch.isEmpty) Float.NaN else scratch.max
            a = b
        }
    }

    /** The pieces making up frames [a, b). */
    fun slice(a: Long, b: Long): List<Piece> {
        val from = a.coerceIn(0, frames)
        val to = b.coerceIn(from, frames)
        if (from == to) return emptyList()
        val out = ArrayList<Piece>()
        var i = pieceAt(from)
        while (i < pieces.size && starts[i] < to) {
            out += pieces[i].part(max(from, starts[i]) - starts[i], minOf(to, starts[i + 1]) - starts[i])
            i++
        }
        return out
    }

    /** This document with frames [a, b) replaced by [with]. */
    fun replace(a: Long, b: Long, with: List<Piece>) =
        Document(sampleRate, channels, slice(0, a) + with + slice(b, frames))

    fun delete(a: Long, b: Long) = replace(a, b, emptyList())
    fun insert(at: Long, with: List<Piece>) = replace(at, at, with)
    fun crop(a: Long, b: Long) = Document(sampleRate, channels, slice(a, b))

    /** This, lengthened with silence to at least [to] frames. */
    fun padded(to: Long) = if (frames >= to) this else Document(sampleRate, channels, pieces + Piece.silence(to - frames))

    /** The largest magnitude anywhere in the document. */
    val peak: Float by lazy {
        val m = MinMax()
        for (c in 0 until channels) minMax(c, 0, frames, m)
        if (m.isEmpty) 0f else max(-m.min, m.max)
    }

    /**
     * The stretch of sound, or of silence, around [frame]: what a double-tap selects. Sound can
     * have gaps shorter than [gap] frames in it. Silence is anything more than 36 dB below the
     * document's peak. Looks no further than [limit] frames either way.
     */
    fun stretchAround(frame: Long, gap: Long = sampleRate / 6L, limit: Long = sampleRate * 600L): LongRange {
        if (frames == 0L) return LongRange.EMPTY
        val window = WINDOW
        val threshold = max(peak * 0.0158f, 1e-4f)
        val m = MinMax()
        fun quiet(w: Long): Boolean {
            m.reset()
            for (c in 0 until channels) minMax(c, w * window, (w + 1) * window, m)
            return m.isEmpty || max(abs(m.min), abs(m.max)) < threshold
        }
        val lastWindow = (frames - 1) / window
        val here = frame.coerceIn(0, frames - 1) / window
        val span = limit / window
        val minRun = (gap + window - 1) / window
        val silent = quiet(here)

        // Walks from here in direction d; returns the last window that's still part of the stretch.
        fun walk(d: Long): Long {
            var w = here
            var run = 0L
            while (true) {
                val next = w + d * (run + 1)
                if (next < 0 || next > lastWindow || abs(next - here) > span) return w
                if (silent) {
                    if (!quiet(next)) return w
                    w = next
                } else if (quiet(next)) {
                    if (++run >= minRun) return w
                } else {
                    w = next
                    run = 0
                }
            }
        }
        val first = walk(-1)
        val last = walk(1)
        return first * window until minOf((last + 1) * window, frames)
    }

    companion object {
        /** How long a blend at a join is, in seconds; 0 for hard joins. Set from the settings. */
        @Volatile var crossfadeSeconds = 0.01

        /** Frames per step when looking for silence: a level-1 peaks bucket, about 20 ms. */
        private const val WINDOW = Peaks.BASE * Peaks.FANOUT.toLong()

        fun of(source: Source) = Document(source.sampleRate, source.channels, listOf(Piece(source, 0, source.frames)))
        fun empty(sampleRate: Int, channels: Int) = Document(sampleRate, channels, emptyList())
    }
}
