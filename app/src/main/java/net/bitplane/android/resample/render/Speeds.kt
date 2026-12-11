package net.bitplane.android.resample.render

import android.content.Context
import androidx.core.content.edit
import java.util.concurrent.ConcurrentHashMap

/**
 * How fast things render on this phone, remembered between runs: per key (an effect, with its
 * choices), the speed one core managed, as a multiple of real time. Before anything has been
 * measured there's nothing; renders measure as they go and record here, so estimates and "slow
 * on this phone" are ready next time.
 */
open class Speeds {
    private val known = ConcurrentHashMap<String, Double>()

    /** One core's speed for [key], as a multiple of real time, if it's been measured. */
    fun get(key: String): Double? = known[key]

    /** Adds a measurement, blended with what was known so one odd run doesn't take over. */
    fun record(key: String, speed: Double) {
        if (!speed.isFinite() || speed <= 0) return
        val old = known[key]
        val next = if (old == null) speed else old * 0.6 + speed * 0.4
        known[key] = next
        saved(key, next)
    }

    protected fun load(key: String, speed: Double) {
        known[key] = speed
    }

    protected open fun saved(key: String, speed: Double) {}
}

/** [Speeds] kept in the app's preferences. */
class StoredSpeeds(context: Context) : Speeds() {
    private val prefs = context.getSharedPreferences("speeds", Context.MODE_PRIVATE)

    init {
        for ((k, v) in prefs.all) (v as? Float)?.let { load(k, it.toDouble()) }
    }

    override fun saved(key: String, speed: Double) = prefs.edit { putFloat(key, speed.toFloat()) }
}
