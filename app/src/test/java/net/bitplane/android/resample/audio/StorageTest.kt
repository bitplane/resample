package net.bitplane.android.resample.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class StorageTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun sixteenBitSourcesRoundToTheNearestStep() {
        val w = Store(tmp.root).writer(2, 44100, Encoding.S16)
        w.write(floatArrayOf(0f, 1f, -1f, 0.5f, 1.5f, -2f), 3)
        val s = w.finish()
        val out = FloatArray(6)
        s.read(0, 3, out)
        assertArrayEquals(floatArrayOf(0f, 32767 / 32768f, -1f, 0.5f, 32767 / 32768f, -1f), out, 0f)
        assertEquals(12L, File(tmp.root, "${s.id}.pcm").length())
    }

    @Test fun sourcesReopenFromTheirFiles() {
        val s = Store(tmp.root).writer(1, 48000, Encoding.F32).apply { write(FloatArray(5000) { it / 5000f }, 5000) }.finish()
        val again = Store(tmp.root).get(s.id)!!
        assertEquals(5000L, again.frames)
        assertEquals(48000, again.sampleRate)
        val out = FloatArray(2)
        again.read(4998, 2, out)
        assertArrayEquals(floatArrayOf(4998 / 5000f, 4999 / 5000f), out, 0f)
        assertEquals(s.peaks.peak, again.peaks.peak, 0f)
    }

    @Test fun anUnfinishedRecordingIsRecovered() {
        val store = Store(tmp.root)
        val w = store.writer(2, 48000, Encoding.S16)
        w.write(FloatArray(2000) { 0.25f }, 1000)
        // The app dies here: no finish. Half a frame more reached the file.
        File(tmp.root, "${w.source.id}.pcm").appendBytes(byteArrayOf(1, 2))
        val recovered = Store(tmp.root).get(w.source.id)!!
        assertEquals(1000L, recovered.frames)
        assertEquals(0.25f, recovered.peaks.peak, 1e-4f)
    }

    @Test fun storeDeletesWhatNothingUsesButNotWhatsPinned() {
        val store = Store(tmp.root)
        val kept = store.writer(1, 8000, Encoding.S16).finish()
        val dropped = store.writer(1, 8000, Encoding.S16).finish()
        val pinned = store.writer(1, 8000, Encoding.S16)
        store.unpin(kept.id)
        store.unpin(dropped.id)
        store.keepOnly(setOf(kept.id))
        assertNotNull(Store(tmp.root).get(kept.id))
        assertNull(Store(tmp.root).get(dropped.id))
        assertNotNull(Store(tmp.root).get(pinned.source.id))
    }
}

class HistoryTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun state(label: String, frames: Long = 0) =
        State(label, Project.of(Document(48000, 1, listOf(Piece.silence(frames)))), null, 0, null)

    @Test fun undoRedoAndBranching() {
        var h = History.start(state("New"))
        h = h.push(state("A")).push(state("B"))
        assertEquals("B", h.current.label)
        h = h.jump(h.index - 1)
        assertEquals("A", h.current.label)
        assertEquals(true, h.canRedo)
        h = h.push(state("C"))
        assertEquals(listOf("New", "A", "C"), h.states.map { it.label })
        assertEquals(false, h.canRedo)
    }

    @Test fun oldestStepsFallOff() {
        var h = History.start(state("0"))
        for (i in 1..10) h = h.push(state("$i"), limit = 4)
        assertEquals(listOf("7", "8", "9", "10"), h.states.map { it.label })
        assertEquals(3, h.index)
    }

    @Test fun sessionsSurviveARoundTrip() {
        val store = Store(tmp.root)
        val s = store.writer(2, 44100, Encoding.F32).apply { write(FloatArray(2000) { 0.1f }, 1000) }.finish()
        val a = Document.of(s)
        val b = a.delete(100, 200).insert(50, listOf(Piece.silence(25)))
        val h = History.start(State("Open", Project.of(a), "take 1 & 2.wav", 10, null))
            .push(State("Edit", Project.of(b), "take 1 & 2.wav", 50, Selection(50, 75)))
            .jump(0)
        val file = File(tmp.root, "session")
        Session(h, a.crop(0, 10)).save(file)

        val back = Session.load(file, Store(tmp.root))!!
        assertEquals(0, back.history.index)
        assertEquals(listOf("Open", "Edit"), back.history.states.map { it.label })
        assertEquals("take 1 & 2.wav", back.history.current.name)
        val e = back.history.states[1]
        assertEquals(Selection(50, 75), e.selection)
        assertEquals(b.frames, e.project.tracks[0].document.frames)
        assertEquals(b.pieces.map { it.start to it.frames }, e.project.tracks[0].document.pieces.map { it.start to it.frames })
        assertEquals(10L, back.clipboard!!.frames)
    }

    @Test fun aRecordingUnderWayIsRecoveredAsAStep() {
        val store = Store(tmp.root)
        val base = Document.of(store.writer(1, 48000, Encoding.S16).apply { write(FloatArray(100), 100) }.finish())
        val take = store.writer(1, 48000, Encoding.S16)
        take.write(FloatArray(40) { 0.5f }, 40)
        val file = File(tmp.root, "session")
        Session(History.start(State("Open", Project.of(base), null, 0, null)), null, PendingRecording(take.source.id, 10, 20)).save(file)

        val back = Session.load(file, Store(tmp.root))!!
        assertEquals(Session.RECOVERED, back.history.current.label)
        assertEquals(130L, back.history.current.project.frames)
    }
}

class HistoryStorageTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun Store.make(frames: Int) = writer(1, 8000, Encoding.S16).apply { write(FloatArray(frames) { 0.1f }, frames) }.finish().also { unpin(it.id) }
    private fun where(store: Store, s: Source) = when {
        File(store.data, "${s.id}.pcm").exists() -> "data"
        File(store.cache, "${s.id}.pcm").exists() -> "cache"
        else -> "gone"
    }

    @Test fun historyOnlyAudioLivesInCacheAndComesBackWhenCurrent() {
        val store = Store(File(tmp.root, "data"), File(tmp.root, "cache"))
        val a = store.make(100)
        val b = store.make(200)
        var h = History.start(State("open", Project.of(Document.of(a)), null, 0, null)).push(State("open", Project.of(Document.of(b)), null, 0, null))
        store.arrange(Session(h, null).current, Session(h, null).sources)
        assertEquals("cache", where(store, a))
        assertEquals("data", where(store, b))
        // Undo: a is current again, so it's kept; b only the redo needs.
        h = h.jump(0)
        store.arrange(Session(h, null).current, Session(h, null).sources)
        assertEquals("data", where(store, a))
        assertEquals("cache", where(store, b))
        // Still readable after the moves.
        val out = FloatArray(1)
        b.read(150, 1, out)
        assertEquals(0.1f, out[0], 1e-3f)
    }

    @Test fun anAbandonedRedoBranchIsDeleted() {
        val store = Store(File(tmp.root, "data"), File(tmp.root, "cache"))
        val a = store.make(100)
        val b = store.make(100)
        val c = store.make(100)
        var h = History.start(State("open", Project.of(Document.of(a)), null, 0, null)).push(State("x", Project.of(Document.of(b)), null, 0, null))
        h = h.jump(0).push(State("y", Project.of(Document.of(c)), null, 0, null))
        store.arrange(Session(h, null).current, Session(h, null).sources)
        assertEquals("gone", where(store, b))
        assertEquals("cache", where(store, a))
        assertEquals("data", where(store, c))
    }

    @Test fun stepsWhoseCachedAudioWasClearedAreDropped() {
        val data = File(tmp.root, "data")
        val cache = File(tmp.root, "cache")
        val store = Store(data, cache)
        val a = store.make(100)
        val b = store.make(100)
        val c = store.make(100)
        val h = History.start(State("one", Project.of(Document.of(a)), null, 0, null))
            .push(State("two", Project.of(Document.of(b)), null, 0, null))
            .push(State("three", Project.of(Document.of(c)), null, 0, null))
        val session = Session(h, null)
        store.arrange(session.current, session.sources)
        val file = File(data, "session")
        session.save(file)
        // The system clears b from the cache.
        cache.listFiles()!!.filter { it.name.startsWith(b.id) }.forEach { it.delete() }
        val back = Session.load(file, Store(data, cache))!!
        // "one" sits behind the gap, so it goes too; "three" is current and whole.
        assertEquals(listOf("three"), back.history.states.map { it.label })
        assertEquals(100L, back.history.current.project.frames)
    }
}
