package net.bitplane.android.resample.io

import android.os.Build
import androidx.annotation.StringRes
import net.bitplane.android.resample.R
import net.bitplane.android.resample.audio.Samples
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.concurrent.CancellationException

/** What can be exported to. */
enum class ExportFormat(val extension: String, val mime: String, @StringRes val label: Int) {
    Wav("wav", "audio/wav", R.string.ef_wav),
    Flac("flac", "audio/flac", R.string.ef_flac),
    M4a("m4a", "audio/mp4", R.string.ef_m4a),
    Opus("opus", "audio/ogg", R.string.ef_opus);

    val lossy get() = this == M4a || this == Opus

    companion object {
        /** The formats this phone can write: Opus needs Android 10. */
        val available get() = entries.filter { it != Opus || Build.VERSION.SDK_INT >= 29 }
    }
}

/**
 * How to export: [bits] for WAV (16, 24, or 32 for float) and FLAC (16, 24); [kbps] for M4A
 * and Opus; [rate] and [channels] 0 to keep the document's.
 */
data class ExportOptions(
    val format: ExportFormat = ExportFormat.Wav,
    val bits: Int = 16,
    val kbps: Int = 192,
    val rate: Int = 0,
    val channels: Int = 0,
) {
    /** The sample rate the file will have, given the document's. */
    fun rateFor(docRate: Int): Int {
        val r = if (rate > 0) rate else docRate
        return when (format) {
            // Opus is always 48 kHz inside; decoders play it back at that.
            ExportFormat.Opus -> 48000
            ExportFormat.M4a -> AAC_RATES.firstOrNull { it >= r } ?: 48000
            else -> r
        }
    }

    fun channelsFor(docChannels: Int) = if (channels > 0) channels else minOf(docChannels, if (format.lossy) 2 else 8)

    /** Roughly how big the file will be. */
    fun estimateBytes(frames: Long, docRate: Int, docChannels: Int): Long {
        val seconds = frames.toDouble() / docRate
        val ch = channelsFor(docChannels)
        val pcm = seconds * rateFor(docRate) * ch
        return when (format) {
            ExportFormat.Wav -> (pcm * bits / 8).toLong()
            // FLAC on typical recordings: a bit over half.
            ExportFormat.Flac -> (pcm * bits / 8 * 0.6).toLong()
            else -> (seconds * kbps * 1000 / 8).toLong()
        }
    }

    companion object {
        val AAC_RATES = listOf(8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000)
        val WAV_BITS = listOf(16, 24, 32)
        val FLAC_BITS = listOf(16, 24)
        val M4A_KBPS = listOf(96, 128, 192, 256, 320)
        val OPUS_KBPS = listOf(32, 64, 96, 128, 192)
    }
}

object Exporter {
    /**
     * Writes [samples] (at [rate]) to [file] as [options] say, calling [progress] with 0 to 1.
     * Throws [CancellationException] once [cancelled] says so, leaving no file.
     */
    fun export(samples: Samples, rate: Int, options: ExportOptions, file: File, progress: (Float) -> Unit, cancelled: () -> Boolean) {
        file.parentFile?.mkdirs()
        file.delete()
        val channels = samples.channels
        var ok = false
        try {
            val writer: AudioWriter = when (options.format) {
                ExportFormat.Wav -> WavWriter(RandomAccessFile(file, "rw").channel, channels, rate, options.bits, float = options.bits == 32)
                ExportFormat.Flac -> FlacWriter(RandomAccessFile(file, "rw").channel, channels, rate, options.bits)
                ExportFormat.M4a, ExportFormat.Opus -> {
                    val stream = FileOutputStream(file)
                    object : AudioWriter {
                        val inner = MediaWriter(stream.fd, channels, rate, options.kbps * 1000, opus = options.format == ExportFormat.Opus)
                        override fun write(data: FloatArray, frames: Int) = inner.write(data, frames)
                        override fun finish() = inner.finish()
                        override fun close() {
                            inner.close()
                            stream.close()
                        }
                    }
                }
            }
            writer.use { w ->
                val chunk = 8192
                val buffer = FloatArray(chunk * channels)
                var at = 0L
                while (at < samples.frames) {
                    if (cancelled()) throw CancellationException()
                    val n = minOf(samples.frames - at, chunk.toLong()).toInt()
                    samples.read(at, n, buffer)
                    w.write(buffer, n)
                    at += n
                    progress(at.toFloat() / samples.frames)
                }
                w.finish()
            }
            ok = true
        } finally {
            if (!ok) file.delete()
        }
    }
}
