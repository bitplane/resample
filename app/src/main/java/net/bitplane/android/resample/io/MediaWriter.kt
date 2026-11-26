package net.bitplane.android.resample.io

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteOrder

/**
 * AAC in M4A, or Opus in Ogg (Android 10+), by the platform's encoders. AAC goes through the
 * platform's MP4 muxer, which needs a file descriptor it can seek; Opus through [OggOpusWriter].
 * Takes 16-bit PCM, dithered.
 */
class MediaWriter(
    fd: FileDescriptor,
    private val channels: Int,
    private val rate: Int,
    bitrate: Int,
    private val opus: Boolean,
) : AudioWriter {
    private val codec: MediaCodec
    private val muxer: MediaMuxer?
    private val ogg: OggOpusWriter?
    /** Frames given to [write], not counting the padding added to flush the encoder. */
    private var given = 0L
    private var padding = false
    private var track = -1
    private val info = MediaCodec.BufferInfo()
    private val quantiser = Quantiser(16, dither = true)
    private var queued = 0L
    private var pending = ShortArray(0)
    private var pendingSamples = 0
    private var released = false

    init {
        val mime = if (opus) MediaFormat.MIMETYPE_AUDIO_OPUS else MediaFormat.MIMETYPE_AUDIO_AAC
        val format = MediaFormat.createAudioFormat(mime, rate, channels).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            if (!opus) setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CHUNK * channels * 2)
        }
        codec = try {
            MediaCodec.createEncoderByType(mime)
        } catch (e: Exception) {
            throw IOException("No $mime encoder", e)
        }
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        muxer = if (opus) null else MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        ogg = if (opus) OggOpusWriter(FileOutputStream(fd).buffered(), channels, rate) else null
    }

    override fun write(data: FloatArray, frames: Int) {
        if (!padding) given += frames
        val n = frames * channels
        if (pending.size < pendingSamples + n) pending = pending.copyOf(maxOf(pendingSamples + n, CHUNK * channels * 2))
        for (i in 0 until n) pending[pendingSamples + i] = quantiser.quantise(data[i]).toShort()
        pendingSamples += n
        while (pendingSamples >= CHUNK * channels) feed(CHUNK * channels, end = false)
    }

    /** Queues [samples] of the pending PCM, draining output as it goes. */
    private fun feed(samples: Int, end: Boolean) {
        while (true) {
            drain(end = false)
            val i = codec.dequeueInputBuffer(TIMEOUT_US)
            if (i < 0) continue
            val buffer = codec.getInputBuffer(i)!!.order(ByteOrder.nativeOrder())
            buffer.clear()
            val fit = minOf(samples, buffer.remaining() / 2 / channels * channels)
            buffer.asShortBuffer().put(pending, 0, fit)
            val time = queued * 1_000_000L / rate
            codec.queueInputBuffer(i, 0, fit * 2, time, if (end && fit == samples) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
            queued += fit / channels
            pending.copyInto(pending, 0, fit, pendingSamples)
            pendingSamples -= fit
            if (fit == samples) return
        }
    }

    private fun drain(end: Boolean) {
        while (true) {
            val o = codec.dequeueOutputBuffer(info, if (end) TIMEOUT_US else 0)
            when {
                o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val format = codec.outputFormat
                    if (muxer != null) {
                        track = muxer.addTrack(format)
                        muxer.start()
                    } else {
                        val csd = format.getByteBuffer("csd-0")?.let { b -> ByteArray(b.remaining()).also { b.duplicate().get(it) } }
                        ogg!!.start(csd)
                        track = 0
                    }
                }
                o >= 0 -> {
                    val buffer = codec.getOutputBuffer(o)!!
                    val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (!config && info.size > 0 && track >= 0) {
                        buffer.position(info.offset).limit(info.offset + info.size)
                        if (muxer != null) {
                            // Time the encoder's start-up before zero, so the muxer writes an edit
                            // list that has players skip it.
                            info.presentationTimeUs -= AAC_PRIMING * 1_000_000L / rate
                            muxer.writeSampleData(track, buffer, info)
                        } else {
                            ogg!!.packet(ByteArray(info.size).also { buffer.get(it) })
                        }
                    }
                    codec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
                else -> if (!end) return
            }
        }
    }

    override fun finish() {
        // Flush the encoder's look-ahead with silence, so the end isn't cut short. Ogg's last
        // granule then says where the real end is.
        val tail = if (opus) OPUS_PRESKIP + 960 else 0
        padding = true
        if (tail > 0) write(FloatArray(tail * channels), tail)
        feed(pendingSamples, end = true)
        drain(end = true)
        ogg?.finish(given)
        release()
    }

    private fun release() {
        if (released) return
        released = true
        runCatching { codec.stop() }
        codec.release()
        muxer?.let {
            runCatching { it.stop() }
            it.release()
        }
        ogg?.let { runCatching { it.close() } }
    }

    override fun close() = release()

    private companion object {
        /** Frames of start-up the platform's AAC encoder adds (measured: two 1024-frame blocks). */
        const val AAC_PRIMING = 2048
        /** Opus's standard pre-skip at 48 kHz. */
        const val OPUS_PRESKIP = 312
        const val CHUNK = 2048
        const val TIMEOUT_US = 10_000L
    }
}
