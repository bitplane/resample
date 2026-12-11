package net.bitplane.android.resample

import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.bitplane.android.resample.audio.Source
import net.bitplane.android.resample.audio.Store
import net.bitplane.android.resample.fx.Range
import net.bitplane.android.resample.audio.Document
import net.bitplane.android.resample.io.ExportFormat
import net.bitplane.android.resample.io.ExportOptions
import net.bitplane.android.resample.io.Exporter
import net.bitplane.android.resample.render.Render
import net.bitplane.android.resample.render.Speeds
import net.bitplane.android.resample.io.Importer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * The platform's codecs, on a real phone: a click at exactly one second, through each encoder and
 * decoder, to see where it comes out.
 */
@RunWith(AndroidJUnit4::class)
class CodecTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val testContext = InstrumentationRegistry.getInstrumentation().context
    private val dir = File(context.cacheDir, "codec-test").apply { deleteRecursively(); mkdirs() }
    private val store = Store(File(dir, "sources"))
    private val importer = Importer(context, store)

    private val click = 48000

    private fun reference(): Source {
        val data = FloatArray(96000)
        for (i in 0 until 240) data[click + i] = (0.8 * sin(2 * PI * 1000 * i / 48000)).toFloat()
        return store.writer(1, 48000, net.bitplane.android.resample.audio.Encoding.F32).apply { write(data, data.size) }.finish()
    }

    private fun import(file: File): Source {
        val ex = android.media.MediaExtractor()
        runCatching {
            ex.setDataSource(file.path)
            for (i in 0 until ex.trackCount) Log.i("CodecTest", "${file.name} track $i: ${ex.getTrackFormat(i)}")
        }
        ex.release()
        return importer.import(Uri.fromFile(file), {}, { false })
    }

    /** Where the click starts in [s], in frames at 48 kHz. */
    private fun onset(s: Source): Long {
        val buf = FloatArray(s.frames.toInt() * s.channels)
        s.read(0, s.frames.toInt(), buf)
        val first = buf.indexOfFirst { abs(it) > 0.1f }
        return first.toLong() / s.channels * 48000 / s.sampleRate
    }

    private fun asset(name: String) = File(dir, name).also { f ->
        testContext.assets.open(name).use { input -> f.outputStream().use { input.copyTo(it) } }
    }

    private fun report(what: String, s: Source) {
        Log.i("CodecTest", "$what: ${s.sampleRate} Hz, ${s.channels} ch, ${s.frames} frames, click at ${onset(s)} (sent at $click)")
    }

    /** Lossy codecs smear the edge a little: within a few frames, and the length exact or nearly. */
    private fun close(what: String, s: Source, extra: Int = 2) {
        report(what, s)
        assertTrue("$what click at ${onset(s)}", abs(onset(s) - click) <= 4)
        assertTrue("$what is ${s.frames} frames", s.frames - 96000 in -2..extra)
    }

    @Test fun ffmpegMp3() = close("mp3 from ffmpeg", import(asset("click.mp3")))

    @Test fun ffmpegAac() = close("aac from ffmpeg", import(asset("click.m4a")))

    @Test fun ffmpegOpus() = close("opus from ffmpeg", import(asset("click.opus")))

    private fun roundTrip(format: ExportFormat, options: ExportOptions): Source {
        val ref = reference()
        val file = File(dir, "out.${format.extension}")
        Render("test", 48000, Speeds()) { Range(Document.of(ref), 0, ref.frames) }.use { Exporter.export(it, 48000, options, file, {}, { false }) }
        assertTrue(file.length() > 0)
        return import(file)
    }

    @Test fun exportAac() {
        val back = roundTrip(ExportFormat.M4a, ExportOptions(ExportFormat.M4a, kbps = 128))
        assertEquals(48000, back.sampleRate)
        // The platform's MP4 muxer can't mark the encoder's end padding: up to a block extra.
        close("our aac", back, extra = 1024)
    }

    @Test fun exportOpus() {
        assumeTrue(Build.VERSION.SDK_INT >= 29)
        val back = roundTrip(ExportFormat.Opus, ExportOptions(ExportFormat.Opus, kbps = 96))
        close("our opus", back)
    }

    @Test fun exportFlacAndWavAreExact() {
        for (f in listOf(ExportFormat.Flac, ExportFormat.Wav)) {
            val back = roundTrip(f, ExportOptions(f, bits = 24))
            report("our ${f.name}", back)
            assertEquals(96000L, back.frames)
            // The burst's first sample is sin(0) = 0, so it's found one frame in.
            assertEquals(click + 1L, onset(back))
        }
    }
}
