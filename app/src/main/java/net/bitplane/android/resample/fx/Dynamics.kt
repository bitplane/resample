package net.bitplane.android.resample.fx

import net.bitplane.android.resample.R
import net.bitplane.android.resample.audio.Samples
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.tan

/** A one-pole smoothing coefficient for [ms] milliseconds at [rate]. */
private fun coefficient(ms: Double, rate: Int) = exp(-1.0 / (maxOf(ms, 0.01) / 1000 * rate))

private fun toDb(v: Double) = 20 * log10(maxOf(v, 1e-12))

/** Feed-forward, soft-kneed, channels linked so the stereo image holds still. */
class CompressorBlock(private val channels: Int, private val rate: Int, private val values: Values) : Block {
    private var env = 0.0

    override fun process(input: FloatArray, output: FloatArray, count: Int) {
        val t = values.number("threshold")
        val r = values.number("ratio")
        val w = values.number("knee")
        val attack = coefficient(values.number("attack"), rate)
        val release = coefficient(values.number("release"), rate)
        val makeup = values.number("makeup")
        for (f in 0 until count) {
            var peak = 0.0
            for (c in 0 until channels) peak = max(peak, abs(input[f * channels + c].toDouble()))
            val over = toDb(peak) - t
            val reduction = when {
                2 * over < -w -> 0.0
                2 * abs(over) <= w -> (1 / r - 1) * (over + w / 2).pow(2) / (2 * w)
                else -> (1 / r - 1) * over
            }
            env = if (reduction < env) attack * env + (1 - attack) * reduction else release * env + (1 - release) * reduction
            val g = 10.0.pow((env + makeup) / 20).toFloat()
            for (c in 0 until channels) output[f * channels + c] = input[f * channels + c] * g
        }
    }
}

/**
 * A brick-wall limiter that looks [lookahead] frames ahead. The gain needed for each sample is
 * min-filtered over the look-ahead window and then averaged over it, so the gain has fully come
 * down by the time the peak arrives, with no step. Output is [lookahead] frames late.
 */
class LimiterBlock(
    private val channels: Int, private val rate: Int,
    private val ceiling: () -> Double, private val releaseMs: () -> Double, val lookahead: Int,
) : Block {
    // Exactly lookahead long: what comes out is lookahead frames old.
    private val delay = Array(channels) { FloatArray(lookahead) }
    private var pos = 0
    // Sliding minimum of the needed gain over the last lookahead + 1 samples: a monotonic queue.
    private val qValue = DoubleArray(lookahead + 2)
    private val qIndex = LongArray(lookahead + 2)
    private var qHead = 0
    private var qSize = 0
    private var n = 0L
    // Running average of that minimum over the last lookahead samples.
    private val avg = DoubleArray(lookahead)
    private var avgSum = lookahead.toDouble()
    private var avgPos = 0
    private var gain = 1.0

    init {
        avg.fill(1.0)
    }

    override fun process(input: FloatArray, output: FloatArray, count: Int) {
        val c = 10.0.pow(ceiling() / 20)
        val release = coefficient(releaseMs(), rate)
        val cap = qValue.size
        for (f in 0 until count) {
            var peak = 0.0
            for (ch in 0 until channels) peak = max(peak, abs(input[f * channels + ch].toDouble()))
            val need = if (peak > c) c / peak else 1.0
            // Push, dropping larger values from the back; drop expired from the front.
            while (qSize > 0 && qValue[(qHead + qSize - 1) % cap] >= need) qSize--
            qValue[(qHead + qSize) % cap] = need
            qIndex[(qHead + qSize) % cap] = n
            qSize++
            while (qIndex[qHead] <= n - lookahead - 1) {
                qHead = (qHead + 1) % cap
                qSize--
            }
            val min = qValue[qHead]
            avgSum += min - avg[avgPos]
            avg[avgPos] = min
            avgPos = (avgPos + 1) % lookahead
            // Every window averaged here contains the sample going out, so this is no more than it needs.
            val target = avgSum / lookahead
            gain = if (target < gain) target else gain + (target - gain) * (1 - release)
            // Out goes the sample from lookahead ago; in goes this one.
            val g = gain.toFloat()
            for (ch in 0 until channels) {
                val line = delay[ch]
                output[f * channels + ch] = line[pos] * g
                line[pos] = input[f * channels + ch]
            }
            pos = (pos + 1) % lookahead
            n++
        }
    }
}

/**
 * Lets sound through above [threshold] and turns the rest down. Looks ahead by the attack time,
 * so it's fully open when a sound starts rather than clipping its front; holds open a while after;
 * then releases. Output is late by the look-ahead.
 */
class GateBlock(private val channels: Int, private val rate: Int, private val values: Values, val lookahead: Int) : Block {
    private val delay = Array(channels) { FloatArray(lookahead) }
    private var pos = 0
    private var sinceLoud = Long.MAX_VALUE / 2
    private var gain = 0.0

    override fun process(input: FloatArray, output: FloatArray, count: Int) {
        val threshold = 10.0.pow(values.number("threshold") / 20)
        val floor = 10.0.pow(-values.number("reduction") / 20)
        val hold = (values.number("hold") / 1000 * rate).toLong()
        val rise = (1 - floor) / lookahead
        val release = coefficient(values.number("release"), rate)
        for (f in 0 until count) {
            var peak = 0.0
            for (c in 0 until channels) peak = max(peak, abs(input[f * channels + c].toDouble()))
            // The sample going out is lookahead old: anything loud since then opens the gate in time.
            sinceLoud = if (peak >= threshold) 0 else sinceLoud + 1
            val open = sinceLoud <= lookahead + hold
            gain = if (open) minOf(1.0, maxOf(gain, floor) + rise) else floor + (gain - floor) * release
            val g = maxOf(gain, floor).toFloat()
            for (c in 0 until channels) {
                val line = delay[c]
                output[f * channels + c] = line[pos] * g
                line[pos] = input[f * channels + c]
            }
            pos = (pos + 1) % lookahead
        }
    }
}

object Compressor : Effect(
    "compressor", R.string.fx_compressor, R.string.fx_compressor_about, R.array.fx_compressor_keywords, Category.Volume,
    listOf(
        NumberParam("threshold", R.string.p_threshold, -60.0, 0.0, -18.0, Units.Decibels),
        NumberParam("ratio", R.string.p_ratio, 1.0, 20.0, 3.0, Units.None, log = true, decimals = 1),
        NumberParam("attack", R.string.p_attack, 0.1, 200.0, 10.0, Units.Milliseconds, log = true),
        NumberParam("release", R.string.p_release, 10.0, 2000.0, 150.0, Units.Milliseconds, log = true, decimals = 0),
        NumberParam("knee", R.string.p_knee, 0.0, 18.0, 6.0, Units.Decibels),
        NumberParam("makeup", R.string.p_makeup, 0.0, 24.0, 3.0, Units.Decibels),
    ),
    listOf(
        Preset(R.string.pr_voice, mapOf("threshold" to -20.0, "ratio" to 3.0, "attack" to 5.0, "release" to 120.0, "knee" to 6.0, "makeup" to 5.0)),
        Preset(R.string.pr_gentle, mapOf("threshold" to -15.0, "ratio" to 2.0, "attack" to 20.0, "release" to 250.0, "knee" to 9.0, "makeup" to 2.0)),
        Preset(R.string.pr_heavy, mapOf("threshold" to -30.0, "ratio" to 8.0, "attack" to 2.0, "release" to 80.0, "knee" to 3.0, "makeup" to 12.0)),
    ),
) {
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?) =
        Streamed(input, input.frames) { CompressorBlock(input.channels, rate, values) }
}

/** Look-ahead for the limiter: 5 ms. */
private fun limiterLookahead(rate: Int) = maxOf(1, rate / 200)

object Limiter : Effect(
    "limiter", R.string.fx_limiter, R.string.fx_limiter_about, R.array.fx_limiter_keywords, Category.Volume,
    listOf(
        NumberParam("ceiling", R.string.p_ceiling, -12.0, 0.0, -1.0, Units.Decibels),
        NumberParam("input", R.string.p_input_gain, 0.0, 24.0, 0.0, Units.Decibels),
        NumberParam("release", R.string.p_release, 10.0, 1000.0, 100.0, Units.Milliseconds, log = true, decimals = 0),
    ),
    listOf(Preset(R.string.pr_louder, mapOf("ceiling" to -1.0, "input" to 6.0, "release" to 80.0))),
) {
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?): Samples {
        val boosted = Mapped(input) { buf, o, _, n ->
            val g = dbToGain(values.number("input"))
            for (i in o until o + n * input.channels) buf[i] *= g
        }
        val look = limiterLookahead(rate)
        return Streamed(boosted, input.frames, latency = look) {
            LimiterBlock(input.channels, rate, { values.number("ceiling") }, { values.number("release") }, look)
        }
    }
}

object Gate : Effect(
    "gate", R.string.fx_gate, R.string.fx_gate_about, R.array.fx_gate_keywords, Category.Volume,
    listOf(
        NumberParam("threshold", R.string.p_threshold, -80.0, -10.0, -45.0, Units.Decibels),
        NumberParam("reduction", R.string.p_reduction, 3.0, 80.0, 30.0, Units.Decibels),
        NumberParam("attack", R.string.p_attack, 0.5, 50.0, 3.0, Units.Milliseconds, log = true),
        NumberParam("hold", R.string.p_hold, 0.0, 1000.0, 100.0, Units.Milliseconds, decimals = 0),
        NumberParam("release", R.string.p_release, 5.0, 2000.0, 150.0, Units.Milliseconds, log = true, decimals = 0),
    ),
    listOf(Preset(R.string.pr_voice, mapOf("threshold" to -45.0, "reduction" to 25.0, "attack" to 3.0, "hold" to 150.0, "release" to 200.0))),
) {
    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?): Samples {
        // The look-ahead is the attack time, fixed when the output's made.
        val look = maxOf(1, (values.number("attack") / 1000 * rate).toInt())
        return Streamed(input, input.frames, latency = look) { GateBlock(input.channels, rate, values, look) }
    }
}

/**
 * Integrated loudness by ITU-R BS.1770-4 / EBU R128, in LUFS: K-weighted, in 400 ms blocks every
 * 100 ms, gated at -70 LUFS and then at 10 LU below the first result. Every channel weighted 1,
 * which is right for mono and stereo. Null if cancelled; negative infinity for silence.
 */
fun loudness(input: Samples, rate: Int, progress: (Float) -> Unit = {}, cancelled: () -> Boolean = { false }): Double? {
    val ch = input.channels
    val filters = Array(ch) { FilterBlock(1) { kWeighting(rate) } }
    val step = rate / 10
    // Mean square per channel, per 100 ms step.
    val steps = ArrayList<DoubleArray>()
    val chunk = 8192
    val buf = FloatArray(chunk * ch)
    val one = FloatArray(chunk)
    val filtered = FloatArray(chunk)
    var acc = DoubleArray(ch)
    var inStep = 0
    var at = 0L
    while (at < input.frames) {
        if (cancelled()) return null
        val n = minOf(input.frames - at, chunk.toLong()).toInt()
        input.read(at, n, buf)
        val sums = Array(ch) { c ->
            for (i in 0 until n) one[i] = buf[i * ch + c]
            filters[c].process(one, filtered, n)
            filtered.copyOf(n)
        }
        for (i in 0 until n) {
            for (c in 0 until ch) acc[c] += sums[c][i].toDouble() * sums[c][i]
            if (++inStep == step) {
                steps += DoubleArray(ch) { acc[it] / step }
                acc = DoubleArray(ch)
                inStep = 0
            }
        }
        at += n
        progress(at.toFloat() / input.frames)
    }
    if (inStep > 0 && steps.size < 4) steps += DoubleArray(ch) { acc[it] / inStep }
    // 400 ms blocks overlapping by 75%: four steps each. Shorter audio is one block.
    val blocks = if (steps.size < 4) listOf(steps.fold(0.0) { s, z -> s + z.sum() } / maxOf(1, steps.size))
    else (0..steps.size - 4).map { b -> (b until b + 4).sumOf { steps[it].sum() } / 4 }
    fun lufs(power: Double) = -0.691 + 10 * log10(power)
    val absolute = blocks.filter { lufs(it) > -70 }
    if (absolute.isEmpty()) return Double.NEGATIVE_INFINITY
    val relative = lufs(absolute.average()) - 10
    val gated = absolute.filter { lufs(it) > relative }
    return lufs(gated.average())
}

/** BS.1770's K-weighting: a high shelf for the head, then a high-pass, for any sample rate. */
private fun kWeighting(rate: Int): List<Biquad> {
    val shelfK = tan(PI * 1681.974450955533 / rate)
    val q1 = 0.7071752369554196
    val vh = 10.0.pow(3.999843853973347 / 20)
    val vb = vh.pow(0.4996667741545416)
    val a0 = 1 + shelfK / q1 + shelfK * shelfK
    val shelf = Biquad(
        (vh + vb * shelfK / q1 + shelfK * shelfK) / a0, 2 * (shelfK * shelfK - vh) / a0, (vh - vb * shelfK / q1 + shelfK * shelfK) / a0,
        2 * (shelfK * shelfK - 1) / a0, (1 - shelfK / q1 + shelfK * shelfK) / a0,
    )
    val k = tan(PI * 38.13547087602444 / rate)
    val q2 = 0.5003270373238773
    val d = 1 + k / q2 + k * k
    val highPass = Biquad(1.0, -2.0, 1.0, 2 * (k * k - 1) / d, (1 - k / q2 + k * k) / d)
    return listOf(shelf, highPass)
}

object LoudnessNormalize : Effect(
    "loudness", R.string.fx_loudness, R.string.fx_loudness_about, R.array.fx_loudness_keywords, Category.Volume,
    listOf(
        NumberParam("target", R.string.p_target, -36.0, -6.0, -16.0, Units.Lufs),
        ToggleParam("limit", R.string.p_limit_peaks, true),
    ),
    listOf(
        Preset(R.string.pr_podcast, mapOf("target" to -16.0)),
        Preset(R.string.pr_broadcast, mapOf("target" to -23.0)),
        Preset(R.string.pr_streaming, mapOf("target" to -14.0)),
    ),
) {
    override val analyses = true

    override fun analyse(input: Samples, rate: Int, values: Values, progress: (Float) -> Unit, cancelled: () -> Boolean) =
        loudness(input, rate, progress, cancelled)

    override fun info(analysis: Any?, rate: Int, channels: Int): Info? {
        val l = analysis as? Double ?: return null
        return if (l.isInfinite()) Info(R.string.info_silent) else Info(R.string.info_lufs, l)
    }

    override fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any?): Samples {
        val measured = analysis as? Double ?: return input
        if (measured.isInfinite()) return input
        val gained = Mapped(input) { buf, o, _, n ->
            val g = dbToGain(values.number("target") - measured)
            for (i in o until o + n * input.channels) buf[i] *= g
        }
        if (!values.toggle("limit")) return gained
        // Bringing quiet audio up can push peaks over: catch them at -1 dB.
        val look = limiterLookahead(rate)
        return Streamed(gained, input.frames, latency = look) { LimiterBlock(input.channels, rate, { -1.0 }, { 100.0 }, look) }
    }
}
