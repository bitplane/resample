package net.bitplane.android.resample.audio

/** Frames [start] until [end] of the document, with start < end. */
data class Selection(val start: Long, val end: Long) {
    val frames get() = end - start

    init {
        require(start < end) { "Empty selection $start..$end" }
    }

    companion object {
        /** The selection between two frames in either order, or null if they're the same. */
        fun between(a: Long, b: Long) = if (a == b) null else Selection(minOf(a, b), maxOf(a, b))
    }
}

/**
 * A point in the undo history: the tracks as an edit left them, what it's called, and where the
 * cursor and selection were, so undoing puts you back where you were. [lanes] are the tracks (by
 * index) the selection covers, or the cursor is on.
 */
data class State(
    val label: String,
    val project: Project,
    val name: String?,
    val cursor: Long,
    val selection: Selection?,
    val lanes: IntRange = 0..0,
)

/** The undo history: [states], of which [index] is the current one. */
class History(val states: List<State>, val index: Int) {
    init {
        require(index in states.indices)
    }

    val current get() = states[index]
    val canUndo get() = index > 0
    val canRedo get() = index < states.size - 1

    /** [state] as a new step, dropping anything that was undone. Keeps at most [limit] steps. */
    fun push(state: State, limit: Int = LIMIT): History {
        val kept = states.subList(0, index + 1) + state
        val drop = (kept.size - limit).coerceAtLeast(0)
        return History(kept.drop(drop), kept.size - 1 - drop)
    }

    /** The current step replaced, for things like keeping the cursor where it was left. */
    fun amend(state: State) = History(states.toMutableList().also { it[index] = state }, index)

    fun jump(to: Int) = History(states, to.coerceIn(states.indices))

    /** Every source any step uses. */
    val sources get() = states.flatMap { it.project.sources }.toSet()

    companion object {
        const val LIMIT = 200

        fun start(state: State) = History(listOf(state), 0)
    }
}
