package net.bitplane.android.resample.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ProjectTest {
    @get:Rule val tmp = TemporaryFolder()

    private val store by lazy { Store(tmp.root) }

    /** A document of [channels] channels holding [data], interleaved. */
    private fun doc(channels: Int, vararg data: Float, rate: Int = 48000) =
        Document.of(store.writer(channels, rate, Encoding.F32).apply { write(data, data.size / channels) }.finish())

    private fun Samples.all(): FloatArray = FloatArray((frames * channels).toInt()).also { read(0, frames.toInt(), it) }

    @Test fun oneTrackAsItIsIsItsOwnMix() {
        val d = doc(2, 0.1f, 0.2f, 0.3f, 0.4f)
        assertSame(d, Project.of(d).mix())
    }

    @Test fun aStereoPairPannedHardLeftAndRightIsTheOriginal() {
        val left = doc(1, 0.1f, 0.3f, -0.5f)
        val right = doc(1, 0.2f, -0.4f, 0.6f)
        val p = Project(listOf(Track(0, left, pan = -1.0), Track(1, right, pan = 1.0)))
        assertEquals(2, p.mixChannels)
        assertArrayEquals(floatArrayOf(0.1f, 0.2f, 0.3f, -0.4f, -0.5f, 0.6f), p.mix().all(), 0f)
    }

    @Test fun panIsABalanceWithTheCentreAtFullLevel() {
        val mono = doc(1, 0.8f)
        // Centred: full level both sides.
        assertArrayEquals(floatArrayOf(0.8f, 0.8f), Project(listOf(Track(0, mono, gain = 1.0), Track(1, doc(1, 0f), pan = 0.5))).mix().all(), 1e-6f)
        // Half right: the left side at half.
        assertArrayEquals(floatArrayOf(0.4f, 0.8f), Project(listOf(Track(0, mono, pan = 0.5))).mix().all(), 1e-6f)
        // Gain applies to both.
        assertArrayEquals(floatArrayOf(0.4f, 0.4f), Project(listOf(Track(0, mono, gain = 0.5, pan = 1e-9))).mix().all(), 1e-6f)
    }

    @Test fun tracksOfDifferentLengthsSumAndTheMixIsTheLongest() {
        val p = Project(listOf(Track(0, doc(1, 0.1f, 0.1f, 0.1f)), Track(1, doc(1, 0.2f))))
        assertEquals(1, p.mixChannels)
        assertEquals(3L, p.frames)
        assertArrayEquals(floatArrayOf(0.3f, 0.1f, 0.1f), p.mix().all(), 1e-6f)
    }

    @Test fun mutedTracksAreSilentAndSoloWins() {
        val p = Project(listOf(Track(0, doc(1, 0.1f)), Track(1, doc(1, 0.2f)), Track(2, doc(1, 0.4f))))
        assertArrayEquals(floatArrayOf(0.5f), p.mix { Listening(muted = setOf(1)) }.all(), 1e-6f)
        assertArrayEquals(floatArrayOf(0.2f), p.mix { Listening(muted = setOf(1), soloed = setOf(1)) }.all(), 1e-6f)
        // Muting doesn't change the mix's shape.
        assertEquals(1, p.mix { Listening(muted = setOf(0, 1, 2)) }.channels)
    }

    @Test fun mixChannels() {
        val m = doc(1, 0f)
        val s = doc(2, 0f, 0f)
        assertEquals(1, Project(listOf(Track(0, m), Track(1, m))).mixChannels)
        assertEquals(2, Project(listOf(Track(0, m, pan = 0.2))).mixChannels)
        assertEquals(2, Project(listOf(Track(0, m), Track(1, s))).mixChannels)
        val six = doc(6, 0f, 0f, 0f, 0f, 0f, 0f)
        assertEquals(6, Project(listOf(Track(0, six), Track(1, six))).mixChannels)
        assertEquals(2, Project(listOf(Track(0, six), Track(1, m))).mixChannels)
    }

    @Test(expected = IllegalArgumentException::class)
    fun tracksShareARate() {
        Project(listOf(Track(0, doc(1, 0f, rate = 48000)), Track(1, doc(1, 0f, rate = 44100))))
    }

    @Test fun tracksSurviveASessionRoundTrip() {
        val a = doc(1, 0.1f, 0.2f, 0.3f)
        val b = doc(2, 0.5f, 0.6f)
        val p = Project(listOf(Track(3, a, "Left side", 0.5, -1.0), Track(7, b, null, 1.25, 0.25)))
        val file = File(tmp.root, "session")
        Session(History.start(State("Split", p, "take.wav", 1, Selection(0, 2))), listening = Listening(setOf(7), emptySet())).save(file)

        val back = Session.load(file, store)!!
        val tracks = back.history.current.project.tracks
        assertEquals(listOf(3, 7), tracks.map { it.id })
        assertEquals(listOf("Left side", null), tracks.map { it.name })
        assertEquals(listOf(0.5, 1.25), tracks.map { it.gain })
        assertEquals(listOf(-1.0, 0.25), tracks.map { it.pan })
        assertEquals(listOf(1, 2), tracks.map { it.document.channels })
        assertEquals(listOf(3L, 1L), tracks.map { it.document.frames })
        assertEquals(Listening(setOf(7), emptySet()), back.listening)
        assertEquals(Selection(0, 2), back.history.current.selection)
    }

    @Test fun aSessionFromBeforeTracksLoadsAsOneTrack() {
        val s = store.writer(1, 44100, Encoding.F32).apply { write(FloatArray(100) { 0.1f }, 100) }.finish()
        val file = File(tmp.root, "session")
        file.writeText(
            """
            resample-session 1
            index 1
            state open take.wav 0 -1 -1 44100 1
            piece ${s.id} 0 100
            state cut take.wav 20 10 30 44100 1
            piece ${s.id} 0 20
            piece ${s.id} 40 60
            clipboard 44100 1
            piece ${s.id} 20 20
            """.trimIndent() + "\n",
        )
        val back = Session.load(file, store)!!
        assertEquals(listOf("open", "cut"), back.history.states.map { it.label })
        val cut = back.history.current
        assertEquals(1, cut.project.tracks.size)
        assertEquals(80L, cut.project.frames)
        assertEquals(44100, cut.project.sampleRate)
        assertEquals(Selection(10, 30), cut.selection)
        assertEquals(20L, cut.cursor)
        assertEquals(20L, back.clipboard.single().frames)
        assertEquals(Listening.ALL, back.listening)
    }

    @Test fun aRecordingGoesBackIntoItsTrack() {
        val p = Project(listOf(Track(0, doc(1, *FloatArray(10))), Track(5, doc(1, *FloatArray(10)))))
        val take = store.writer(1, 48000, Encoding.S16)
        take.write(FloatArray(4) { 0.5f }, 4)
        val file = File(tmp.root, "session")
        Session(History.start(State("Open", p, null, 0, null)), emptyList(), PendingRecording(take.source.id, 2, 2, track = 5)).save(file)

        val back = Session.load(file, store)!!
        assertEquals(Session.RECOVERED, back.history.current.label)
        assertEquals(listOf(10L, 14L), back.history.current.project.tracks.map { it.document.frames })
    }

    /** [d] split as the editor does: two mono documents reading a channel each. */
    private fun channel(d: Document, c: Int) = Document(d.sampleRate, 1, d.pieces.map { if (it.source == null) it else it.copy(channel = c) })

    @Test fun aSplitStereoTrackMixesBackToTheOriginal() {
        // An edited stereo document: pieces from two sources and a gap, so joins and crossfades are in play.
        val a = doc(2, *FloatArray(400) { i -> if (i % 2 == 0) 0.25f else -0.5f })
        val b = doc(2, *FloatArray(400) { i -> (i % 7) / 10f - 0.3f })
        val d = Document(48000, 2, a.slice(0, 120) + Piece.silence(30) + b.slice(10, 190) + a.slice(150, 200))
        val split = Project(listOf(Track(0, channel(d, 0), pan = -1.0), Track(1, channel(d, 1), pan = 1.0)))
        assertEquals(2, split.mixChannels)
        assertArrayEquals(d.all(), split.mix().all(), 1e-6f)
        // Each half is the channel on its own.
        val left = channel(d, 0).all()
        val both = d.all()
        for (f in 0 until d.frames.toInt()) assertEquals(both[2 * f], left[f], 1e-6f)
    }

    @Test fun aChannelPiecesPeaksAreItsChannels() {
        val d = doc(2, *FloatArray(2000) { i -> if (i % 2 == 0) 0.2f else -0.9f })
        val right = channel(d, 1)
        val m = MinMax()
        right.minMax(0, 0, right.frames, m)
        assertEquals(-0.9f, m.min, 1e-3f)
        assertEquals(-0.9f, m.max, 1e-3f)
    }

    @Test fun channelPiecesLanesAndSeveralClipsSurviveASession() {
        val d = doc(2, 0.1f, 0.2f, 0.3f, 0.4f, 0.5f, 0.6f)
        val p = Project(listOf(Track(0, channel(d, 0), pan = -1.0), Track(1, channel(d, 1), pan = 1.0)))
        val file = File(tmp.root, "session")
        Session(History.start(State("split", p, null, 1, Selection(1, 3), 0..1)), listOf(channel(d, 0).crop(0, 2), channel(d, 1).crop(1, 3))).save(file)

        val back = Session.load(file, store)!!
        val cur = back.history.current
        assertEquals(0..1, cur.lanes)
        assertEquals(listOf(0, 1), cur.project.tracks.map { it.document.pieces.single().channel })
        assertArrayEquals(floatArrayOf(0.2f, 0.4f, 0.6f), cur.project.tracks[1].document.all(), 0f)
        assertEquals(2, back.clipboard.size)
        assertArrayEquals(floatArrayOf(0.4f, 0.6f), back.clipboard[1].all(), 0f)
    }

    @Test fun interleavedIsStereoAsLongAsTheLonger() {
        val l = doc(1, 0.1f, 0.2f, 0.3f)
        val r = doc(1, -0.1f)
        val i = Interleaved(l, r)
        assertEquals(3L, i.frames)
        assertArrayEquals(floatArrayOf(0.1f, -0.1f, 0.2f, 0f, 0.3f, 0f), i.all(), 0f)
    }
}
