package campuslife.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import campuslife.android.R
import campuslife.android.campus.Campus
import campuslife.android.data.Trash
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

const val TRASH_LIST = "trash_list"

/** What was thrown away, each with a way back and a way out for good, which asks once. [now] is when it is looked at. */
@Composable
fun TrashScreen(model: TrashModel, now: Instant, damagedKept: Boolean, modifier: Modifier = Modifier, replacedKept: Boolean = false) {
    val entries by model.entries.collectAsStateWithLifecycle()
    // The one, or all with no id, the user is asked about.
    var asking by rememberSaveable { mutableStateOf<String?>(null) }
    val shown = entries ?: return Text(stringResource(R.string.agenda_loading), modifier.padding(16.dp))
    LazyColumn(modifier.fillMaxSize().testTag(TRASH_LIST)) {
        item(key = "about") {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                val goes = shown.any { !it.isHeld }
                if (goes || shown.isEmpty()) Text(stringResource(if (goes) R.string.trash_about else R.string.trash_empty))
                if (goes) TextButton({ asking = ALL }, Modifier.align(Alignment.End)) { Text(stringResource(R.string.trash_empty_out)) }
            }
        }
        items(shown, key = { it.id }) { entry ->
            TrashRow(entry, now, onRestore = { model.restore(entry.id) }, onDelete = { asking = entry.id })
        }
    }
    val asked = shown.filter { !it.isHeld && (asking == ALL || it.id == asking) }
    // One that was asked about and is gone is not asked about again when it is back.
    LaunchedEffect(asked.isEmpty()) { if (asked.isEmpty()) asking = null }
    if (asked.isEmpty()) return
    val title = if (asking == ALL) stringResource(R.string.trash_empty_ask, asked.size) else stringResource(R.string.trash_delete_ask, asked.single().title)
    val confirm = {
        asking = null
        model.deleteForGood(asked.mapTo(HashSet()) { it.id })
    }
    ForGood(title, onClose = { asking = null }, onConfirm = confirm) {
        Text(stringResource(R.string.trash_delete_goes))
        Text(stringResource(R.string.trash_delete_stays))
        if (damagedKept) Text(stringResource(R.string.for_good_damaged))
        if (replacedKept) Text(stringResource(R.string.for_good_replaced))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TrashRow(entry: Trash.Entry, now: Instant, onRestore: () -> Unit, onDelete: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(entry.title, fontWeight = FontWeight.Bold)
        val ends = when {
            entry.isHeld -> stringResource(R.string.trash_held)
            now < entry.staysUntil -> stringResource(R.string.trash_stays_until, DAY.format(entry.staysUntil))
            else -> stringResource(R.string.trash_stays_late)
        }
        Text("${kindName(entry.kind)} · $ends", style = MaterialTheme.typography.bodySmall)
        FlowRow(Modifier.align(Alignment.End), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Named(R.string.trash_restore, R.string.trash_restore_named, entry.title, onRestore)
            if (!entry.isHeld) Named(R.string.for_good, R.string.for_good_named, entry.title, onDelete)
        }
    }
    HorizontalDivider()
}

/** A button of one of many rows, which its description tells apart by [of]. */
@Composable
internal fun Named(label: Int, description: Int, of: String, onClick: () -> Unit) {
    val named = stringResource(description, of)
    TextButton(onClick, Modifier.semantics { contentDescription = named }) { Text(stringResource(label)) }
}

/** The one question before anything is deleted for good. It says in [what] what goes and what stays. */
@Composable
internal fun ForGood(title: String, onClose: () -> Unit, onConfirm: () -> Unit, what: @Composable () -> Unit) = AlertDialog(
    onDismissRequest = onClose,
    title = { Text(title) },
    text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) { what() } },
    confirmButton = {
        TextButton(
            onConfirm,
            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
        ) { Text(stringResource(R.string.for_good)) }
    },
    dismissButton = { TextButton(onClose) { Text(stringResource(R.string.materials_cancel)) } },
)

/** What the last press on the trash led to, on whichever destination shows; null while there is nothing to say. */
@Composable
internal fun trashLine(model: TrashModel): StatusLine? {
    val state by model.state.collectAsStateWithLifecycle()
    val undo = state.undo
    val told = state.told
    val place = Modifier.padding(horizontal = 16.dp)
    return when {
        told != null -> StatusLine("trash:$told") {
            val text = when (told) {
                TrashModel.Told.NOT_THROWN -> R.string.trash_not_thrown
                TrashModel.Told.NOT_RESTORED -> R.string.trash_not_restored
                TrashModel.Told.NOT_DELETED -> R.string.trash_not_deleted
                TrashModel.Told.GONE -> R.string.trash_gone
            }
            ToldLine(stringResource(text), stringResource(R.string.tab_trash), model::dismissTold, place)
        }
        undo != null -> StatusLine("trash:${undo.itemId}") {
            Row(place, verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.trash_thrown, undo.title), Modifier.weight(1f))
                TextButton(model::undo) { Text(stringResource(R.string.agenda_undo)) }
            }
        }
        else -> null
    }
}

/** No id of an Item is empty. */
private const val ALL = ""

private val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("M월 d일").withZone(ZoneId.of(Campus.DISPLAY_ZONE))
