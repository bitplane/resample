package net.bitplane.android.resample.fx

import net.bitplane.android.resample.audio.Document
import net.bitplane.android.resample.audio.Encoding
import net.bitplane.android.resample.audio.Samples
import net.bitplane.android.resample.audio.Store
import net.bitplane.android.resample.audio.readsAnywhere
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random

/**
 * What every effect in [Effects.all] must do, so rendering can rely on it: a new effect is held to
 * this the moment it's listed. Failures name the effect.
 *
 * - Output is the same however it's read: in any sized pieces, by independent copies. Rendering
 *   reads in chunks, starts streams again, and gives each worker its own copy.
 * - Output that says it can be read from anywhere reads the same in any order, so it can be
 *   rendered in parallel.
 * - It's as long as it says, and silent outside that.
 * - Measuring can be cancelled, stops soon when it is, and reports progress from 0 to 1 that only
 *   goes up.
 */
class EffectContractTest {
    @get:Rule val tmp = TemporaryFolder()

    private val rate = 16000
    private val seconds = 3

    private fun input(channels: Int): Range {
        val r = Random(7)
        val n = rate * seconds
        val data = FloatArray(n * channels) { i ->
            val f = i / channels
            val c = i % channels
            // Tones, noise, a gap and a few loud clipped bursts, for every kind of effect to find something.
            val tone = 0.3 * sin(2 * PI * (220.0 + 110 * c) * f / rate) + 0.1 * sin(2 * PI * 3000.0 * f / rate)
            val gap = if (f in n / 2 until n / 2 + rate / 4) 0.0 else 1.0
            val burst = if (f % (rate / 2) < 200) 0.9 else 0.0
            ((tone + (r.nextFloat() - 0.5) * 0.05 + burst * sin(2 * PI * 500.0 * f / rate)) * gap).toFloat().coerceIn(-0.8f, 0.8f)
        }
        val doc = Document.of(Store(tmp.root).writer(channels, rate, Encoding.F32).apply { write(data, n) }.finish())
        // A selection inside the document, so effects that look past it have something there.
        return Range(doc, rate / 10L, doc.frames - rate / 10)
    }

    /** What each effect needs before it makes output, as the editor would get it. */
    private fun prepare(e: Effect, input: Range, v: Values): Any? = when {
        e.learns -> e.learn(Range(input.doc, 0, rate / 2L), rate) { false }
        e.analyses -> e.analyse(input, rate, v, {}, { false })
        else -> null
    }

    private fun outputOf(e: Effect, input: Range, v: Values, analysis: Any?): Samples {
        val i = if (e.kind == Kind.Generate) Padded(Empty(input.channels), e.fixedLength(v, rate) ?: input.frames) else input
        return e.output(i, rate, v, if (e.hasTail) e.tail(v, rate) else 0, analysis)
    }

    /** All of [s], read in pieces of the sizes [sizes] gives, in order. */
    private fun readAll(s: Samples, sizes: () -> Int): FloatArray {
        val out = FloatArray((s.frames * s.channels).toInt())
        var at = 0L
        while (at < s.frames) {
            val n = minOf(sizes().toLong(), s.frames - at).toInt()
            val buf = FloatArray(n * s.channels)
            s.read(at, n, buf)
            buf.copyInto(out, (at * s.channels).toInt())
            at += n
        }
        return out
    }

    private fun differs(a: FloatArray, b: FloatArray): String? {
        if (a.size != b.size) return "lengths ${a.size} and ${b.size}"
        for (i in a.indices) if (abs(a[i] - b[i]) > 1e-5f) return "sample $i: ${a[i]} and ${b[i]}"
        return null
    }

    private fun eachEffect(check: (Effect, Int) -> String?) {
        val failures = ArrayList<String>()
        for (e in Effects.all) for (channels in listOf(1, 2)) {
            val problem = runCatching { check(e, channels) }.getOrElse { "threw $it" }
            if (problem != null) failures += "${e.id} ($channels ch): $problem"
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    @Test fun outputIsTheSameHoweverItIsRead() = eachEffect { e, channels ->
        val input = input(channels)
        val v = Values(e)
        val analysis = prepare(e, input, v)
        val whole = readAll(outputOf(e, input, v, analysis)) { Int.MAX_VALUE / 4 }
        val r = Random(3)
        val pieces = readAll(outputOf(e, input, v, analysis)) { 1 + r.nextInt(5000) }
        val chunks = readAll(outputOf(e, input, v, analysis)) { 8192 }
        differs(whole, pieces)?.let { "in odd pieces, $it" } ?: differs(whole, chunks)?.let { "in chunks, $it" }
    }

    @Test fun outputReadFromAnywhereIsTheSameInAnyOrder() = eachEffect { e, channels ->
        val input = input(channels)
        val v = Values(e)
        val analysis = prepare(e, input, v)
        val out = outputOf(e, input, v, analysis)
        if (!readsAnywhere(out)) return@eachEffect null
        val want = readAll(outputOf(e, input, v, analysis)) { 4096 }
        val got = FloatArray(want.size)
        val n = 3000
        val starts = (0 until out.frames step n.toLong()).shuffled(Random(5))
        for (s in starts) {
            val m = minOf(n.toLong(), out.frames - s).toInt()
            val buf = FloatArray(m * out.channels)
            out.read(s, m, buf)
            buf.copyInto(got, (s * out.channels).toInt())
        }
        differs(want, got)?.let { "out of order, $it" }
    }

    @Test fun outputIsSilentOutsideItsLength() = eachEffect { e, channels ->
        val input = input(channels)
        val v = Values(e)
        val out = outputOf(e, input, v, prepare(e, input, v))
        if (out.frames <= 0) return@eachEffect "no output"
        if (e.kind == Kind.Process && out.frames != input.frames + (if (e.hasTail) e.tail(v, rate) else 0)) {
            return@eachEffect "${out.frames} frames from ${input.frames}"
        }
        val buf = FloatArray(200 * out.channels) { 9f }
        out.read(out.frames - 100, 200, buf)
        val after = (100 * out.channels until buf.size).firstOrNull { buf[it] != 0f }
        val before = FloatArray(100 * out.channels) { 9f }.also { out.read(-100, 100, it) }.indexOfFirst { it != 0f }
        when {
            after != null -> "sample after the end isn't silent"
            before >= 0 -> "sample before the start isn't silent"
            else -> null
        }
    }

    @Test fun measuringCanBeCancelledAndReportsProgress() = eachEffect { e, channels ->
        if (!e.analyses) return@eachEffect null
        val input = input(channels)
        val v = Values(e)
        val seen = ArrayList<Float>()
        e.analyse(input, rate, v, { synchronized(seen) { seen += it } }, { false })
        val bad = seen.zipWithNext().firstOrNull { (a, b) -> b < a }
        val t0 = System.nanoTime()
        val cancelled = e.analyse(input, rate, v, {}, { true })
        val took = (System.nanoTime() - t0) / 1e9
        when {
            seen.any { it < 0 || it > 1 } -> "progress out of 0 to 1: $seen"
            bad != null -> "progress went back: $bad"
            cancelled != null -> "carried on when cancelled"
            took > 0.5 -> "took ${"%.2f".format(took)} s to stop"
            else -> null
        }
    }
}
