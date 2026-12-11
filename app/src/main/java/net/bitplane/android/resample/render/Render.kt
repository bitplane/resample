package net.bitplane.android.resample.render

import net.bitplane.android.resample.audio.Samples
import net.bitplane.android.resample.audio.readClipped
import net.bitplane.android.resample.audio.readsAnywhere
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.UUID

/**
 * One output being rendered: an effect's on a track, the mix, a change of format. The only thing
 * that reads audio graphs: playback, preview, the ghost, Apply and export all read renders, so all
 * of them get the same handling of slowness whatever the effect, phone or length.
 *
 * Renders in chunks of [Policy.CHUNK] frames on threads of its own, in the order they're wanted:
 * a blocking read first, then from the player on, then what's on screen, then everything if
 * [whole]. Output that can be read from anywhere ([readsAnywhere]) is split across cores, each
 * worker with an output of its own from [make]; anything else is one stream from the start.
 *
 * Each chunk is marked with the settings' [version] it was made with. When the settings change, the
 * chunks are out of date: a fast render still plays them until they're redone, which is at once;
 * a slow one doesn't. Speed is measured as it goes and remembered in [speeds] under [key].
 *
 * @param keep keep everything rendered (preview, Apply), in storage under [spill] past
 *   [memoryLimit] bytes; otherwise only a window around what's being read (playback, export).
 * @param live the settings can change while it renders, so a fast render stays only
 *   [Policy.LEAD] ahead of playback, where changes are heard soonest.
 */
class Render(
    val key: String,
    val rate: Int,
    private val speeds: Speeds,
    private val keep: Boolean = true,
    private val live: Boolean = false,
    private val spill: File? = null,
    private val version: () -> Int = { 0 },
    private val memoryLimit: Long = Policy.MEMORY,
    private val make: () -> Samples,
) : Samples, AutoCloseable {
    private val first = make()
    override val channels = first.channels
    override val frames = first.frames

    /** Whether it can be read from anywhere, so rendered in parallel. */
    val anywhere = readsAnywhere(first)
    private val workers = if (anywhere) Policy.workers else 1

    private val count = ((frames + Policy.CHUNK - 1) / Policy.CHUNK).toInt()
    private val lock = Object()
    private val data = arrayOfNulls<FloatArray>(count)
    /** Chunks kept in [file] instead of memory. */
    private val stored = BooleanArray(count)
    private val tags = IntArray(count) { MISSING }
    private val taken = BooleanArray(count)
    private var memory = 0L
    private var file: FileChannel? = null
    private var fileName: File? = null
    private var threads: List<Thread>? = null
    @Volatile private var closed = false

    // What's wanted. Positions are frames; -1 is none.
    private var playAt = -1L
    private var playTo = 0L
    private var playLoop: Long? = null
    private var playPass = 0
    private var readAt = -1L
    private var urgent = -1
    private var viewFrom = 0L
    private var viewTo = 0L

    /** Render everything, not just what's wanted: for Apply, and slow previews. */
    @Volatile var whole = false
        set(v) = synchronized(lock) {
            field = v
            kick()
        }

    // The stream, for output that has to be read from the start.
    private var stream: Samples? = first
    private var streamChunk = 0
    private var streamPass = 0
    private var streamVersion = version()
    private var streamClean = true

    // Speed, one core's, as a multiple of real time.
    private val known = speeds.get(key)
    private var perCore = known ?: Policy.UNKNOWN
    private var measured = false

    /** Bumped whenever a chunk is made, for things that redraw from it. */
    @Volatile var revision = 0
        private set

    /** How fast it renders, as a multiple of real time, with all its workers: measured, remembered, or guessed. */
    val speed: Double get() = synchronized(lock) { perCore * workers }

    /** Whether its speed has been measured or remembered, rather than guessed. */
    val speedKnown: Boolean get() = synchronized(lock) { measured || known != null }

    val fast: Boolean get() = Policy.fast(speed)

    /** Whether every chunk is made, and up to date. */
    val complete: Boolean get() = synchronized(lock) { (0 until count).all { fresh(it) } }

    /** How much is made and up to date, 0 to 1. */
    val done: Float get() = synchronized(lock) { if (count == 0) 1f else (0 until count).count { fresh(it) }.toFloat() / count }

    /** Seconds left to make everything, at the speed so far. */
    fun secondsLeft(): Double = synchronized(lock) {
        val left = (0 until count).count { !fresh(it) }.toLong() * Policy.CHUNK
        Policy.seconds(minOf(left, frames), rate, perCore * workers)
    }

    // Playback

    /**
     * Player [by] is reading from [at], playing to [to], and going back to [loopFrom] there if it's
     * not null. A new player takes over from the last.
     */
    fun follow(at: Long, to: Long, loopFrom: Long?, by: Any) = synchronized(lock) {
        if (follower !== by) {
            follower = by
            playAt = -1
        }
        if (playAt >= 0 && at < playAt) playPass++
        // Starting on something out of date: the stream starts again rather than carry on past it.
        if (playAt < 0 && !anywhere && at < frames && !fresh(chunkOf(at))) playPass = streamPass + 1
        playAt = at
        playTo = to
        playLoop = loopFrom
        lock.notifyAll()
        kick()
    }

    /** Player [by] has stopped. */
    fun unfollow(by: Any) = synchronized(lock) {
        if (follower !== by) return
        follower = null
        playAt = -1
    }

    private var follower: Any? = null

    /** Whether [n] frames from [at] can be played now. */
    fun ready(at: Long, n: Int): Boolean = synchronized(lock) {
        var k = chunkOf(maxOf(0, at))
        val end = minOf(at + n, frames)
        while (k < count && k.toLong() * Policy.CHUNK < end) {
            if (!usable(k)) return false
            k++
        }
        true
    }

    /** Frames that can be played from [at] on, up to [to], without waiting. */
    fun ahead(at: Long, to: Long): Long = synchronized(lock) {
        val end = minOf(to, frames)
        var k = chunkOf(maxOf(0, at))
        while (k < count && k.toLong() * Policy.CHUNK < end && usable(k)) k++
        (minOf(k.toLong() * Policy.CHUNK, end) - at).coerceAtLeast(0)
    }

    /** Frames that should be ready before playing from [at] to [to], at the speed so far. */
    fun needed(at: Long, to: Long): Long = Policy.needed(minOf(to, frames) - at, speed)

    // The screen

    /** Frames [from, to) are on screen: made next, if it's quick enough. */
    fun show(from: Long, to: Long) = synchronized(lock) {
        viewFrom = from.coerceIn(0, frames)
        viewTo = to.coerceIn(viewFrom, frames)
        kick()
    }

    /**
     * Calls [visit] with each part of [from, to) that's made: its first frame, and the samples,
     * interleaved, from 0 for that many frames. Doesn't wait or ask for anything to be made.
     */
    fun peek(from: Long, to: Long, visit: (start: Long, buf: FloatArray, n: Int) -> Unit) {
        val buf = FloatArray(Policy.CHUNK * channels)
        var k = chunkOf(maxOf(0, from))
        val end = minOf(to, frames)
        while (k < count && k.toLong() * Policy.CHUNK < end) {
            val ok = synchronized(lock) { usable(k) && copyChunk(k, buf) }
            if (ok) visit(k.toLong() * Policy.CHUNK, buf, chunkFrames(k))
            k++
        }
    }

    // Reading

    /** Reads, waiting for whatever isn't made yet. Silence if it's closed while waiting. */
    override fun read(start: Long, count: Int, out: FloatArray, offset: Int) = read(start, count, out, offset, true)

    /**
     * The same samples, read without waiting, for the player: what's made, even if it's out of
     * date, and silence where nothing is. The player asks [ready] first, so that's rare.
     */
    val now: Samples = object : Samples {
        override val channels get() = this@Render.channels
        override val frames get() = this@Render.frames
        override fun read(start: Long, count: Int, out: FloatArray, offset: Int) = read(start, count, out, offset, false)
    }

    private fun read(start: Long, count: Int, out: FloatArray, offset: Int, wait: Boolean) =
        readClipped(start, count, out, offset) { from, n, at ->
            val buf = FloatArray(Policy.CHUNK * channels)
            var f = from
            var done = 0
            while (done < n) {
                val k = chunkOf(f)
                val within = (f - k.toLong() * Policy.CHUNK).toInt()
                val m = minOf(n - done, chunkFrames(k) - within)
                val ok = synchronized(lock) {
                    while (wait && !usable(k) && !closed) {
                        readAt = f
                        urgent = k
                        kick()
                        lock.wait(50)
                    }
                    if (urgent == k) urgent = -1
                    !closed && copyChunk(k, buf)
                }
                if (ok) buf.copyInto(out, at + done * channels, within * channels, (within + m) * channels)
                else out.fill(0f, at + done * channels, at + (done + m) * channels)
                done += m
                f += m
            }
        }

    /**
     * Takes what [other] has made, where it's the same output with the same settings: everything,
     * if it's complete, or else the chunks that are up to date if it can be read from anywhere.
     */
    fun adopt(other: Render) {
        if (other.frames != frames || other.channels != channels) return
        val buf = FloatArray(Policy.CHUNK * channels)
        val all = other.complete
        if (!all && !other.anywhere) return
        for (k in 0 until count) {
            val ok = synchronized(other.lock) { other.fresh(k) && other.copyChunk(k, buf) }
            if (ok) synchronized(lock) { put(k, buf, version()) }
        }
        synchronized(lock) { if (all) streamChunk = count }
    }

    /** Stops rendering, and lets go of memory and storage. */
    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            lock.notifyAll()
            file?.close()
            fileName?.delete()
            data.fill(null)
            if (measured) speeds.record(key, perCore)
        }
    }

    // Inside

    private fun chunkOf(frame: Long) = (frame / Policy.CHUNK).toInt()
    private fun chunkFrames(k: Int) = minOf(Policy.CHUNK.toLong(), frames - k.toLong() * Policy.CHUNK).toInt()
    private fun fresh(k: Int) = tags[k] != MISSING && tags[k] == version()

    /** Whether chunk [k] can be played: up to date, or made with older settings when fast enough to redo it at once. */
    private fun usable(k: Int) = tags[k] != MISSING && (tags[k] == version() || (live && Policy.fast(perCore * workers)))

    private fun copyChunk(k: Int, buf: FloatArray): Boolean {
        val d = data[k]
        val n = chunkFrames(k) * channels
        if (d != null) {
            d.copyInto(buf, 0, 0, n)
            return true
        }
        if (!stored[k]) return false
        val b = ByteBuffer.allocate(n * 4).order(ByteOrder.LITTLE_ENDIAN)
        var pos = k.toLong() * Policy.CHUNK * channels * 4
        while (b.hasRemaining()) {
            val r = file!!.read(b, pos)
            if (r <= 0) return false
            pos += r
        }
        b.flip()
        b.asFloatBuffer().get(buf, 0, n)
        return true
    }

    /** Keeps chunk [k] from [buf], made with settings [tag]. */
    private fun put(k: Int, buf: FloatArray, tag: Int) {
        if (closed) return
        val n = chunkFrames(k) * channels
        val bytes = n * 4L
        val inMemory = data[k] != null
        val dir = spill
        if (!inMemory && !stored[k] && keep && dir != null && memory + bytes > memoryLimit) {
            val ch = file ?: run {
                dir.mkdirs()
                val f = File(dir, "${UUID.randomUUID()}.f32")
                fileName = f
                RandomAccessFile(f, "rw").channel.also { file = it }
            }
            val b = ByteBuffer.allocate(n * 4).order(ByteOrder.LITTLE_ENDIAN)
            b.asFloatBuffer().put(buf, 0, n)
            var pos = k.toLong() * Policy.CHUNK * channels * 4
            while (b.hasRemaining()) pos += ch.write(b, pos)
            stored[k] = true
        } else if (stored[k]) {
            val b = ByteBuffer.allocate(n * 4).order(ByteOrder.LITTLE_ENDIAN)
            b.asFloatBuffer().put(buf, 0, n)
            var pos = k.toLong() * Policy.CHUNK * channels * 4
            while (b.hasRemaining()) pos += file!!.write(b, pos)
        } else {
            val d = data[k] ?: FloatArray(n).also {
                data[k] = it
                memory += bytes
            }
            buf.copyInto(d, 0, 0, n)
        }
        tags[k] = tag
        revision++
        if (!keep) forgetBehind()
    }

    /** Without [keep], lets go of what's been read and played. */
    private fun forgetBehind() {
        val positions = listOf(playAt, readAt).filter { it >= 0 }
        if (positions.isEmpty()) return
        val behind = chunkOf(positions.min()) - 1
        for (k in 0 until behind) if (data[k] != null) {
            memory -= data[k]!!.size * 4L
            data[k] = null
            tags[k] = MISSING
        }
    }

    private fun measure(n: Int, nanos: Long) {
        if (nanos <= 0) return
        val s = n.toDouble() / rate / (nanos / 1e9)
        perCore = if (measured) perCore * 0.8 + s * 0.2 else if (known != null) (known + s) / 2 else s
        measured = true
    }

    /** Starts the workers, if they're not going, and wakes them. Under [lock]. */
    private fun kick() {
        if (closed || count == 0) return
        if (threads == null) {
            threads = List(workers) { i ->
                Thread({ if (anywhere) pieces(i) else streaming() }, "Render $key").apply {
                    isDaemon = true
                    start()
                }
            }
        }
        lock.notifyAll()
    }

    /** Whether playback is being followed closely: fast, with settings that can change. */
    private fun following() = playAt >= 0 && live && Policy.fast(perCore * workers)

    /** How far ahead of the player to go, in frames. */
    private fun reach(): Long = when {
        following() -> (Policy.LEAD * rate).toLong()
        keep -> frames
        else -> Policy.WINDOW.toLong() * Policy.CHUNK
    }

    /**
     * The chunks wanted, best first, as far as each want reaches: the blocking read, the player
     * on from where it is (around its loop), what's being read, the screen if it's quick enough,
     * and then everything.
     */
    private fun wanted(): Sequence<Int> = sequence {
        if (urgent >= 0) yield(urgent)
        if (playAt >= 0) {
            val reach = reach()
            val start = chunkOf(playAt)
            val end = minOf(frames, playTo, playAt + reach)
            var k = start
            while (k < count && k.toLong() * Policy.CHUNK < end) yield(k++)
            // Round the loop, for what's left of the reach.
            val loop = playLoop
            val over = playAt + reach - minOf(frames, playTo)
            if (loop != null && over > 0) {
                k = chunkOf(loop)
                val stop = minOf(start, chunkOf(loop + over) + 1)
                while (k < stop) yield(k++)
            }
        }
        if (readAt >= 0) {
            var k = chunkOf(readAt)
            val end = if (keep) count else minOf(count, k + Policy.WINDOW)
            while (k < end) yield(k++)
        }
        if (viewTo > viewFrom && viewQuick()) {
            var k = chunkOf(if (anywhere) viewFrom else 0)
            while (k < count && k.toLong() * Policy.CHUNK < viewTo) yield(k++)
        }
        if (whole && keep) for (k in 0 until count) yield(k)
    }

    /** Whether making what's on screen would take no more than [Policy.GHOST_SECONDS]. */
    private fun viewQuick(): Boolean {
        val from = if (anywhere) viewFrom else 0L
        var missing = 0L
        var k = chunkOf(from)
        while (k < count && k.toLong() * Policy.CHUNK < viewTo) {
            if (!fresh(k)) missing += chunkFrames(k)
            k++
        }
        return Policy.seconds(missing, rate, perCore * workers) <= Policy.GHOST_SECONDS
    }

    /** A worker for output that can be read from anywhere: makes whichever chunk is wanted most. */
    private fun pieces(i: Int) {
        var out: Samples? = if (i == 0) first else null
        var buf = FloatArray(0)
        while (true) {
            val k = synchronized(lock) {
                var k = next()
                while (k < 0 && !closed) {
                    lock.wait()
                    k = next()
                }
                if (closed) return
                taken[k] = true
                k
            }
            val o = out ?: make().also { out = it }
            val n = chunkFrames(k)
            if (buf.size < n * channels) buf = FloatArray(Policy.CHUNK * channels)
            val v = version()
            val t0 = System.nanoTime()
            try {
                o.read(k.toLong() * Policy.CHUNK, n, buf)
            } finally {
                synchronized(lock) { taken[k] = false }
            }
            val took = System.nanoTime() - t0
            synchronized(lock) {
                measure(n, took)
                put(k, buf, if (version() == v) v else DIRTY)
                lock.notifyAll()
            }
        }
    }

    private fun next(): Int {
        for (k in wanted()) if (!fresh(k) && !taken[k]) return k
        return -1
    }

    /**
     * The worker for output read from the start: one stream, run on to where it's wanted, and
     * started again when what's wanted is behind it. Following playback, it keeps a little ahead of
     * the player, around and around the loop, so changes are heard as soon as it can.
     */
    private fun streaming() {
        var buf = FloatArray(Policy.CHUNK * channels)
        while (true) {
            val restart: Boolean
            val k: Int
            synchronized(lock) {
                var plan = plan()
                while (plan == IDLE && !closed) {
                    lock.wait()
                    plan = plan()
                }
                if (closed) return
                restart = plan == RESTART
                if (restart) {
                    streamChunk = 0
                    streamPass = playPass
                    streamVersion = version()
                    streamClean = true
                    stream = null
                }
                k = streamChunk
            }
            val s = stream ?: make().also { stream = it }
            val n = chunkFrames(k)
            val t0 = System.nanoTime()
            s.read(k.toLong() * Policy.CHUNK, n, buf)
            val took = System.nanoTime() - t0
            synchronized(lock) {
                measure(n, took)
                if (version() != streamVersion) streamClean = false
                put(k, buf, if (streamClean) streamVersion else DIRTY)
                streamChunk = k + 1
                lock.notifyAll()
            }
        }
    }

    /** What the stream should do next: [IDLE], [RESTART], or carry on ([NEXT]). */
    private fun plan(): Int {
        if (following()) {
            if (streamPass < playPass) return RESTART
            val target = minOf(frames, playTo, playAt + reach())
            return if (streamChunk < count && streamChunk.toLong() * Policy.CHUNK < target) NEXT else IDLE
        }
        val k = wanted().firstOrNull { !fresh(it) } ?: return IDLE
        return if (k < streamChunk) RESTART else NEXT
    }

    private companion object {
        const val MISSING = Int.MIN_VALUE
        /** Made while the settings changed: never up to date. */
        const val DIRTY = Int.MIN_VALUE + 1
        const val IDLE = 0
        const val NEXT = 1
        const val RESTART = 2
    }
}
