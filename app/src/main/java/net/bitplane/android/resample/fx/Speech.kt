package net.bitplane.android.resample.fx

import net.bitplane.android.resample.R
import net.bitplane.android.resample.audio.Samples
import net.bitplane.android.resample.ml.SpeechMap

/**
 * Finds the talking with Silero's speech detector, then cuts out or turns down what isn't speech,
 * or the speech itself. Detection runs once, in the background; the settings only decide what's
 * done with what it found, so they're instant.
 */
object FindSpeech : Effect(
    "find_speech", R.string.fx_find_speech, R.string.fx_find_speech_about, R.array.fx_find_speech_keywords, Category.Repair,
    listOf(
        ChoiceParam("act", R.string.p_speech_act, listOf(R.string.o_cut_out, R.string.o_turn_down)),
        ChoiceParam("which", R.string.p_speech_which, listOf(R.string.o_not_speech, R.string.o_the_speech)),
        NumberParam("reduction", R.string.p_reduction, 6.0, 60.0, 30.0, Units.Decibels, decimals = 0),
        NumberParam("sensitivity", R.string.p_sensitivity, 10.0, 90.0, 50.0, Units.Percent, decimals = 0),
        NumberParam("padding", R.string.p_padding, 0.0, 1000.0, 250.0, Units.Milliseconds, decimals = 0),
        NumberParam("gap", R.string.p_shortest_gap, 100.0, 3000.0, 600.0, Units.Milliseconds, decimals = 0),
    ),
    listOf(
        Preset(R.string.pr_tighten_talk, mapOf("act" to 0.0, "which" to 0.0, "padding" to 200.0, "gap" to 500.0)),
        Preset(R.string.pr_duck_background, mapOf("act" to 1.0, "which" to 0.0, "reduction" to 20.0, "padding" to 300.0)),
        Preset(R.string.pr_remove_talking, mapOf("act" to 0.0, "which" to 1.0, "padding" to 100.0, "gap" to 300.0)),
    ),
) {
    // Cutting changes the length, turning down doesn't; Resize handles both.
    override val kind = Kind.Resize
    override val analyses = true


    override fun analyse(input: Samples, rate: Int, values: Values, progress: (Float) -> Unit, cancelled: () -> Boolean) =
        SpeechMap.of(input, rate, progress, cancelled)

    private fun ranges(map: SpeechMap, total: Long, values: Values) = map.ranges(
        // More sensitive means a lower bar: 50% is Silero's own default threshold of 0.5.
        total, (1 - values.number("sensitivity") / 100).toFloat().coerceIn(0.1f, 0.9f),
        (values.number("padding") / 1000 * map.rate).toLong(), (values.number("gap") / 1000 * map.rate).toLong(),
    )

    override fun info(analysis: Any?, rate: Int, channels: Int): Info? {
        val map = analysis as? SpeechMap ?: return null
        val spoken = map.probabilities.count { it >= 0.5f }
        if (map.probabilities.isEmpty() || spoken == 0) return Info(R.string.info_no_speech)
        return Info(R.string.info_speech, 100.0 * spoken / map.probabilities.size)
    }

    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?): Samples {
        val map = analysis as? SpeechMap ?: return input
        val speech = ranges(map, input.frames, values)
        // The parts to act on: between the speech, or the speech itself.
        val target = if (values.choice("which") == 0) {
            val gaps = ArrayList<LongRange>()
            var at = 0L
            for (r in speech) {
                if (r.first > at) gaps += at until r.first
                at = r.last + 1
            }
            if (at < input.frames) gaps += at until input.frames
            gaps
        } else speech
        if (values.choice("act") == 0) {
            // Cut: keep everything else.
            val keep = ArrayList<Long>()
            var at = 0L
            for (r in target) {
                if (r.first > at) {
                    keep += at
                    keep += r.first
                }
                at = r.last + 1
            }
            if (at < input.frames) {
                keep += at
                keep += input.frames
            }
            return Spliced(input, Splices(keep.toLongArray(), target.size, target.sumOf { it.last - it.first + 1 }))
        }
        // Turn down, with 10 ms ramps so it doesn't click.
        val ramp = (rate / 100).coerceAtLeast(1)
        return Mapped(input) { buf, o, start, n ->
            val floor = dbToGain(-values.number("reduction"))
            var i = target.indexOfFirst { it.last + ramp >= start }.let { if (it < 0) target.size else it }
            for (f in 0 until n) {
                val p = start + f
                while (i < target.size && target[i].last + ramp < p) i++
                var g = 1f
                if (i < target.size) {
                    val r = target[i]
                    // Inside: fully down; within a ramp of either edge: on the way.
                    val into = minOf(p - r.first + ramp, r.last + ramp - p).toFloat() / ramp
                    if (into > 0) g = 1 - (1 - floor) * into.coerceAtMost(1f)
                }
                for (c in 0 until input.channels) buf[o + f * input.channels + c] *= g
            }
        }
    }
}
