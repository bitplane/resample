package net.bitplane.android.resample.render

/**
 * What counts as slow, how far to render ahead, and when playback can start: decided here and
 * nowhere else, from speed measured on the phone, so every effect, phone and clip length behaves
 * the same way. Nothing here knows about particular effects.
 */
object Policy {
    /** Frames per chunk: the unit that's rendered, kept, and cancelled between. */
    const val CHUNK = 8192

    /**
     * At this multiple of real time or faster, a render is fast: it stays just ahead of playback, so
     * a slider's change is heard at once, and a change of settings is played over until it's redone.
     * Slower, it renders as far ahead as it can, and what's out of date isn't played.
     */
    const val FAST = 1.5

    /** How far ahead of playback a fast render of changing settings goes, in seconds. */
    const val LEAD = 0.25

    /** Seconds of work the faint preview on the waveform may cost when nothing's playing. */
    const val GHOST_SECONDS = 3.0

    /** Seconds of work above which an estimate is shown before it starts. */
    const val NOTEWORTHY = 2.0

    /** Allowance for speed varying while playing, on top of what's measured. */
    const val SAFETY = 1.25

    /** Bytes a render keeps in memory before keeping the rest in storage. */
    const val MEMORY = 32L shl 20

    /** How far ahead a render that doesn't keep what's played goes, in chunks. */
    const val WINDOW = 32

    /** Guessed speed before anything's measured: assumed fast, and corrected by the first chunk. */
    const val UNKNOWN = 10.0

    fun fast(speed: Double) = speed >= FAST

    /**
     * Frames that must be ready before playing [remaining] frames, at [speed] times real time:
     * enough that rendering the rest while it plays never runs dry. Ready frames plus what renders
     * while they play must cover the rest; with [SAFETY] on the speed and a chunk to spare.
     */
    fun needed(remaining: Long, speed: Double): Long = when {
        remaining <= 0 -> 0
        speed >= SAFETY -> minOf(remaining, CHUNK.toLong())
        speed <= 0 -> remaining
        else -> minOf(remaining, (remaining * (1 - speed / SAFETY)).toLong() + CHUNK)
    }

    /** Seconds to render [frames] at [rate], [speed] times real time. */
    fun seconds(frames: Long, rate: Int, speed: Double) = if (speed <= 0) Double.POSITIVE_INFINITY else frames / (speed * rate)

    /** How many workers a render that can be split gets: the cores, less one for playback and the screen. */
    val workers: Int get() = (Runtime.getRuntime().availableProcessors() - 1).coerceIn(1, 4)
}
