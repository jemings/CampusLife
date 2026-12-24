package campuslife.android.ui

import campuslife.android.data.CardMaker
import campuslife.android.lectures.NoteVersion
import java.time.Clock
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The cards of the note open on "강의", [read] (#236 decisions 5–7): how each question's stands, as [data] has it, the
 * making of one or of all that are left, and "되돌리기" right after, as after a check of a to-do. One write goes at a time,
 * in [scope]. [isOpen] says of a note whether it is what is open now, which [shown] follows from other threads.
 */
class CardMaking(
    private val data: CardMaker,
    read: Flow<CardMaker.Note?>,
    private val isOpen: (CardMaker.Note) -> Boolean,
    private val clock: Clock,
    private val scope: CoroutineScope,
) {
    class Shown(val note: CardMaker.Note, val cards: CardMaker.Cards) {
        /** The cards of the note [version] alone: another version's are not drawn on it while they are found. */
        fun of(version: NoteVersion?): CardMaker.Cards? = cards.takeIf { note.id == version?.id }
    }

    /** The cards last made, of the lecture [session], which can be taken back [until]. */
    class Undo(val session: String, val made: List<CardMaker.Made>, val until: Instant)

    /** What the last press led to that the page of its lecture does not show by itself. */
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
        /** The lecture [told] is of. */
        val toldOf: String? = null,
        /** Counts the times the lecture was left: what is stored after is no longer to be taken back. */
        val left: Int = 0,
    ) {
        /** What is told on the page of the lecture [session]: "press again" on another would make other cards. */
        fun toldOn(session: String): Told? = told.takeIf { toldOf == session }
    }

    private val now = MutableStateFlow(State())

    val state: StateFlow<State> = now.asStateFlow()

    /** Null until the note and its cards are read. Followed only while a screen shows it. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val shown: StateFlow<Shown?> = read
        .flatMapLatest { note -> if (note == null) flowOf(null) else data.observe(note).map { Shown(note, it) } }
        .stateIn<Shown?>(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), null)

    /**
     * Makes the card of the block [only], or with none of every question left. Nothing is made of a note [shown] still has
     * though its lecture was left or another version asked for: its page goes with the next frame.
     */
    fun make(only: String? = null) {
        val note = shown.value?.note?.takeIf(isOpen) ?: return
        val begun = claim() ?: return
        scope.launch {
            var made = emptyList<CardMaker.Made>()
            val outcome = written { made = data.make(note, only) }
            val undo = made.takeIf { it.isNotEmpty() }?.let { Undo(note.session, it, clock.instant().plus(UNDO_FOR)) }
            now.update { state ->
                state.copy(
                    writing = false,
                    undo = if (state.left != begun.left) null else undo ?: state.undo,
                    told = Told.NotStored.takeIf { outcome != Written.STORED },
                    toldOf = note.session,
                )
            }
            if (undo == null) return@launch
            delay(UNDO_FOR.toMillis())
            now.update { if (it.undo === undo) it.copy(undo = null) else it }
        }
    }

    /** Puts the cards last made in the trash. */
    fun undo() {
        val undo = (claim() ?: return).undo
        now.update { it.copy(undo = null) }
        // A timer that ran late, as on a phone asleep, still lets no late undo through.
        if (undo == null || !clock.instant().isBefore(undo.until)) return now.update { it.copy(writing = false) }
        scope.launch {
            var kept = 0
            val outcome = written { kept = data.takeBack(undo.made) }
            val told = if (outcome != Written.STORED) Told.NotTakenBack else Told.Kept(kept).takeIf { kept > 0 }
            now.update { it.copy(writing = false, told = told, toldOf = undo.session) }
        }
    }

    /** The lecture or its destination is left: what was made is no longer "right after". */
    fun forgetUndo() = now.update { it.copy(undo = null, left = it.left + 1) }

    fun dismissTold() = now.update { it.copy(told = null) }

    /** What the one press that may write now found; null while another's is on its way to the store. */
    private fun claim(): State? {
        while (true) {
            val before = now.value
            if (before.writing) return null
            if (now.compareAndSet(before, before.copy(writing = true, told = null))) return before
        }
    }

    companion object {
        /** As long as after a check of a to-do. */
        val UNDO_FOR: Duration = AgendaModel.UNDO_FOR
        private const val STOP_AFTER_MS = 5_000L
    }
}
