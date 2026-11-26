package net.bitplane.android.resample.io

import android.Manifest
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import android.util.Log
import androidx.annotation.RequiresPermission
import net.bitplane.android.resample.R
import net.bitplane.android.resample.audio.Source
import java.io.IOException
import kotlin.math.abs

/** What to record with. */
data class RecordConfig(
    val source: Int,
    val device: AudioDeviceInfo?,
    val noiseSuppression: Boolean,
    val autoGain: Boolean,
    val soundActivated: Boolean = false,
    val triggerDb: Double = -40.0,
    val hangSeconds: Double = 2.0,
)

/**
 * Records from the microphone into a [Source.Writer] on a thread of its own, so nothing the UI
 * does can make it drop audio. Writes go to the file as they arrive, synced every few seconds.
 */
class Recorder(context: Context, private val writer: Source.Writer, config: RecordConfig, private val onError: (String) -> Unit) {
    private val channels = writer.source.channels
    private val record: AudioRecord
    private val effects = ArrayList<android.media.audiofx.AudioEffect>()
    @Volatile private var running = true

    /** Set to drop incoming audio rather than keep it. */
    @Volatile var paused = false

    /** The loudest sample since [takeLevel] was last called. */
    @Volatile private var level = 0f

    /** Whether anything has hit full scale since [clearClip]. */
    @Volatile var clipped = false
        private set

    private val thread: Thread

    /** Sound activation: half a second kept from before each sound starts. */
    val trigger = SoundTrigger(channels, writer.source.sampleRate / 2).apply {
        enabled = config.soundActivated
        threshold = Math.pow(10.0, config.triggerDb / 20).toFloat()
        hang = (config.hangSeconds * writer.source.sampleRate).toLong()
        start()
    }
    private val failed = context.getString(R.string.error_mic_failed)

    init {
        val rate = writer.source.sampleRate
        val mask = if (channels == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
        val min = AudioRecord.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_FLOAT)
        if (min <= 0) throw IOException(context.getString(R.string.error_record_format))
        record = build(config, rate, mask, maxOf(min * 4, rate * channels * 4 / 2))
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw IOException(context.getString(R.string.error_mic_busy))
        }
        config.device?.let { record.preferredDevice = it }
        // Effects are on or off as asked, whatever the source's own default.
        if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(record.audioSessionId)?.let {
            it.enabled = config.noiseSuppression
            effects += it
        }
        if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(record.audioSessionId)?.let {
            it.enabled = config.autoGain
            effects += it
        }
        record.startRecording()
        thread = Thread(::run, "Recorder").apply { start() }
    }

    @Suppress("MissingPermission") // Checked by the UI before recording starts.
    private fun build(config: RecordConfig, rate: Int, mask: Int, buffer: Int) = AudioRecord.Builder()
        .setAudioSource(config.source)
        .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(rate).setChannelMask(mask).build())
        .setBufferSizeInBytes(buffer)
        .build()

    private fun run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val frames = writer.source.sampleRate / 50 // 20 ms
        val buffer = FloatArray(frames * channels)
        var lastSync = System.nanoTime()
        try {
            while (running) {
                val n = record.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                if (n < 0) throw IOException(failed.format(n))
                if (n == 0) continue
                var peak = 0f
                for (i in 0 until n) peak = maxOf(peak, abs(buffer[i]))
                if (peak > level) level = peak
                if (peak >= CLIP) clipped = true
                if (paused) continue
                trigger.take(buffer, n / channels) { data, frames -> writer.write(data, frames) }
                if (System.nanoTime() - lastSync > 3_000_000_000L) {
                    writer.sync()
                    lastSync = System.nanoTime()
                }
            }
        } catch (e: Exception) {
            if (running) {
                Log.w("Recorder", "Recording failed", e)
                onError(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    /** The loudest sample since last asked, for the meter. */
    fun takeLevel(): Float = level.also { level = 0f }

    fun clearClip() {
        clipped = false
    }

    /** Stops and waits for the last audio to be written. The writer is left for the caller to finish. */
    fun stop() {
        running = false
        runCatching { record.stop() }
        thread.join(2000)
        effects.forEach { it.release() }
        record.release()
    }

    companion object {
        const val CLIP = 0.999f

        @RequiresPermission(Manifest.permission.RECORD_AUDIO)
        fun start(context: Context, writer: Source.Writer, config: RecordConfig, onError: (String) -> Unit) =
            Recorder(context, writer, config, onError)
    }
}
