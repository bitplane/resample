package net.bitplane.android.resample.io

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.OpenableColumns
import net.bitplane.android.resample.R
import net.bitplane.android.resample.audio.Encoding
import net.bitplane.android.resample.audio.Source
import net.bitplane.android.resample.audio.Store
import net.bitplane.android.resample.audio.WavReader
import java.io.BufferedInputStream
import java.io.IOException
import java.nio.ByteOrder
import java.util.concurrent.CancellationException

/**
 * Turns a file into a [Source]: WAV by [WavReader], anything else (MP3, AAC, FLAC, Opus, Vorbis,
 * and the audio track of a video) by the platform's decoders.
 */
class Importer(private val context: Context, private val store: Store) {

    /** The file's name as the user knows it, or null. */
    fun name(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull() ?: uri.lastPathSegment

    /**
     * Decodes [uri]. Calls [progress] with 0 to 1 as it goes, and throws [CancellationException]
     * once [cancelled] says so.
     */
    fun import(
        uri: Uri, progress: (Float) -> Unit, cancelled: () -> Boolean,
        onStart: (source: Source, expectedFrames: Long?) -> Unit = { _, _ -> },
    ): Source {
        val wav = open(uri).use { input ->
            val head = ByteArray(12)
            val n = input.readNBytesCompat(head)
            n == 12 && WavReader.looksLikeWav(head)
        }
        if (wav) {
            try {
                return readWav(uri, progress, cancelled, onStart)
            } catch (_: UnsupportedOperationException) {
                // A WAV encoding we don't read (A-law, ADPCM...): let the platform try.
            }
        }
        return decode(uri, progress, cancelled, onStart)
    }

    private fun open(uri: Uri) =
        context.contentResolver.openInputStream(uri) ?: throw IOException("Can't open $uri")

    private fun readWav(uri: Uri, progress: (Float) -> Unit, cancelled: () -> Boolean, onStart: (Source, Long?) -> Unit): Source =
        BufferedInputStream(open(uri), 1 shl 16).use { input ->
            val reader = WavReader(input)
            val encoding = if (reader.fits16) Encoding.S16 else Encoding.F32
            store.writer(reader.channels, reader.sampleRate, encoding).use { writer ->
                onStart(writer.source, reader.frames)
                val chunk = 16384
                val buffer = FloatArray(chunk * reader.channels)
                while (true) {
                    if (cancelled()) throw CancellationException()
                    val n = reader.read(buffer, chunk)
                    if (n == 0) break
                    writer.write(buffer, n)
                    reader.frames?.let { if (it > 0) progress(writer.source.frames.toFloat() / it) }
                }
                writer.finish()
            }
        }

    private fun decode(uri: Uri, progress: (Float) -> Unit, cancelled: () -> Boolean, onStart: (Source, Long?) -> Unit): Source {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IOException(context.getString(R.string.error_no_audio))
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            val duration = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
            // Asked for, not promised: the output format says what we actually get. Not for raw PCM
            // (FLAC and WAV come out of the extractor already decoded): there the "decoder" just
            // passes bytes through, and this would relabel 16-bit data as float.
            if (mime != MediaFormat.MIMETYPE_AUDIO_RAW) {
                format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT)
            }
            val codec = try {
                MediaCodec.createDecoderByType(mime)
            } catch (e: Exception) {
                throw IOException(context.getString(R.string.error_cant_decode, mime), e)
            }
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                // Lossy formats carry no more than 16 bits' worth; keep the space.
                val encoding = if (mime in LOSSY) Encoding.S16 else Encoding.F32
                return pump(extractor, codec, duration, encoding, progress, cancelled, onStart)
            } finally {
                runCatching { codec.stop() }
                codec.release()
            }
        } finally {
            extractor.release()
        }
    }

    private fun pump(
        extractor: MediaExtractor, codec: MediaCodec, duration: Long, encoding: Encoding,
        progress: (Float) -> Unit, cancelled: () -> Boolean, onStart: (Source, Long?) -> Unit,
    ): Source {
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var writer: Source.Writer? = null
        var pcm = AudioFormat.ENCODING_PCM_16BIT
        var expected = -1L
        var held = FloatArray(0)
        var heldFrames = 0
        var floats = FloatArray(0)
        try {
            while (true) {
                if (cancelled()) throw CancellationException()
                if (!inputDone) {
                    val i = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (i >= 0) {
                        val n = extractor.readSampleData(codec.getInputBuffer(i)!!, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(i, 0, n, extractor.sampleTime, 0)
                            if (duration > 0) progress((extractor.sampleTime.toFloat() / duration).coerceIn(0f, 1f))
                            extractor.advance()
                        }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                if (o < 0) continue
                if (writer == null) {
                    val out = codec.outputFormat
                    pcm = if (out.containsKey(MediaFormat.KEY_PCM_ENCODING)) out.getInteger(MediaFormat.KEY_PCM_ENCODING)
                    else AudioFormat.ENCODING_PCM_16BIT
                    val rate = out.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    // 16-bit output is stored as 16-bit: nothing more to keep.
                    val keep = if (pcm == AudioFormat.ENCODING_PCM_16BIT) Encoding.S16 else encoding
                    writer = store.writer(out.getInteger(MediaFormat.KEY_CHANNEL_COUNT), rate, keep)
                    expected = if (duration > 0) (duration * rate + 500_000) / 1_000_000 else -1
                    onStart(writer.source, expected.takeIf { it > 0 })
                }
                val buffer = codec.getOutputBuffer(o)!!.order(ByteOrder.nativeOrder())
                buffer.position(info.offset).limit(info.offset + info.size)
                val samples = when (pcm) {
                    AudioFormat.ENCODING_PCM_FLOAT -> buffer.asFloatBuffer().let { fb ->
                        if (floats.size < fb.remaining()) floats = FloatArray(fb.remaining())
                        val n = fb.remaining()
                        fb.get(floats, 0, n)
                        n
                    }
                    AudioFormat.ENCODING_PCM_16BIT -> buffer.asShortBuffer().let { sb ->
                        val n = sb.remaining()
                        if (floats.size < n) floats = FloatArray(n)
                        for (k in 0 until n) floats[k] = sb.get(k) / 32768f
                        n
                    }
                    else -> throw IOException("Decoder gave PCM encoding $pcm")
                }
                val ch = writer.source.channels
                val frames = samples / ch
                if (expected <= 0) {
                    writer.write(floats, frames)
                } else {
                    // Up to the header's length straight in; beyond it, held back: decoders pad the
                    // end (AAC by up to a block, Opus by its flush), and the header says where the
                    // real end is.
                    val room = (expected - writer.source.frames).coerceIn(0, frames.toLong()).toInt()
                    if (room > 0) writer.write(floats, room)
                    val over = frames - room
                    if (over > 0) {
                        if (held.size < (heldFrames + over) * ch) held = held.copyOf((heldFrames + over) * ch * 2)
                        floats.copyInto(held, heldFrames * ch, room * ch, frames * ch)
                        heldFrames += over
                        // More than a second over: the header was wrong. Keep everything.
                        if (heldFrames > writer.source.sampleRate) {
                            writer.write(held, heldFrames)
                            heldFrames = 0
                            expected = -1
                        }
                    }
                }
                codec.releaseOutputBuffer(o, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
            val w = writer ?: throw IOException(context.getString(R.string.error_no_audio))
            return w.finish()
        } finally {
            writer?.close()
        }
    }

    private companion object {
        const val TIMEOUT_US = 10_000L
        val LOSSY = setOf(
            MediaFormat.MIMETYPE_AUDIO_MPEG, MediaFormat.MIMETYPE_AUDIO_AAC, MediaFormat.MIMETYPE_AUDIO_OPUS,
            MediaFormat.MIMETYPE_AUDIO_VORBIS, MediaFormat.MIMETYPE_AUDIO_AMR_NB, MediaFormat.MIMETYPE_AUDIO_AMR_WB,
            MediaFormat.MIMETYPE_AUDIO_AC3, MediaFormat.MIMETYPE_AUDIO_EAC3, "audio/x-ms-wma",
        )

        fun java.io.InputStream.readNBytesCompat(into: ByteArray): Int {
            var got = 0
            while (got < into.size) {
                val n = read(into, got, into.size - got)
                if (n < 0) break
                got += n
            }
            return got
        }
    }
}
