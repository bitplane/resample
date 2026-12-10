package net.bitplane.android.resample.audio

import kotlin.math.min

/**
 * A track: a document, and how it's heard in the mix. Immutable like documents, so the undo
 * history can hold whole track lists. [id] stays the same through edits, renames and reordering.
 * [pan] runs from -1 (left) to 1 (right); see [Project.mix].
 */
data class Track(
    val id: Int,
    val document: Document,
    val name: String? = null,
    val gain: Double = 1.0,
    val pan: Double = 0.0,
)

/**
 * Which tracks are being heard. Mute and solo are for listening, not edits: they aren't undo steps,
 * so they live beside the history rather than in it.
 */
data class Listening(val muted: Set<Int> = emptySet(), val soloed: Set<Int> = emptySet()) {
    fun hears(t: Track) = if (soloed.isNotEmpty()) t.id in soloed else t.id !in muted

    companion object {
        val ALL = Listening()
    }
}

/** Tracks on one timeline, at one sample rate. Its length is its longest track's. */
class Project(val tracks: List<Track>) {
    init {
        require(tracks.isNotEmpty()) { "A project has at least one track" }
        require(tracks.all { it.document.sampleRate == tracks[0].document.sampleRate }) { "Tracks at different rates" }
        require(tracks.map { it.id }.toSet().size == tracks.size) { "Tracks with the same id" }
    }

    val sampleRate get() = tracks[0].document.sampleRate
    val frames: Long = tracks.maxOf { it.document.frames }
    val sources get() = tracks.flatMap { it.document.sources }.toSet()
    val nextId get() = tracks.maxOf { it.id } + 1

    /** This with track [index]'s document replaced by [doc]. */
    fun replace(index: Int, doc: Document) = Project(tracks.toMutableList().also { it[index] = it[index].copy(document = doc) })

    /**
     * The mix's channels: mono if every track is mono and centred, as many as the tracks have if
     * they all have the same number (more than two) and are centred, else stereo. It doesn't
     * depend on what's muted, so muting doesn't change what's exported or played.
     */
    val mixChannels: Int
        get() {
            val centred = tracks.all { it.pan == 0.0 }
            val n = tracks[0].document.channels
            return when {
                centred && tracks.all { it.document.channels == 1 } -> 1
                centred && n > 2 && tracks.all { it.document.channels == n } -> n
                else -> 2
            }
        }

    /**
     * What's heard: each track [listening] hears, at its gain and pan, summed. Pan is a balance:
     * the centre is full level on both sides, and moving one way turns the other side down, so one
     * track plays as it is and a stereo pair split to two mono tracks panned hard left and right
     * adds back up to the original. A single track at full level, centred, is its own document.
     */
    fun mix(listening: Listening = Listening.ALL): Samples {
        val only = tracks.singleOrNull()
        if (only != null && only.gain == 1.0 && only.pan == 0.0 && listening.hears(only)) return only.document
        return Mix(tracks.filter { listening.hears(it) }, mixChannels, frames)
    }

    companion object {
        fun of(doc: Document, name: String? = null) = Project(listOf(Track(0, doc, name)))
    }
}

/**
 * Tracks summed to [channels] channels, [frames] long. Reads keep a scratch buffer, so one reader
 * at a time, as with effects' outputs.
 */
private class Mix(private val tracks: List<Track>, override val channels: Int, override val frames: Long) : Samples {
    private var scratch = FloatArray(0)

    override fun read(start: Long, count: Int, out: FloatArray, offset: Int) {
        out.fill(0f, offset, offset + count * channels)
        for (t in tracks) {
            val doc = t.document
            val tc = doc.channels
            if (scratch.size < count * tc) scratch = FloatArray(count * tc)
            doc.read(start, count, scratch)
            val gain = t.gain.toFloat()
            if (channels != 2) {
                // Every track has this many channels and is centred.
                for (i in 0 until count * tc) out[offset + i] += scratch[i] * gain
                continue
            }
            val left = gain * min(1.0, 1 - t.pan).toFloat()
            val right = gain * min(1.0, 1 + t.pan).toFloat()
            for (f in 0 until count) {
                val o = offset + f * 2
                if (tc == 1) {
                    val v = scratch[f]
                    out[o] += v * left
                    out[o + 1] += v * right
                } else {
                    // Stereo, or more channels folded alternately to the left and right.
                    for (c in 0 until tc) out[o + c % 2] += scratch[f * tc + c] * if (c % 2 == 0) left else right
                }
            }
        }
    }
}
