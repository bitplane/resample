package net.bitplane.android.resample.render

import net.bitplane.android.resample.audio.Samples

/**
 * What the player plays: [samples], made from [renders]' [Render.now] (and anything that needs no
 * rendering, like the original for A/B), with the renders asked whether it's ready. The player
 * takes nothing else, so nothing reaches the speaker without going through a render.
 */
class Playable(val samples: Samples, private val renders: List<Render>) {
    val channels get() = samples.channels

    /** The player is reading from [at]. */
    fun follow(at: Long, to: Long, loopFrom: Long?) = renders.forEach { it.follow(at, to, loopFrom, this) }

    fun stopped() = renders.forEach { it.unfollow(this) }

    /** Whether [n] frames from [at] can be played now. */
    fun ready(at: Long, n: Int) = renders.all { it.ready(at, n) }

    /** How far towards being able to start (or carry on) playing from [at] to [to], 0 to 1. */
    fun readiness(at: Long, to: Long): Float = renders.minOfOrNull { r ->
        val need = r.needed(at, to)
        if (need <= 0) 1f else (r.ahead(at, to).toFloat() / need).coerceIn(0f, 1f)
    } ?: 1f

    /** Whether there's enough ready to play from [at] to [to] without running dry. */
    fun canStart(at: Long, to: Long) = readiness(at, to) >= 1f

    /** Whether any of it renders slower than [Policy.FAST]. */
    val slow get() = renders.any { !it.fast }

    companion object {
        /** A whole render, played as it is. */
        fun of(r: Render) = Playable(r.now, listOf(r))
    }
}
