package net.bitplane.android.resample.audio

import kotlin.math.min

/**
 * A track: a document, and how it's heard in the mix. Immutable like documents, so the undo
 * history can hold whole track lists. [id] stays the same through edits, renames and reordering.
 * [pan] runs from -1 (left) to 1 (right); see [mixOf].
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
    fun replace(index: Int, doc: Document) = with(index, tracks[index].copy(document = doc))

    /** This with track [index] replaced by [track]. */
    fun with(index: Int, track: Track) = Project(tracks.toMutableList().also { it[index] = track })

    /** The mix's channels; see [mixChannels]. It doesn't depend on what's muted, so muting doesn't change it. */
    val mixChannels: Int get() = mixChannels(tracks.map { it.document.channels to it.pan })

    /**
     * What's heard: each track [listening] hears, at its gain and pan, summed (see [mixOf]).
     * [listening] is asked as it plays, so muting and soloing are heard straight away.
     */
    fun mix(listening: () -> Listening = { Listening.ALL }): Samples =
        mixOf(tracks.map { t -> Part(t.document, t.gain, t.pan) { listening().hears(t) } }, frames)

    companion object {
        fun of(doc: Document, name: String? = null) = Project(listOf(Track(0, doc, name)))
    }
}

/** Something to mix: [samples] at [gain] and [pan], when [heard]. */
class Part(val samples: Samples, val gain: Double = 1.0, val pan: Double = 0.0, val heard: () -> Boolean = { true })

/**
 * The channels a mix of things with these (channels, pan) has: mono if they're all mono and
 * centred, as many as they have if they all have the same number (more than two) and are centred,
 * else stereo.
 */
fun mixChannels(parts: List<Pair<Int, Double>>): Int {
    val centred = parts.all { it.second == 0.0 }
    val n = parts.firstOrNull()?.first ?: 1
    return when {
        centred && parts.all { it.first == 1 } -> 1
        centred && n > 2 && parts.all { it.first == n } -> n
        else -> 2
    }
}

/**
 * [parts] summed, [frames] long. Pan is a balance: the centre is full level on both sides, and
 * moving one way turns the other side down, so one part plays as it is and a stereo pair split
 * into two mono parts panned hard left and right adds back up to the original. One part at full
 * level, centred and heard is itself.
 */
fun mixOf(parts: List<Part>, frames: Long = parts.maxOfOrNull { it.samples.frames } ?: 0L): Samples {
    val only = parts.singleOrNull()
    if (only != null && only.gain == 1.0 && only.pan == 0.0 && only.heard() && only.samples.frames == frames) return only.samples
    return Mix(parts, mixChannels(parts.map { it.samples.channels to it.pan }), frames)
}

/**
 * Parts summed to [channels] channels, [frames] long. Reads keep a scratch buffer, so one reader
 * at a time, as with effects' outputs.
 */
private class Mix(private val parts: List<Part>, override val channels: Int, override val frames: Long) : Samples, Wraps {
    private var scratch = FloatArray(0)
    override val inputs get() = parts.map { it.samples }

    override fun read(start: Long, count: Int, out: FloatArray, offset: Int) {
        out.fill(0f, offset, offset + count * channels)
        for (part in parts) {
            if (!part.heard()) continue
            val input = part.samples
            val tc = input.channels
            if (scratch.size < count * tc) scratch = FloatArray(count * tc)
            input.read(start, count, scratch)
            val gain = part.gain.toFloat()
            if (channels != 2) {
                // Every part has this many channels and is centred.
                for (i in 0 until count * tc) out[offset + i] += scratch[i] * gain
                continue
            }
            val left = gain * min(1.0, 1 - part.pan).toFloat()
            val right = gain * min(1.0, 1 + part.pan).toFloat()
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

/** Mono [left] and [right] as one stereo, as long as the longer. One reader at a time. */
class Interleaved(private val left: Samples, private val right: Samples) : Samples, Wraps {
    override val channels = 2
    override val inputs get() = listOf(left, right)
    override val frames = maxOf(left.frames, right.frames)
    private var l = FloatArray(0)
    private var r = FloatArray(0)

    override fun read(start: Long, count: Int, out: FloatArray, offset: Int) {
        if (l.size < count) {
            l = FloatArray(count)
            r = FloatArray(count)
        }
        left.read(start, count, l)
        right.read(start, count, r)
        for (f in 0 until count) {
            out[offset + 2 * f] = l[f]
            out[offset + 2 * f + 1] = r[f]
        }
    }
}
