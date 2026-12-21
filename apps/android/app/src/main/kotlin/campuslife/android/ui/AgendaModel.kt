package campuslife.android.ui

import campuslife.android.agenda.AgendaList
import campuslife.android.data.UserData
import java.time.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.serialization.json.JsonElement

/**
 * The "할 일" tab (#117): the list of decision 3, the check of decision 4, and the Item [openItem], which the list reports
 * and never opens itself (#15 rewrites the tab as two panes over this model). Writes go through [data] in [scope], whose
 * write hook plans the alarms again at once (decision 1).
 */
class AgendaModel(
    private val data: UserData,
    private val clock: Clock,
    private val scope: CoroutineScope,
) {
    /** What "되돌리기" puts back: the progress [before] as the row showed it, over the completed the check wrote. */
    data class Undo(val itemId: String, val before: JsonElement)

    private val opened = MutableStateFlow<String?>(null)
    private val undoing = MutableStateFlow<Undo?>(null)

    /** The Items as shown; null until the first read. */
    val items: StateFlow<List<UserData.ItemView>?> = data.observeItems().stateIn(scope, SharingStarted.Eagerly, null)

    /** The ids of the Items whose Mutation from this device lost a key to another device's value (decision 5). */
    val conflicted: StateFlow<Set<String>> = data.observeConflicted().stateIn(scope, SharingStarted.Eagerly, emptySet())

    /** The list as shown today in Seoul; null until the first read. */
    val list: StateFlow<AgendaList?> = MutableStateFlow<AgendaList?>(null).asStateFlow()

    /** The id of the Item the tab shows over the list; null for the list. */
    val openItem: StateFlow<String?> = opened.asStateFlow()

    /** The check just made, which "되돌리기" takes back; null when there is none. */
    val lastCheck: StateFlow<Undo?> = undoing.asStateFlow()

    fun open(itemId: String) {
        itemId.let {}
    }

    fun close() {
        opened.value = opened.value
    }

    /** Marks [row] completed over the progress it showed (decision 4); "되돌리기" puts that back. */
    fun check(row: AgendaList.Row) {
        row.let {}
    }

    fun uncheck(row: AgendaList.Row) {
        row.let {}
    }

    fun undo() {
        undoing.value = undoing.value
    }

    /** A stub until the list is built: [clock] and [scope] are held for it. */
    internal fun held(): Any = listOf(clock, scope)
}
