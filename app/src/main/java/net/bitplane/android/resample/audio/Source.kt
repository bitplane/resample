package net.bitplane.android.resample.audio

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.Properties
import java.util.UUID
import kotlin.math.roundToInt

/** How a source's samples are stored. */
enum class Encoding(val bytes: Int) {
    /** 16-bit integer: imports from 16-bit and lossy files, and most recordings. Half the space. */
    S16(2),

    /** 32-bit float: anything with more precision, and everything effects make. */
    F32(4),
}

/**
 * Audio stored in files that never change once written: `ID.pcm` (interleaved, little-endian),
 * `ID.info` (format) and `ID.peaks` (see [Peaks]). Imported, recorded and effect-rendered audio
 * all become sources, so documents can share them and undo never copies audio.
 *
 * A source being written (by a [Writer]) can be read while it grows, which is how a recording
 * shows as it happens. Once finished, it's memory-mapped.
 */
class Source private constructor(
    dir: File,
    val id: String,
    override val channels: Int,
    val sampleRate: Int,
    val encoding: Encoding,
    /**
     * Made by an effect, to replace audio that was there. Joins next to it stay hard: what carries on
     * past them is the unprocessed audio, and blending that in would undo some of the effect.
     */
    val effect: Boolean = false,
) : Samples {
    /** Where the files are: moved between kept and cache storage as the history changes. */
    @Volatile var dir = dir
        private set

    private val frameBytes = channels * encoding.bytes
    private val chunkFrames = CHUNK_BYTES / frameBytes

    @Volatile override var frames = 0L
        private set

    /** Mapped samples once finished; null while being written. */
    @Volatile private var chunks: List<ByteBuffer>? = null
    @Volatile private var finishedPeaks: Peaks? = null
    private var builder: Peaks.Builder? = null
    private var growing: FileChannel? = null

    val peaks: Peaks get() = finishedPeaks ?: builder!!.current
    val isFinished get() = chunks != null

    override fun read(start: Long, count: Int, out: FloatArray, offset: Int) =
        readClipped(start, count, out, offset) { from, n, at ->
            val mapped = chunks
            if (mapped != null) {
                var f = from
                var done = 0
                while (done < n) {
                    val within = (f % chunkFrames).toInt()
                    val m = minOf(n - done, chunkFrames - within)
                    // A duplicate per read, so the player and the UI can read at once.
                    val b = mapped[(f / chunkFrames).toInt()].duplicate().order(ByteOrder.LITTLE_ENDIAN)
                    b.position(within * frameBytes)
                    decode(b, out, at + done * channels, m * channels)
                    done += m
                    f += m
                }
            } else {
                val b = ByteBuffer.allocate(n * frameBytes).order(ByteOrder.LITTLE_ENDIAN)
                val ch = growing!!
                var pos = from * frameBytes
                while (b.hasRemaining()) {
                    val r = ch.read(b, pos)
                    if (r <= 0) break
                    pos += r
                }
                b.flip()
                decode(b, out, at, n * channels)
            }
        }

    private fun decode(b: ByteBuffer, out: FloatArray, at: Int, samples: Int) {
        when (encoding) {
            Encoding.F32 -> b.asFloatBuffer().get(out, at, samples)
            Encoding.S16 -> {
                val s = b.asShortBuffer()
                for (i in 0 until samples) out[at + i] = s.get(i) / 32768f
            }
        }
    }

    private fun map() {
        RandomAccessFile(pcm(dir, id), "r").use { raf ->
            val ch = raf.channel
            chunks = (0 until frames step chunkFrames.toLong()).map { first ->
                val n = minOf(frames - first, chunkFrames.toLong())
                ch.map(FileChannel.MapMode.READ_ONLY, first * frameBytes, n * frameBytes)
            }
        }
    }

    /** All the files this source uses. */
    fun files() = listOf(pcm(dir, id), info(dir, id), peaksFile(dir, id))

    /**
     * Moves the files to [target]. A rename, so it's instant, and mappings already made carry on
     * working. The info file goes last: whichever directory has it is where the source is.
     */
    internal fun moveTo(target: File) {
        if (target == dir) return
        for (f in listOf(pcm(dir, id), peaksFile(dir, id), info(dir, id))) {
            if (f.exists()) f.renameTo(File(target, f.name))
        }
        dir = target
    }

    override fun toString() = "Source($id, $channels ch, $sampleRate Hz, $encoding, $frames frames)"

    /**
     * Writes a new source. [source] can be read from the start, and grows with each [write]; peaks
     * are built as it goes. Writes go straight to the file, so a crash loses little: [Store]
     * recovers sources that were never finished.
     */
    class Writer internal constructor(dir: File, channels: Int, sampleRate: Int, encoding: Encoding, effect: Boolean = false) : Closeable {
        val source = Source(dir, UUID.randomUUID().toString(), channels, sampleRate, encoding, effect)
        private val out: FileChannel
        private var bytes = ByteBuffer.allocate(0)
        private var stored = FloatArray(0)
        private var finished = false

        init {
            require(channels > 0 && sampleRate > 0) { "$channels channels at $sampleRate Hz" }
            writeInfo(dir, source)
            out = RandomAccessFile(pcm(dir, source.id), "rw").channel.also { it.truncate(0) }
            source.growing = RandomAccessFile(pcm(dir, source.id), "r").channel
            source.builder = Peaks.Builder(source)
        }

        /** Appends [count] interleaved frames from [data]. */
        fun write(data: FloatArray, count: Int) {
            val s = source
            val n = count * s.channels
            if (bytes.capacity() < n * s.encoding.bytes) {
                bytes = ByteBuffer.allocate(n * s.encoding.bytes).order(ByteOrder.LITTLE_ENDIAN)
                stored = FloatArray(n)
            }
            bytes.clear()
            when (s.encoding) {
                Encoding.F32 -> {
                    bytes.asFloatBuffer().put(data, 0, n)
                    data.copyInto(stored, 0, 0, n)
                }
                Encoding.S16 -> {
                    val sb = bytes.asShortBuffer()
                    for (i in 0 until n) {
                        val q = (data[i] * 32768f).roundToInt().coerceIn(-32768, 32767)
                        sb.put(q.toShort())
                        // Peaks are of what's stored, not what was given.
                        stored[i] = q / 32768f
                    }
                }
            }
            bytes.limit(n * s.encoding.bytes)
            while (bytes.hasRemaining()) out.write(bytes)
            s.frames += count
            s.builder!!.add(stored, count)
        }

        /** Pushes what's been written to storage, for recordings. */
        fun sync() = out.force(false)

        /** Finishes writing and maps the result. Returns the same [source]. */
        fun finish(): Source {
            val s = source
            out.close()
            s.finishedPeaks = s.builder!!.finish(peaksFile(s.dir, s.id))
            s.map()
            // The growing-file channel stays open: a reader may be part way through it.
            finished = true
            return s
        }

        /** Gives up: closes and deletes the files. Does nothing after [finish]. */
        override fun close() {
            if (finished) return
            out.close()
            source.growing?.close()
            source.files().forEach { it.delete() }
            finished = true
        }
    }

    companion object {
        /** Bytes per mapping: a mapping can't pass 2 GB. */
        private const val CHUNK_BYTES = 1 shl 30

        private fun pcm(dir: File, id: String) = File(dir, "$id.pcm")
        private fun info(dir: File, id: String) = File(dir, "$id.info")
        private fun peaksFile(dir: File, id: String) = File(dir, "$id.peaks")

        private fun writeInfo(dir: File, s: Source) {
            val p = Properties()
            p["channels"] = s.channels.toString()
            p["rate"] = s.sampleRate.toString()
            p["encoding"] = s.encoding.name
            if (s.effect) p["effect"] = "true"
            info(dir, s.id).outputStream().use { p.store(it, null) }
        }

        /**
         * Opens source [id] in [dir]. If it was never finished (a recording cut off by a crash),
         * keeps every whole frame there is and builds its peaks.
         */
        internal fun open(dir: File, id: String): Source {
            val p = Properties()
            info(dir, id).inputStream().use { p.load(it) }
            val s = Source(
                dir, id, p.getProperty("channels").toInt(), p.getProperty("rate").toInt(),
                Encoding.valueOf(p.getProperty("encoding")), p.getProperty("effect") == "true",
            )
            s.frames = pcm(dir, id).length() / s.frameBytes
            s.map()
            val peaks = peaksFile(dir, id)
            s.finishedPeaks = runCatching { Peaks.read(peaks, s).takeIf { it.frames == s.frames } }.getOrNull()
                ?: Peaks.write(s, peaks)
            return s
        }

        internal fun isSource(file: File) = file.name.endsWith(".info")
        internal fun idOf(file: File) = file.name.substringBeforeLast('.')
    }
}

/**
 * The sources, in two places. [data] holds what the current document and the clipboard use: the
 * user's work, which the system must never delete. [cache] holds what only the undo history uses,
 * which the system may clear when storage runs low; steps that lose their audio are dropped when
 * the session loads. Sources move between the two (a rename) as edits and undos change what's
 * current. Opens each source at most once, and deletes the ones nothing uses.
 *
 * New sources are pinned until [unpin]ned, so a save that started before a source was put in the
 * history can't delete it.
 */
class Store(val data: File, val cache: File = File(data, "history")) {
    private val open = HashMap<String, Source>()
    private val pinned = HashSet<String>()

    init {
        data.mkdirs()
        cache.mkdirs()
    }

    fun writer(channels: Int, sampleRate: Int, encoding: Encoding, effect: Boolean = false) = synchronized(open) {
        Source.Writer(data, channels, sampleRate, encoding, effect).also {
            open[it.source.id] = it.source
            pinned += it.source.id
        }
    }

    /** Lets [id] be deleted once nothing refers to it. */
    fun unpin(id: String) = synchronized(open) { pinned -= id }

    /** Source [id], or null if it's gone or broken. */
    fun get(id: String): Source? = synchronized(open) {
        open[id] ?: run {
            val dir = listOf(data, cache).firstOrNull { File(it, "$id.info").exists() } ?: return null
            // A move cut off by a crash leaves files on both sides: bring them together.
            val other = if (dir == data) cache else data
            for (ext in listOf("pcm", "peaks")) {
                val stray = File(other, "$id.$ext")
                if (stray.exists() && !File(dir, "$id.$ext").exists()) stray.renameTo(File(dir, stray.name))
            }
            runCatching { Source.open(dir, id) }.getOrNull()?.also { open[id] = it }
        }
    }

    /**
     * Puts [current] sources in kept storage and the rest of [history] in the cache, and deletes
     * everything else that isn't pinned: including whatever an abandoned redo branch used.
     */
    fun arrange(current: Set<String>, history: Set<String>) = synchronized(open) {
        val keep = current + history + pinned
        open.keys.retainAll(keep)
        for ((id, source) in open) {
            when {
                id in current || id in pinned -> source.moveTo(data)
                else -> source.moveTo(cache)
            }
        }
        for (dir in listOf(data, cache)) dir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.contains('.') && Source.idOf(f) !in keep && !f.name.startsWith("session")) f.delete()
        }
    }

    /** Deletes every source not in [keep] or pinned. Everything kept goes in kept storage. */
    fun keepOnly(keep: Set<String>) = arrange(keep, emptySet())
}
