package net.bitplane.android.resample.play

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Process
import net.bitplane.android.resample.render.Playable

/**
 * Plays a [Playable] from one frame to another, optionally looping, on a thread of its own. Knows
 * which frame is being heard right now, for the playhead.
 *
 * Plays only what's ready: it waits to start until enough is rendered that it won't run dry (as
 * the render's speed says), and if it does run dry, it waits again, silent, rather than stutter.
 */
class Player {
    private class Segment(val written: Long, val frame: Long, val frames: Int)

    private class Run(val track: AudioTrack, val rate: Int, val playable: Playable, val from: Long, val to: Long) {
        @Volatile var stopped = false
        /** Waiting for rendering, silent. */
        @Volatile var waiting = true
        /** Whether anything has been played yet. */
        @Volatile var started = false
        /** The next frame to read. */
        @Volatile var at = from
        val segments = ArrayDeque<Segment>()
        /** Frames written to the track. */
        @Volatile var written = 0L
        val timestamp = AudioTimestamp()
    }

    @Volatile private var run: Run? = null

    val isPlaying get() = run != null

    /** Whether it's waiting for rendering: before it starts, or having run dry. */
    val waiting get() = run?.waiting == true

    /** Whether it's started making sound, rather than waiting to. */
    val started get() = run?.started == true

    /** How near it is to playing on, 0 to 1, while [waiting]. */
    fun readiness(): Float {
        val r = run ?: return 1f
        return r.playable.readiness(r.at, r.to)
    }

    /**
     * Plays [samples] at [rate] from [from] to [to]. If [loopFrom] isn't null, carries on from
     * there each time it reaches [to]; otherwise stops and calls [onEnd] (on the player's thread).
     */
    fun play(samples: Playable, rate: Int, from: Long, to: Long, loopFrom: Long?, onEnd: () -> Unit) {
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
        val r = Run(track, rate, samples, from, to)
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
            return r.segments.lastOrNull()?.let { it.frame + it.frames } ?: r.from
        }
    }

    /**
     * Frames that have reached the speaker, by the track's timestamp, extrapolated to now: but no
     * more than were written, so the playhead stops while waiting.
     */
    private fun played(r: Run): Long = try {
        val t = r.track
        val p = if (t.getTimestamp(r.timestamp)) {
            val since = System.nanoTime() - r.timestamp.nanoTime
            r.timestamp.framePosition + since * r.rate / 1_000_000_000L
        } else {
            t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        }
        minOf(p, r.written)
    } catch (_: IllegalStateException) {
        0 // Released while we asked.
    }

    private fun feed(r: Run, playable: Playable, out: Int, from: Long, to: Long, loopFrom: Long?, onEnd: () -> Unit) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val channels = playable.channels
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
                r.at = at
                playable.follow(at, to, loopFrom)
                // Waiting: until there's enough not to run dry again. Playing: while it's there.
                if (if (r.waiting) !playable.canStart(at, to) else !playable.ready(at, n)) {
                    r.waiting = true
                    Thread.sleep(10)
                    continue
                }
                r.waiting = false
                r.started = true
                playable.samples.read(at, n, read)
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
                r.written = written
                at += n
            }
            // Let the end play out before reporting it.
            if (!r.stopped) {
                track.stop()
                val deadline = System.nanoTime() + 2_000_000_000L
                while (!r.stopped && played(r) < written && System.nanoTime() < deadline) Thread.sleep(5)
            }
        } finally {
            playable.stopped()
            val ended = !r.stopped
            if (run === r) run = null
            track.pause()
            track.flush()
            track.release()
            if (ended) onEnd()
        }
    }
}
