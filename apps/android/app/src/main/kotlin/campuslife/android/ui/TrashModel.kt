package campuslife.android.ui

import campuslife.android.data.EntityRef
import campuslife.android.data.Trash
import campuslife.android.data.UserData
import campuslife.wire.MutableEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Clock
import java.time.Instant

/**
 * The trash (D53): an Item thrown away on whichever screen shows it, taken back right after on the next, and "휴지통", which
 * brings it back later or deletes it for good. The writes go in [scope], in the order pressed.
 */
class TrashModel(private val items: UserData, private val trash: Trash, private val clock: Clock, private val scope: CoroutineScope) {
    /** The Item last thrown away, which can be taken back [until]. */
    data class Undo(val itemId: String, val title: String, val until: Instant)

    /** [GONE]: the Item was deleted for good already, by whichever way. */
    enum class Told { NOT_THROWN, NOT_RESTORED, NOT_DELETED, GONE }

    data class State(val undo: Undo? = null, val told: Told? = null)

    private val now = MutableStateFlow(State())
    private val writes = InOrder(scope)

    val state: StateFlow<State> = now.asStateFlow()

    /** What is in the trash; null until it is read. Followed only while a screen shows it. */
    val entries: StateFlow<List<Trash.Entry>?> = trash.observe().stateIn<List<Trash.Entry>?>(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), null)

    fun throwAway(itemId: String, title: String) = write(Told.NOT_THROWN) {
        items.delete(ref(itemId))
        thrown(itemId, title)
    }

    /** The Item was thrown away, here or by the screen that shows it. */
    fun thrown(itemId: String, title: String) {
        val undo = Undo(itemId, title, clock.instant().plus(AgendaModel.UNDO_FOR))
        now.update { it.copy(undo = undo) }
        scope.launch {
            // Or until it has left the trash, back to where it was or for good: with an original, by the trash or by its thirty days.
            withTimeoutOrNull(AgendaModel.UNDO_FOR.toMillis()) { trash.observe().first { all -> all.none { it.id == itemId } } }
            now.update { if (it.undo === undo) it.copy(undo = null) else it }
        }
    }

    fun undo() {
        val undo = now.value.undo ?: return
        now.update { it.copy(undo = null) }
        // A timer that ran late, as on a phone asleep, still lets no late undo through.
        if (clock.instant().isBefore(undo.until)) restore(undo.itemId)
    }

    fun restore(itemId: String) = write(Told.NOT_RESTORED) { items.restore(ref(itemId)) }

    /** Deletes [ids], which the user was asked about, for good. */
    fun deleteForGood(ids: Set<String>) = write(Told.NOT_DELETED) { trash.deleteForGood(ids) }

    /** There is nothing to take back of an Item that is not [here] any more. */
    fun forget(here: (itemId: String) -> Boolean) {
        val gone = now.value.undo?.takeIf { !here(it.itemId) } ?: return
        now.update { if (it.undo === gone) it.copy(undo = null) else it }
    }

    fun dismissTold() = now.update { it.copy(told = null) }

    private fun write(orElse: Told, store: () -> Unit) {
        now.update { it.copy(told = null) }
        writes.add {
            val told = when (written(store)) {
                // Refused is what was so already, as by a second press before the screen showed the first.
                Written.STORED, Written.GONE -> return@add
                Written.NOT_HELD -> Told.GONE
                Written.FAILED, Written.BROKEN -> orElse
            }
            now.update { it.copy(told = told) }
        }
    }

    private fun ref(id: String) = EntityRef(MutableEntity.ITEM, id)

    private companion object {
        const val STOP_AFTER_MS = 5_000L
    }
}
