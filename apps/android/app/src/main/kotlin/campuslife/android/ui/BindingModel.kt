package campuslife.android.ui

import campuslife.android.data.Binding
import campuslife.android.lectures.Lecture
import campuslife.android.lectures.LectureList
import campuslife.android.lectures.Thing
import java.time.Clock
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Binds a [Thing] to one of the lectures [list] has, as [data] writes it, on every screen with such a row, and takes the last
 * one back right after, as after a check of a to-do. One write goes at a time, in [scope].
 */
class BindingModel(private val data: Binding, list: Flow<LectureList>, private val clock: Clock, private val scope: CoroutineScope) {
    /** What was last bound, to the lecture [to] or to none, which can be taken back [until]. */
    class Undo(val made: Binding.Made, val to: Lecture?, val until: Instant)

    enum class Told { NOT_BOUND, NOT_TAKEN_BACK }

    data class State(val writing: Boolean = false, val undo: Undo? = null, val told: Told? = null)

    private val now = MutableStateFlow(State())

    val state: StateFlow<State> = now.asStateFlow()

    /** Null until they are read. Followed only while a screen shows them. */
    val lectures: StateFlow<LectureList?> = list.stateIn<LectureList?>(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), null)

    fun bind(thing: Thing, to: Lecture?) {
        if (!claim()) return
        scope.launch {
            var made: Binding.Made? = null
            val outcome = written { made = data.bind(thing, to?.id) }
            val undo = made?.let { Undo(it, to, clock.instant().plus(AgendaModel.UNDO_FOR)) }
            now.update { it.copy(writing = false, undo = undo ?: it.undo, told = Told.NOT_BOUND.takeIf { outcome != Written.STORED }) }
            if (undo == null) return@launch
            delay(AgendaModel.UNDO_FOR.toMillis())
            now.update { if (it.undo === undo) it.copy(undo = null) else it }
        }
    }

    fun undo() {
        val undo = now.value.undo ?: return
        if (!claim()) return
        now.update { it.copy(undo = null) }
        // A timer that ran late, as on a phone asleep, still lets no late undo through.
        if (!clock.instant().isBefore(undo.until)) return now.update { it.copy(writing = false) }
        scope.launch {
            var done = false
            written { done = data.takeBack(undo.made) }
            now.update { it.copy(writing = false, told = Told.NOT_TAKEN_BACK.takeIf { !done }) }
        }
    }

    /** The screens with such rows are left: what was bound is no longer "right after". */
    fun forgetUndo() = now.update { it.copy(undo = null) }

    /** What was bound to a lecture that is not [here] any more is not taken back. */
    fun forget(here: (lectureId: String) -> Boolean) {
        val gone = now.value.undo?.takeIf { it.to != null && !here(it.to.id) } ?: return
        now.update { if (it.undo === gone) it.copy(undo = null) else it }
    }

    fun dismissTold() = now.update { it.copy(told = null) }

    /** Whether the press that asks may write now; not while another's is on its way to the store. */
    private fun claim(): Boolean {
        while (true) {
            val before = now.value
            if (before.writing) return false
            if (now.compareAndSet(before, before.copy(writing = true, told = null))) return true
        }
    }

    private companion object {
        const val STOP_AFTER_MS = 5_000L
    }
}
