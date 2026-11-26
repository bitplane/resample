package net.bitplane.android.resample.audio

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.channels.FileChannel
import java.util.UUID

/**
 * Audio decoded to 32-bit float and written to a file, interleaved, in native byte order. Imported,
 * recorded and effect-rendered audio all become sources. A source never changes once written, so
 * documents can share it and undo never has to copy audio.
 */
class Source private constructor(
    val file: File,
    override val channels: Int,
    val sampleRate: Int,
    override val frames: Long,
    builder: Peaks.Builder,
) : Samples {
    private val chunkFrames = CHUNK_FLOATS / channels
    private val chunks: List<FloatBuffer> = RandomAccessFile(file, "r").use { raf ->
        val ch = raf.channel
        (0 until frames step chunkFrames.toLong()).map { first ->
            val n = minOf(frames - first, chunkFrames.toLong())
            ch.map(FileChannel.MapMode.READ_ONLY, first * channels * 4, n * channels * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer()
        }
    }

    val peaks = builder.build(this)

    override fun read(start: Long, count: Int, out: FloatArray, offset: Int) =
        readClipped(start, count, out, offset) { from, n, at ->
            var f = from
            var done = 0
            while (done < n) {
                val within = (f % chunkFrames).toInt()
                val m = minOf(n - done, chunkFrames - within)
                // A duplicate per read, so the player and the UI can read at once.
                val buffer = chunks[(f / chunkFrames).toInt()].duplicate()
                buffer.position(within * channels)
                buffer.get(out, at + done * channels, m * channels)
                done += m
                f += m
            }
        }

    /** Deletes the file. Only once nothing can read the source any more. */
    fun delete() = file.delete()

    override fun toString() = "Source(${file.name}, $channels ch, $sampleRate Hz, $frames frames)"

    /** Writes a new source, and builds its peaks on the way. */
    class Writer(dir: File, val channels: Int, val sampleRate: Int) : Closeable {
        val file = File(dir, "${UUID.randomUUID()}.f32")
        private val out = RandomAccessFile(file, "rw").channel.also { it.truncate(0) }
        private val bytes = ByteBuffer.allocateDirect(BUFFER_FLOATS * 4).order(ByteOrder.nativeOrder())
        private val floats = bytes.asFloatBuffer()
        private val peaks = Peaks.Builder(channels)
        var frames = 0L
            private set

        init {
            require(channels > 0 && sampleRate > 0) { "$channels channels at $sampleRate Hz" }
        }

        /** Appends [count] interleaved frames from [data]. */
        fun write(data: FloatArray, count: Int) {
            peaks.add(data, count)
            var i = 0
            val total = count * channels
            while (i < total) {
                val n = minOf(total - i, floats.remaining())
                floats.put(data, i, n)
                i += n
                if (!floats.hasRemaining()) flush()
            }
            frames += count
        }

        private fun flush() {
            bytes.limit(floats.position() * 4).position(0)
            while (bytes.hasRemaining()) out.write(bytes)
            bytes.clear()
            floats.clear()
        }

        /** Finishes writing and opens the result. */
        fun finish(): Source {
            flush()
            out.close()
            return Source(file, channels, sampleRate, frames, peaks)
        }

        /** Gives up: closes and deletes the file. Safe to call after [finish]. */
        override fun close() {
            if (out.isOpen) {
                out.close()
                file.delete()
            }
        }
    }

    companion object {
        /** Floats per mapping: 1 GB, as a mapping can't pass 2 GB. */
        private const val CHUNK_FLOATS = 1 shl 28
        private const val BUFFER_FLOATS = 1 shl 16
    }
}
