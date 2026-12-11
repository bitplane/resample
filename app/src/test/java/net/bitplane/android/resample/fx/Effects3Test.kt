package net.bitplane.android.resample.fx

import net.bitplane.android.resample.audio.Document
import net.bitplane.android.resample.audio.Encoding
import net.bitplane.android.resample.audio.Samples
import net.bitplane.android.resample.audio.Store
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

class Effects3Test {
    @get:Rule val tmp = TemporaryFolder()
    private val rate = 48000

    private fun doc(data: FloatArray, channels: Int = 1) =
        Document.of(Store(tmp.root).writer(channels, rate, Encoding.F32).apply { write(data, data.size / channels) }.finish())
    private fun range(data: FloatArray, channels: Int = 1) = doc(data, channels).let { Range(it, 0, it.frames) }
    private fun Samples.all() = FloatArray((frames * channels).toInt()).also { read(0, frames.toInt(), it) }
    private fun sine(hz: Double, frames: Int, amp: Double = 0.5) = FloatArray(frames) { (amp * sin(2 * PI * hz * it / rate)).toFloat() }
    private fun values(e: Effect, vararg set: Pair<String, Double>) = Values(e).also { v -> set.forEach { (k, x) -> v[k] = x } }
    private fun rms(x: FloatArray, from: Int = 0, to: Int = x.size) = sqrt((from until to).sumOf { x[it].toDouble() * x[it] } / (to - from))
    private fun db(x: Double) = 20 * log10(x)
    private fun gen(e: Effect, frames: Long, v: Values, channels: Int = 1) = e.output(Padded(Empty(channels), frames), rate, v, 0).all()

    /** The level of [hz] in [x], by Goertzel, as an amplitude. */
    private fun tone(x: FloatArray, hz: Double, from: Int = 0, to: Int = x.size, step: Int = 1, offset: Int = 0): Double {
        val k = 2 * cos(2 * PI * hz / rate)
        var s1 = 0.0
        var s2 = 0.0
        var count = 0
        var i = from
        while (i < to) {
            val s = x[i * step + offset] + k * s1 - s2
            s2 = s1; s1 = s; count++; i++
        }
        return 2 * sqrt(maxOf(0.0, s1 * s1 + s2 * s2 - k * s1 * s2)) / count
    }

    @Test fun modulationEffectsKeepTheLevelRoughlyAndStayBounded() {
        val input = sine(330.0, 2 * rate)
        for (e in listOf(Chorus, Flanger, Phaser, Vibrato, WahWah)) {
            val out = e.output(range(input), rate, Values(e), 0).all()
            assertTrue("${e.id} bounded", out.all { abs(it) < 2f })
            val change = db(rms(out, rate / 2, 2 * rate) / rms(input, rate / 2, 2 * rate))
            assertTrue("${e.id} level change $change dB", change > -12 && change < 6)
            assertTrue("${e.id} changes something", out.indices.any { abs(out[it] - input[it]) > 0.01f })
        }
    }

    @Test fun tremoloPulsesTheLevel() {
        val ones = FloatArray(rate) { 1f }
        val out = Tremolo.output(range(ones), rate, values(Tremolo, "rate" to 4.0, "depth" to 100.0), 0).all()
        assertEquals(0.0, out.min().toDouble(), 0.01)
        assertEquals(1.0, out.max().toDouble(), 0.01)
    }

    @Test fun vibratoBendsThePitchAroundItsCentre() {
        val out = Vibrato.output(range(sine(1000.0, 2 * rate)), rate, values(Vibrato, "rate" to 5.0, "depth" to 1.0), 0).all()
        // Over whole cycles of the wobble, the average pitch is unchanged.
        val crossings = (rate until 2 * rate).count { out[it - 1] < 0 && out[it] >= 0 }
        assertEquals(1000.0, crossings.toDouble(), 10.0)
    }

    @Test fun ringModulatorMakesSidebands() {
        val out = RingModulator.output(range(sine(1000.0, rate)), rate, values(RingModulator, "freq" to 200.0, "mix" to 100.0), 0).all()
        assertTrue(tone(out, 800.0) > 0.1 && tone(out, 1200.0) > 0.1)
        assertTrue(tone(out, 1000.0) < 0.01)
    }

    @Test fun robotVoiceKeepsTheLevelAndTakesThePitchFromTheCarrier() {
        // A "voice": noise shaped by a slow envelope.
        val r = Random(2)
        val voice = FloatArray(2 * rate) { i -> ((r.nextFloat() * 2 - 1) * 0.3 * (0.5 + 0.5 * sin(2 * PI * 3 * i / rate))).toFloat() }
        val out = RobotVoice.output(range(voice), rate, values(RobotVoice, "pitch" to 150.0), 0).all()
        val change = db(rms(out, rate / 2, 2 * rate) / rms(voice, rate / 2, 2 * rate))
        assertTrue("level change $change dB", abs(change) < 9)
        // Harmonics of the carrier, not noise: 150 Hz's harmonics stand well above the gaps between.
        assertTrue(tone(out, 1050.0, rate / 2, 2 * rate) > 4 * tone(out, 1125.0, rate / 2, 2 * rate))
    }

    @Test fun distortionAddsHarmonicsAndStaysBounded() {
        val input = sine(200.0, rate, 0.5)
        for (type in 0..3) {
            val out = Distortion.output(range(input), rate, values(Distortion, "type" to type.toDouble(), "drive" to 20.0, "level" to 0.0, "tone" to 20000.0), 0).all()
            assertTrue(out.all { abs(it) <= 1.01f })
            assertTrue("type $type", tone(out, 600.0, rate / 4, rate) > 0.02)
        }
    }

    @Test fun bitcrushQuantisesAndHolds() {
        val input = sine(100.0, rate, 0.9)
        val out = Bitcrush.output(range(input), rate, values(Bitcrush, "bits" to 3.0, "downsample" to 8.0, "mix" to 100.0), 0).all()
        // Three bits: at most 2^3 + 1 distinct levels.
        assertTrue(out.toSet().size <= 9)
        // Held for 8 frames at a time.
        for (i in 0 until 800 step 8) for (j in 1 until 8) assertEquals(out[i], out[i + j], 0f)
    }

    @Test fun clipFixRebuildsFlattenedPeaks() {
        // Clipped at 0.75 of a 0.9 sine (about a sixth of each half-wave flattened), with a little noise.
        val r = Random(4)
        val clean = FloatArray(rate / 2) { (0.9 * sin(2 * PI * 300 * it / rate) + 0.002 * (r.nextFloat() - 0.5)).toFloat() }
        val clipped = FloatArray(clean.size) { clean[it].coerceIn(-0.75f, 0.75f) }
        val out = ClipFix.output(range(clipped), rate, values(ClipFix, "threshold" to 99.0, "reduce" to 0.0), 0).all()
        assertTrue("peak ${out.max()}", out.max() > 0.84f)
        val before = rms(FloatArray(clean.size) { clean[it] - clipped[it] })
        val after = rms(FloatArray(clean.size) { clean[it] - out[it] })
        assertTrue("error $before to $after", after < before / 2)
    }

    @Test fun clicksComeOutAndCleanAudioIsLeftAlone() {
        val clean = sine(440.0, rate, 0.3)
        val clicky = clean.copyOf()
        for (at in listOf(5000, 17000, 30000, 41000)) {
            clicky[at] += 0.8f
            clicky[at + 1] -= 0.5f
        }
        val out = ClickRemoval.output(range(clicky), rate, Values(ClickRemoval), 0).all()
        for (at in listOf(5000, 17000, 30000, 41000)) assertEquals("click at $at", clean[at], out[at], 0.05f)
        val untouched = ClickRemoval.output(range(clean), rate, Values(ClickRemoval), 0).all()
        val worst = clean.indices.maxBy { abs(clean[it] - untouched[it]) }
        assertTrue("changed at $worst", abs(clean[worst] - untouched[worst]) < 1e-6f)
    }

    @Test fun repairFillsAGap() {
        val clean = sine(500.0, rate / 2, 0.5)
        val broken = clean.copyOf()
        for (i in 10000 until 10200) broken[i] = 0f
        val d = doc(broken)
        val gap = Range(d, 10000, 10200)
        val filled = Repair.output(gap, rate, Values(Repair), 0, Repair.analyse(gap, rate, Values(Repair), {}, { false })).all()
        val err = rms(FloatArray(200) { filled[it] - clean[10000 + it] })
        assertTrue("error $err", err < 0.02)
    }

    @Test fun repeatInvertAndFades() {
        val input = FloatArray(100) { it / 100f }
        val rep = Repeat.output(range(input), rate, values(Repeat, "times" to 3.0), 0).all()
        assertEquals(300, rep.size)
        assertEquals(input[42], rep[242], 0f)
        val inv = Invert.output(range(input), rate, Values(Invert), 0).all()
        assertEquals(-input[50], inv[50], 0f)
        val ones = FloatArray(1000) { 1f }
        val fade = AdjustableFade.output(range(ones), rate, values(AdjustableFade, "from" to 100.0, "to" to 0.0, "shape" to 2.0), 0).all()
        assertEquals(1f, fade.first(), 1e-6f)
        assertEquals(0f, fade.last(), 1e-6f)
        // Even in loudness: halfway through is halfway in decibels, -30 dB, not half the level.
        assertEquals(-30.0, db(fade[500].toDouble()), 1.0)
        val studio = StudioFadeOut.output(range(sine(5000.0, rate)), rate, Values(StudioFadeOut), 0).all()
        assertTrue(rms(studio, rate - 2000, rate) < 0.001)
    }

    @Test fun paulstretchStretchesAndKeepsTheLevel() {
        val input = sine(440.0, rate / 2)
        val out = Paulstretch.output(range(input), rate, values(Paulstretch, "stretch" to 4.0, "window" to 0.1), 0).all()
        assertEquals(2 * rate, out.size)
        assertEquals(rms(input), rms(out, rate / 2, rate + rate / 2), 0.1)
        // Still mostly 440 Hz.
        assertTrue(tone(out, 440.0, rate / 2, rate + rate / 2) > 3 * tone(out, 600.0, rate / 2, rate + rate / 2))
    }

    @Test fun chirpSweepsFromStartToEnd() {
        val out = gen(Chirp, 2L * rate, values(Chirp, "from" to 200.0, "to" to 2000.0, "level" to 0.0, "curve" to 1.0))
        val start = (0 until rate / 10).count { out[it] < 0 && out[it + 1] >= 0 }
        val end = (2 * rate - rate / 10 until 2 * rate - 1).count { out[it] < 0 && out[it + 1] >= 0 }
        assertEquals(24.5, start.toDouble(), 1.0)
        assertEquals(195.5, end.toDouble(), 1.0)
    }

    @Test fun dtmfDialsTheRightTones() {
        val v = Values(Dtmf).also { it.setText("digits", "5#") }
        assertEquals(rate * 0.3, Dtmf.fixedLength(v, rate).toDouble(), 1.0)
        val out = gen(Dtmf, Dtmf.fixedLength(v, rate), v)
        // 5 is 770 + 1336 Hz; # is 941 + 1477 Hz.
        val five = 0 until (0.1 * rate).toInt()
        assertTrue(tone(out, 770.0, five.first, five.last) > 0.1 && tone(out, 1336.0, five.first, five.last) > 0.1)
        assertTrue(tone(out, 941.0, five.first, five.last) < 0.02)
        val hash = (0.2 * rate).toInt() until (0.3 * rate).toInt()
        assertTrue(tone(out, 941.0, hash.first, hash.last) > 0.1 && tone(out, 1477.0, hash.first, hash.last) > 0.1)
    }

    @Test fun metronomeTicksOnTheBeat() {
        val out = gen(Metronome, 2L * rate, values(Metronome, "bpm" to 120.0, "sound" to 1.0, "level" to 0.0))
        // Four beats in two seconds at 120: sound at each, silence between.
        for (b in 0 until 4) {
            val at = b * rate / 2
            assertTrue(rms(out, at, at + 500) > 0.1)
            assertTrue(rms(out, at + rate / 4, at + rate / 4 + 500) < 0.001)
        }
    }

    @Test fun generatorsMixWhenAsked() {
        val v = values(Chirp, "how" to 1.0)
        assertEquals(1, v.choice("how"))
        assertTrue(Chirp.shows(Chirp.params.first { it.id == "how" }, selection = true))
        assertTrue(!Chirp.shows(Chirp.params.first { it.id == "duration" }, selection = true))
    }

    @Test fun thoroughClipFixRebuildsHeavyClippingAndLeavesTheRestAlone() {
        val clean = FloatArray(rate / 2) { i ->
            val t = i.toDouble() / rate
            (0.4 * sin(2 * PI * 220 * t) + 0.3 * sin(2 * PI * 330 * t + 1) + 0.2 * sin(2 * PI * 550 * t + 2)).toFloat()
        }
        val clipped = FloatArray(clean.size) { clean[it].coerceIn(-0.55f, 0.55f) }
        val v = values(ClipFix, "threshold" to 99.0, "reduce" to 0.0, "method" to 1.0)
        val out = ClipFix.output(range(clipped), rate, v, 0).all()
        val before = rms(FloatArray(clean.size) { clean[it] - clipped[it] })
        val after = rms(FloatArray(clean.size) { clean[it] - out[it] })
        assertTrue("error $before to $after", after < before / 3)
        // What wasn't clipped is as it was.
        val worst = clean.indices.filter { abs(clipped[it]) < 0.54f }.maxOf { abs(out[it] - clipped[it]) }
        assertTrue("unclipped changed by $worst", worst < 1e-5f)
    }

    @Test fun reverbIsReducedAndTheDirectSoundKept() {
        val r = 16000
        val random = Random(3)
        // Bursts of noise, 60 ms every half second, in a room ringing on for 0.4 s.
        val dry = FloatArray(4 * r)
        val burst = r * 60 / 1000
        val starts = (0 until 8).map { it * r / 2 }
        for (s in starts) for (i in 0 until burst) dry[s + i] = (random.nextDouble(-0.3, 0.3)).toFloat()
        val decay = 6.9 / (0.4 * r)
        val h = DoubleArray(r / 2)
        h[0] = 1.0
        for (n in r / 200 until h.size) h[n] = random.nextDouble(-1.0, 1.0) * kotlin.math.exp(-decay * n)
        // As much reverb as direct sound.
        val tailEnergy = (1 until h.size).sumOf { h[it] * h[it] }
        for (n in 1 until h.size) h[n] /= sqrt(tailEnergy)
        val wet = FloatArray(dry.size)
        for (i in dry.indices) if (dry[i] != 0f) for (n in h.indices) if (i + n < wet.size) wet[i + n] += (dry[i] * h[n]).toFloat()

        val d = Document.of(Store(tmp.root).writer(1, r, Encoding.F32).apply { write(wet, wet.size) }.finish())
        val input = Range(d, 0, d.frames)
        val v = Values(Dereverb)
        val filters = Dereverb.analyse(input, r, v, {}, { false })
        val out = Dereverb.output(input, r, v, 0, filters).all()
        fun energy(x: FloatArray, ranges: List<IntRange>) = ranges.sumOf { range -> range.sumOf { x[it].toDouble() * x[it] } }
        // Skip the first burst: there's nothing before it to learn the room from in the stream.
        val later = starts.drop(1)
        val tails = later.map { it + burst + r * 80 / 1000 until it + r * 2 / 5 }
        val bursts = later.map { it + r / 100 until it + burst - r / 100 }
        val tailDrop = 10 * log10(energy(out, tails) / energy(wet, tails))
        val burstDrop = 10 * log10(energy(out, bursts) / energy(wet, bursts))
        assertTrue("tails down $tailDrop dB", tailDrop < -10)
        assertTrue("bursts down $burstDrop dB", burstDrop > -3)
    }
}
