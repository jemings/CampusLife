package campuslife.android.ui

import campuslife.android.data.CardMaker
import java.time.Clock
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * The cards of the note open on "강의", [read] (#236 decisions 5–7): how each question's stands, as [data] has it, the
 * making of one or of all that are left, and "되돌리기" right after, as after a check of a to-do. One write goes at a time,
 * in [scope].
 */
class CardMaking(
    private val data: CardMaker,
    read: Flow<CardMaker.Note?>,
    private val clock: Clock,
    private val scope: CoroutineScope,
) {
    class Shown(val note: CardMaker.Note, val cards: CardMaker.Cards)

    /** The cards last made, which can be taken back [until]. */
    class Undo(val made: List<CardMaker.Made>, val until: Instant)

    /** What the last press led to that the page does not show by itself. */
    sealed interface Told {
        data object NotStored : Told

        data object NotTakenBack : Told

        /** [count] cards stay, as they were changed since. */
        data class Kept(val count: Int) : Told
    }

    data class State(
        val writing: Boolean = false,
        val undo: Undo? = null,
        val told: Told? = null,
        /** Counts the times the lecture was left: what is stored after is no longer to be taken back. */
        val left: Int = 0,
    )

    private val now = MutableStateFlow(State())

    val state: StateFlow<State> = now.asStateFlow()

    /** Null until the note and its cards are read. Followed only while a screen shows it. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val shown: StateFlow<Shown?> = read
        .flatMapLatest { note -> if (note == null) flowOf(null) else data.observe(note).map { Shown(note, it) } }
        .stateIn<Shown?>(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), null)

    fun make(only: String? = null) = Unit

    fun undo() = Unit

    fun forgetUndo() = Unit

    fun dismissTold() = Unit

    companion object {
        /** As long as after a check of a to-do. */
        val UNDO_FOR: Duration = AgendaModel.UNDO_FOR
        private const val STOP_AFTER_MS = 5_000L
    }
}
