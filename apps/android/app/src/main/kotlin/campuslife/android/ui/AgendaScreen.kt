package campuslife.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import campuslife.android.agenda.AgendaList
import campuslife.android.data.UserData

/** The "할 일" tab; a stub until the list is built. */
@Composable
fun AgendaScreen(model: AgendaModel, modifier: Modifier = Modifier) {
    listOf(model, modifier)
}

/** What the Item screen shows of an Item: [Missing] when this device does not have it (#117 decision 8). */
sealed interface ItemShown {
    data object Missing : ItemShown

    data class Here(val view: UserData.ItemView) : ItemShown

    companion object {
        fun of(view: UserData.ItemView?): ItemShown = view?.let(::Here) ?: Missing
    }
}

/** The list of decision 3; a stub until it is built. */
@Composable
fun AgendaRows(
    list: AgendaList?,
    undoable: Boolean,
    onOpen: (String) -> Unit,
    onCheck: (AgendaList.Row) -> Unit,
    onUncheck: (AgendaList.Row) -> Unit,
    onUndo: () -> Unit,
    modifier: Modifier = Modifier,
) {
    listOf(list, undoable, onOpen, onCheck, onUncheck, onUndo, modifier)
}

/** The Item screen; a stub until it is built. */
@Composable
fun ItemScreen(shown: ItemShown?, conflicted: Boolean, onClose: () -> Unit, modifier: Modifier = Modifier) {
    listOf(shown, conflicted, onClose, modifier)
}

/** The key, and test tag, of a row of the list. */
fun agendaRowKey(row: AgendaList.Row): String = "agenda:${row.key}"

const val AGENDA_LIST = "agenda-list"
const val ITEM_SCREEN = "item-screen"
