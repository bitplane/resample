package net.bitplane.android.resample.fx

import androidx.annotation.ArrayRes
import androidx.annotation.StringRes
import net.bitplane.android.resample.R
import net.bitplane.android.resample.audio.Samples
import java.util.concurrent.ConcurrentHashMap

/** The effects browser's top level. */
enum class Category(@StringRes val label: Int) {
    Volume(R.string.cat_volume),
    TimePitch(R.string.cat_time_pitch),
    Filter(R.string.cat_filter),
    Space(R.string.cat_space),
    Modulation(R.string.cat_modulation),
    Distortion(R.string.cat_distortion),
    Repair(R.string.cat_repair),
    Channels(R.string.cat_channels),
    Generate(R.string.cat_generate),
}

/** What an effect does to the document. */
enum class Kind {
    /** Changes the selection in place. May ring on past its end (a tail). */
    Process,
    /** Changes the selection's length, like speed. */
    Resize,
    /** Makes new audio, at the cursor or over the selection. */
    Generate,
    /** Changes the whole document's format: channels or sample rate. */
    Format,
}

/** Units for number parameters. Symbols that read the same in every language. */
enum class Units(val symbol: String) {
    None(""), Percent("%"), Decibels("dB"), Seconds("s"), Milliseconds("ms"), Hertz("Hz"), Semitones("st"), Lufs("LUFS"),
}

sealed class Param(val id: String, @StringRes val label: Int)

/** A number, slid between [min] and [max]; on a log scale if [log] (frequencies, times). */
class NumberParam(
    id: String, label: Int,
    val min: Double, val max: Double, val default: Double,
    val unit: Units = Units.None, val log: Boolean = false, val decimals: Int = 1,
) : Param(id, label)

/** One of [options], each a string resource. */
class ChoiceParam(id: String, label: Int, val options: List<Int>, val default: Int = 0) : Param(id, label)

class ToggleParam(id: String, label: Int, val default: Boolean) : Param(id, label)

/** Some text, like the digits for DTMF. Only [allowed] characters are kept. */
class TextParam(id: String, label: Int, val default: String, val allowed: String) : Param(id, label)

/** A named set of values. */
class Preset(@StringRes val name: Int, val values: Map<String, Double>)

/**
 * An effect's current settings. Read by the audio as it plays, so a slider moved during preview
 * is heard on the next block.
 */
class Values(val effect: Effect) {
    private val map = ConcurrentHashMap<String, Double>()
    private val texts = ConcurrentHashMap<String, String>()

    /** Bumped on every change, for things that redraw when values change. */
    @Volatile var version = 0
        private set

    init {
        reset()
    }

    fun reset() {
        for (p in effect.params) when (p) {
            is NumberParam -> map[p.id] = p.default
            is ChoiceParam -> map[p.id] = p.default.toDouble()
            is ToggleParam -> map[p.id] = if (p.default) 1.0 else 0.0
            is TextParam -> texts[p.id] = p.default
        }
        version++
    }

    fun number(id: String) = map[id] ?: error("No $id in ${effect.id}")
    fun text(id: String) = texts[id] ?: error("No $id in ${effect.id}")

    fun setText(id: String, value: String) {
        texts[id] = value
        version++
    }
    fun choice(id: String) = number(id).toInt()
    fun toggle(id: String) = number(id) != 0.0

    operator fun set(id: String, value: Double) {
        map[id] = value
        version++
    }

    fun apply(preset: Preset) {
        map.putAll(preset.values)
        version++
    }

    fun snapshot(): Map<String, Double> = HashMap(map)

    /** Everything set, numbers and text, to compare. */
    fun state(): Any = listOf(snapshot(), HashMap(texts))

    /** Whether [other] has the same settings for the same effect. */
    fun sameAs(other: Values) = effect === other.effect && state() == other.state()

    /** An independent copy, for rendering while the sliders keep moving. */
    fun copy() = Values(effect).also { c ->
        c.map.putAll(map)
        c.texts.putAll(texts)
    }
}

/**
 * An effect: how it's presented ([name], [about], [keywords], [category], [params], [presets])
 * and what it does ([output]). Adding one means writing its DSP and this declaration; the
 * browser, search and panel are made from it.
 */
abstract class Effect(
    val id: String,
    @StringRes val name: Int,
    @StringRes val about: Int,
    @ArrayRes val keywords: Int,
    val category: Category,
    val params: List<Param> = emptyList(),
    val presets: List<Preset> = emptyList(),
) {
    open val kind = Kind.Process

    /** Whether it rings on past the selection, so offers "let the tail ring on". */
    open val hasTail = false

    /** Frames of tail it makes with [values] at [rate]. */
    open fun tail(values: Values, rate: Int): Long = 0

    /** Whether the panel shows [p], given whether there's a selection. */
    open fun shows(p: Param, selection: Boolean) = true

    /** Whether the panel shows [p], given the selection and the other settings. */
    open fun shows(p: Param, selection: Boolean, values: Values) = shows(p, selection)

    /** The document's sample rate after a [Kind.Format] effect. */
    open fun outRate(inRate: Int, values: Values) = inRate

    /**
     * The processed audio: [input] (the selection) changed, plus [tail] frames of ring-on, read
     * mostly from start to end. Generators get silence as long as they should make. [analysis] is
     * what [analyse] or [learn] found. Each call makes an independent output, so preview and
     * rendering don't share state.
     */
    abstract fun output(input: Samples, rate: Int, values: Values, tail: Long, analysis: Any? = null): Samples

    /** Whether [analyse] must run over the input before there's any output, like measuring loudness. */
    open val analyses = false

    /** What [analyse]'s result depends on besides the input; it runs again when this changes. */
    open fun analysisKey(values: Values): Any = Unit

    /** Measures [input], in the background, calling [progress] with 0 to 1. Null if cancelled. */
    open fun analyse(input: Samples, rate: Int, values: Values, progress: (Float) -> Unit, cancelled: () -> Boolean): Any? = null

    /** Whether the effect needs something learned first, from a selection the user picks: a noise sample. */
    open val learns = false

    /** Learns from [input]. */
    open fun learn(input: Samples, rate: Int, cancelled: () -> Boolean): Any? = null

    /** A line about the input, from what was measured or learned: "Now −23.1 LUFS". */
    open fun info(analysis: Any?, rate: Int, channels: Int): Info? = null

    /**
     * Whether the number parameters are bands to show side by side as vertical sliders, like a
     * graphic equaliser's, rather than as rows.
     */
    open val bands = false

    /** The gain in dB at [hz], for drawing a frequency response; null if it doesn't have one. */
    open fun response(values: Values, rate: Int, hz: Double): Double? = null

    /** For generators whose length comes from their settings (DTMF digits): that length. */
    open fun fixedLength(values: Values, rate: Int): Long? = null
}

/** A line of text: a string resource and its arguments. */
class Info(@StringRes val format: Int, vararg val args: Any)
