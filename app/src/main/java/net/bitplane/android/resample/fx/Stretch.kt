package net.bitplane.android.resample.fx

import net.bitplane.android.resample.R
import net.bitplane.android.resample.audio.Samples
import net.bitplane.android.resample.audio.readClipped
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * [input] at [tempo] times the speed, pitch unchanged, by WSOLA: 40 ms Hann-windowed slices,
 * half overlapping, each taken from near where the tempo says, nudged by up to 12 ms to where it
 * best continues the slice before (by cross-correlation), so the joins don't smear. Good on speech
 * and most music; very percussive material can double its attacks.
 *
 * Made from the start; keeps the last stretch of output so the small steps back that [Resampled]
 * takes are served from memory.
 */
class Stretched(private val input: Samples, private val tempo: Double, rate: Int) : Samples {
    override val channels = input.channels
    override val frames = ceil(input.frames / tempo).toLong()

    private val hop = maxOf(64, (rate * 0.02).toInt())
    private val size = hop * 2
    private val tolerance = (rate * 0.012).toInt()
    private val window = FloatArray(size) { (0.5 - 0.5 * cos(2 * PI * it / size)).toFloat() }

    private val ola = FloatArray(size * channels)
    private val history = FloatArray(HISTORY * channels)
    /** Output frames finished so far, and where the history buffer's start is. */
    private var made = 0L
    private var slice = 0L
    private var previous = 0L
    private val segment = FloatArray(size * channels)
    private val natural = FloatArray(hop)
    private val search = FloatArray((hop + 2 * tolerance) * channels)

    override fun read(start: Long, count: Int, out: FloatArray, offset: Int) =
        readClipped(start, count, out, offset) { from, n, at ->
            synchronized(this) {
                // History holds output [made - HISTORY, made); further back means starting again.
                if (from < made - HISTORY) restart()
                // Copy out as it's made: a read longer than the history would otherwise lose its start.
                for (i in 0 until n) {
                    while (made <= from + i) step()
                    val h = ((from + i) % HISTORY).toInt()
                    for (c in 0 until channels) out[at + i * channels + c] = history[h * channels + c]
                }
            }
        }

    private fun restart() {
        made = 0
        slice = 0
        previous = 0
        ola.fill(0f)
    }

    /** Places the next slice and finishes another [hop] frames of output. */
    private fun step() {
        // Slice k covers output [(k - 1) * hop, (k + 1) * hop), so the first finished hop is k = 1.
        // Its middle, output k * hop, comes from input k * hop * tempo: centred there.
        val outStart = (slice - 1) * hop
        val ideal = (slice * hop * tempo).roundToLong() - hop
        val from = if (slice == 0L) ideal else best(ideal)
        input.read(from, size, segment)
        for (i in 0 until size) for (c in 0 until channels) ola[i * channels + c] += segment[i * channels + c] * window[i]
        if (outStart >= 0) {
            for (i in 0 until hop) {
                val h = ((made + i) % HISTORY).toInt()
                for (c in 0 until channels) history[h * channels + c] = ola[i * channels + c]
            }
            made += hop
        }
        // Shift the overlap-add buffer along by a hop.
        ola.copyInto(ola, 0, hop * channels, size * channels)
        ola.fill(0f, hop * channels, size * channels)
        previous = from
        slice++
    }

    /** Where near [ideal] to take the next slice from, so it carries on from the last one. */
    private fun best(ideal: Long): Long {
        // What would naturally follow the last slice, in mono: compare against that.
        input.read(previous + hop, hop, segment)
        for (i in 0 until hop) {
            var s = 0f
            for (c in 0 until channels) s += segment[i * channels + c]
            natural[i] = s
        }
        val span = hop + 2 * tolerance
        input.read(ideal - tolerance, span, search)
        val mono = FloatArray(span)
        for (i in 0 until span) {
            var s = 0f
            for (c in 0 until channels) s += search[i * channels + c]
            mono[i] = s
        }
        // Every fourth sample is plenty to find the peak; step the lag by two, then refine.
        fun score(lag: Int): Double {
            var dot = 0.0
            var energy = 1e-9
            var i = 0
            while (i < hop) {
                val b = mono[lag + i]
                dot += natural[i] * b
                energy += b * b
                i += 4
            }
            return dot / sqrt(energy)
        }
        var bestLag = tolerance
        var bestScore = Double.NEGATIVE_INFINITY
        var lag = 0
        while (lag <= 2 * tolerance) {
            val s = score(lag)
            if (s > bestScore) {
                bestScore = s
                bestLag = lag
            }
            lag += 2
        }
        for (l in maxOf(0, bestLag - 1)..minOf(2 * tolerance, bestLag + 1)) {
            val s = score(l)
            if (s > bestScore) {
                bestScore = s
                bestLag = l
            }
        }
        return ideal - tolerance + bestLag
    }

    private companion object {
        /** Output frames kept for reading back: plenty for the resampler's window. */
        const val HISTORY = 16384
    }
}

object Tempo : Effect(
    "tempo", R.string.fx_tempo, R.string.fx_tempo_about, R.array.fx_tempo_keywords, Category.TimePitch,
    listOf(NumberParam("tempo", R.string.p_tempo, 50.0, 200.0, 100.0, Units.Percent, log = true, decimals = 0)),
    listOf(
        Preset(R.string.pr_slower_speech, mapOf("tempo" to 80.0)),
        Preset(R.string.pr_faster_speech, mapOf("tempo" to 125.0)),
    ),
) {
    override val kind = Kind.Resize
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?): Samples {
        val t = values.number("tempo") / 100
        return if (t == 1.0) input else Stretched(input, t, rate)
    }
}

object PitchShift : Effect(
    "pitch", R.string.fx_pitch, R.string.fx_pitch_about, R.array.fx_pitch_keywords, Category.TimePitch,
    listOf(NumberParam("semitones", R.string.p_semitones, -12.0, 12.0, 0.0, Units.Semitones, decimals = 1)),
    listOf(
        Preset(R.string.pr_octave_up, mapOf("semitones" to 12.0)),
        Preset(R.string.pr_octave_down, mapOf("semitones" to -12.0)),
        Preset(R.string.pr_chipmunk, mapOf("semitones" to 7.0)),
        Preset(R.string.pr_deeper, mapOf("semitones" to -4.0)),
    ),
) {
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?): Samples {
        val r = 2.0.pow(values.number("semitones") / 12)
        if (r == 1.0) return input
        // Stretch to r times as long at the same pitch, then play r times as fast: same length, pitch times r.
        return Padded(Resampled(Stretched(input, 1 / r, rate), r), input.frames)
    }
}
