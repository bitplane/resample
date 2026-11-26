package net.bitplane.android.resample.play

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Process
import net.bitplane.android.resample.audio.Samples

/**
 * Plays [Samples] from one frame to another, optionally looping, on a thread of its own. Knows
 * which frame is being heard right now, for the playhead.
 */
class Player {
    private class Segment(val written: Long, val frame: Long, val frames: Int)

    private class Run(val track: AudioTrack, val rate: Int) {
        @Volatile var stopped = false
        val segments = ArrayDeque<Segment>()
        val timestamp = AudioTimestamp()
    }

    @Volatile private var run: Run? = null

    val isPlaying get() = run != null

    /**
     * Plays [samples] at [rate] from [from] to [to]. If [loopFrom] isn't null, carries on from
     * there each time it reaches [to]; otherwise stops and calls [onEnd] (on the player's thread).
     */
    fun play(samples: Samples, rate: Int, from: Long, to: Long, loopFrom: Long?, onEnd: () -> Unit) {
        stop()
        val out = minOf(samples.channels, 2)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(rate)
                    .setChannelMask(if (out == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
        val r = Run(track, rate)
        run = r
        Thread({ feed(r, samples, out, from, to, loopFrom, onEnd) }, "Player").start()
    }

    /** Stops at once. */
    fun stop() {
        val r = run ?: return
        run = null
        r.stopped = true
    }

    /** The frame being heard now, or -1 when not playing. */
    fun position(): Long {
        val r = run ?: return -1
        val played = played(r)
        synchronized(r.segments) {
            for (s in r.segments) if (played < s.written + s.frames) return s.frame + maxOf(0, played - s.written)
            return r.segments.lastOrNull()?.let { it.frame + it.frames } ?: -1
        }
    }

    /** Frames that have reached the speaker, by the track's timestamp, extrapolated to now. */
    private fun played(r: Run): Long = try {
        val t = r.track
        if (t.getTimestamp(r.timestamp)) {
            val since = System.nanoTime() - r.timestamp.nanoTime
            r.timestamp.framePosition + since * r.rate / 1_000_000_000L
        } else {
            t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        }
    } catch (_: IllegalStateException) {
        0 // Released while we asked.
    }

    private fun feed(r: Run, samples: Samples, out: Int, from: Long, to: Long, loopFrom: Long?, onEnd: () -> Unit) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val channels = samples.channels
        val chunk = 1024
        val read = FloatArray(chunk * channels)
        val mixed = if (channels == out) read else FloatArray(chunk * out)
        var at = from
        var written = 0L
        val track = r.track
        try {
            track.play()
            while (!r.stopped) {
                if (at >= to) {
                    if (loopFrom == null || loopFrom >= to) break
                    at = loopFrom
                }
                val n = minOf(to - at, chunk.toLong()).toInt()
                samples.read(at, n, read)
                // More than two channels: play the first two.
                if (mixed !== read) for (f in 0 until n) for (c in 0 until out) mixed[f * out + c] = read[f * channels + c]
                synchronized(r.segments) {
                    r.segments.addLast(Segment(written, at, n))
                    if (r.segments.size > 512) r.segments.removeFirst()
                }
                var done = 0
                while (done < n * out && !r.stopped) {
                    val w = track.write(mixed, done, n * out - done, AudioTrack.WRITE_BLOCKING)
                    if (w < 0) return
                    done += w
                }
                written += n
                at += n
            }
            // Let the end play out before reporting it.
            if (!r.stopped) {
                track.stop()
                val deadline = System.nanoTime() + 2_000_000_000L
                while (!r.stopped && played(r) < written && System.nanoTime() < deadline) Thread.sleep(5)
            }
        } finally {
            val ended = !r.stopped
            if (run === r) run = null
            track.pause()
            track.flush()
            track.release()
            if (ended) onEnd()
        }
    }
}
