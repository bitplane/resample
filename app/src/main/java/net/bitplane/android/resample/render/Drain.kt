package net.bitplane.android.resample.render

import java.util.concurrent.CancellationException

/**
 * Reads all of [r], in order, handing each piece to [write] (interleaved samples, frames), with
 * [progress] as frames done so far. Everything is made as fast as it can be: in parallel where it
 * can be, and ahead of what's being written. Throws [CancellationException] once [cancelled] says
 * so; closing the render while it waits ends it too.
 */
fun Render.drain(write: (FloatArray, Int) -> Unit, progress: (Long) -> Unit, cancelled: () -> Boolean) {
    val buffer = FloatArray(Policy.CHUNK * channels)
    var at = 0L
    while (at < frames) {
        if (cancelled()) throw CancellationException()
        val n = minOf(frames - at, Policy.CHUNK.toLong()).toInt()
        read(at, n, buffer)
        if (cancelled()) throw CancellationException()
        write(buffer, n)
        at += n
        progress(at)
    }
}
