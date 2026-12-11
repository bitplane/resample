package net.bitplane.android.resample.ui

import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.roundToLong

/** Times as people read and type them: `1:02.345`, `1:02:03.456`. */
object Times {
    /** [seconds] as h:mm:ss.fff, m:ss.fff or s.fff, with [decimals] places. */
    fun format(seconds: Double, decimals: Int = 3): String {
        val sign = if (seconds < 0) "-" else ""
        val scale = pow10(decimals)
        val units = (abs(seconds) * scale).roundToLong()
        val whole = units / scale
        val frac = units % scale
        val h = whole / 3600
        val m = whole / 60 % 60
        val s = whole % 60
        val fraction = if (decimals > 0) ".%0${decimals}d".format(Locale.ROOT, frac) else ""
        return sign + when {
            h > 0 -> "%d:%02d:%02d".format(Locale.ROOT, h, m, s)
            else -> "%d:%02d".format(Locale.ROOT, m, s)
        } + fraction
    }

    /**
     * Reads a time typed as seconds (`62.5`), m:ss (`1:02.5`) or h:mm:ss (`1:01:02`). A comma
     * works as the decimal point too. Null if it isn't a time.
     */
    fun parse(text: String): Double? {
        val parts = text.trim().replace(',', '.').split(':')
        if (parts.size > 3 || parts.any { it.isEmpty() }) return null
        var total = 0.0
        for ((i, part) in parts.withIndex()) {
            val v = part.toDoubleOrNull() ?: return null
            if (v < 0 || (i < parts.size - 1 && v != floor(v))) return null
            if (i > 0 && v >= 60) return null
            total = total * 60 + v
        }
        return total
    }

    /**
     * A rough length of time, for estimates: "20 s" to the next 5 seconds under a minute, "3 min"
     * under an hour, then "1 h 5 min". Symbols read the same in every language.
     */
    fun roughly(seconds: Double): String {
        val s = seconds.coerceAtLeast(1.0)
        return when {
            s < 60 -> "${minOf(55L, ((s + 4.999) / 5).toLong() * 5).coerceAtLeast(5)} s"
            s < 3600 -> "${((s + 30) / 60).toLong().coerceIn(1, 59)} min"
            else -> {
                val m = ((s + 30) / 60).toLong()
                if (m % 60 == 0L) "${m / 60} h" else "${m / 60} h ${m % 60} min"
            }
        }
    }

    /** A step between ruler marks, in seconds, that is at least [minSeconds]. */
    fun step(minSeconds: Double): Double = STEPS.firstOrNull { it >= minSeconds } ?: run {
        // Beyond an hour, whole hours.
        val hours = minSeconds / 3600
        3600.0 * floor(hours + 1)
    }

    /** Decimal places needed to tell marks [step] seconds apart. */
    fun decimals(step: Double): Int =
        if (step >= 1) 0 else max(0, -floor(log10(step) + 1e-9).toInt())

    private val STEPS = doubleArrayOf(
        0.0001, 0.0002, 0.0005, 0.001, 0.002, 0.005, 0.01, 0.02, 0.05, 0.1, 0.2, 0.5,
        1.0, 2.0, 5.0, 10.0, 15.0, 30.0, 60.0, 120.0, 300.0, 600.0, 900.0, 1800.0, 3600.0,
    )

    private fun pow10(n: Int): Long {
        var v = 1L
        repeat(n) { v *= 10 }
        return v
    }
}

/** A sample rate in kHz the way people write it: "48", "44.1" (or "44,1"). */
fun kiloHertz(rate: Int): String =
    if (rate % 1000 == 0) (rate / 1000).toString() else String.format(Locale.getDefault(), "%.1f", rate / 1000.0)
