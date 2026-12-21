package campuslife.android.ui

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import campuslife.android.R
import campuslife.android.agenda.AgendaList
import campuslife.android.data.UserData
import campuslife.wire.Agenda
import campuslife.wire.DISPLAY_ZONE
import campuslife.wire.DateValue
import campuslife.wire.InstantSerializer
import campuslife.wire.wireJson
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.JsonArray

/**
 * The "할 일" tab: the Item [AgendaModel.openItem] names over the list, Back returning to it, or the list, which reports a
 * row pressed through [AgendaModel.open] and opens nothing itself (#117, #15).
 */
@Composable
fun AgendaScreen(model: AgendaModel, modifier: Modifier = Modifier) {
    val open by model.openItem.collectAsStateWithLifecycle()
    val items by model.items.collectAsStateWithLifecycle()
    val conflicted by model.conflicted.collectAsStateWithLifecycle()
    val list by model.list.collectAsStateWithLifecycle()
    val undo by model.lastCheck.collectAsStateWithLifecycle()
    // A day turned while the screen was away buckets the list anew; a check is no longer "right after" off the tab.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { model.lookAgain() }
    DisposableEffect(model) { onDispose { model.forgetUndo() } }
    when (val id = open) {
        null -> AgendaRows(
            list,
            undo != null,
            onOpen = model::open,
            onCheck = model::check,
            onUncheck = model::uncheck,
            onUndo = model::undo,
            modifier = modifier,
        )
        else -> {
            BackHandler(onBack = model::close)
            ItemScreen(
                items?.let { shown -> ItemShown.of(shown.firstOrNull { it.id == id }) },
                conflicted = id in conflicted,
                onClose = model::close,
                modifier = modifier,
            )
        }
    }
}

/** What the Item screen shows of an Item: [Missing] when this device does not have it (#117 decision 8). */
sealed interface ItemShown {
    data object Missing : ItemShown

    data class Here(val view: UserData.ItemView) : ItemShown

    companion object {
        fun of(view: UserData.ItemView?): ItemShown = view?.let(::Here) ?: Missing
    }
}

/**
 * The list of decision 3, bucket by bucket; a check of decision 4 on each row that takes one, and "되돌리기" while the
 * last check can be taken back ([undoable]). A row pressed is reported through [onOpen]; the list opens nothing.
 */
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
    if (list == null) {
        Text(stringResource(R.string.agenda_loading), modifier.padding(16.dp))
        return
    }
    LazyColumn(
        modifier.fillMaxSize().testTag(AGENDA_LIST),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (undoable) {
            item(key = "undo") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.agenda_checked), Modifier.weight(1f))
                    TextButton(onClick = onUndo) { Text(stringResource(R.string.agenda_undo)) }
                }
            }
        }
        if (list.rows.isEmpty()) item(key = "empty") { Text(stringResource(R.string.agenda_empty)) }
        for (bucket in AgendaList.Bucket.entries) {
            val rows = list.buckets[bucket].orEmpty()
            if (rows.isEmpty()) continue
            item(key = "bucket:${bucket.name}") { Text(stringResource(bucketName(bucket)), style = MaterialTheme.typography.titleSmall) }
            items(rows, key = { agendaRowKey(it) }) { row -> AgendaRow(row, onOpen, onCheck, onUncheck) }
        }
    }
}

@Composable
private fun AgendaRow(row: AgendaList.Row, onOpen: (String) -> Unit, onCheck: (AgendaList.Row) -> Unit, onUncheck: (AgendaList.Row) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (row.checkable) {
            val named = stringResource(R.string.agenda_check_named, row.title)
            Checkbox(
                checked = row.checked,
                onCheckedChange = { if (it) onCheck(row) else onUncheck(row) },
                modifier = Modifier.semantics { contentDescription = named },
            )
        }
        Column(Modifier.weight(1f).clickable { onOpen(row.itemId) }.padding(vertical = 4.dp)) {
            Text(row.title)
            val line = listOfNotNull(
                row.role?.let { stringResource(roleName(it)) },
                row.start?.let { start -> listOfNotNull(shown(start), row.end?.let(::shown)).joinToString(" ~ ") },
                stringResource(R.string.progress_cancelled).takeIf { row.cancelled },
            ).joinToString(" · ")
            if (line.isNotEmpty()) Text(line, style = MaterialTheme.typography.bodySmall)
            if (row.pending) Text(stringResource(R.string.agenda_pending), style = MaterialTheme.typography.bodySmall)
            if (row.conflicted) Text(stringResource(R.string.agenda_conflict), color = MaterialTheme.colorScheme.error)
        }
    }
}

/**
 * The Item [shown], read only in this build (#117 PR2): its kind, progress, dates and reminders in Seoul, and its body.
 * Null while the Items are read.
 */
@Composable
fun ItemScreen(shown: ItemShown?, conflicted: Boolean, onClose: () -> Unit, modifier: Modifier = Modifier, editor: ItemEditor? = null) {
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp).testTag(ITEM_SCREEN),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        TextButton(onClick = onClose) { Text(stringResource(R.string.item_back)) }
        when (shown) {
            null -> Text(stringResource(R.string.agenda_loading))
            ItemShown.Missing -> Text(stringResource(R.string.item_missing))
            is ItemShown.Here -> ItemDetails(shown.view, conflicted)
        }
    }
}

@Composable
private fun ItemDetails(view: UserData.ItemView, conflicted: Boolean) {
    val item = AgendaList.itemOf(view)
    Text(view.title, style = MaterialTheme.typography.titleLarge)
    Text(kindName(view.kind))
    if (view.pending) Text(stringResource(R.string.agenda_pending))
    if (conflicted) Text(stringResource(R.string.agenda_conflict), color = MaterialTheme.colorScheme.error)
    if (item == null) return
    Agenda.progressOf(item.fields)?.let { Text("${stringResource(R.string.cell_progress)} · ${stringResource(InboxNames.progress(it))}") }
    for ((label, value) in listOf(R.string.cell_starts_at to item.startsAt, R.string.cell_ends_at to item.endsAt, R.string.cell_due_at to item.dueAt)) {
        value?.let { Text("${stringResource(label)} · ${shown(it)}") }
    }
    val reminders = (item.fields["reminders"] as? JsonArray).orEmpty()
        .mapNotNull { runCatching { wireJson.decodeFromJsonElement(InstantSerializer, it) }.getOrNull() }
    if (reminders.isNotEmpty()) {
        Text(stringResource(R.string.item_reminders), style = MaterialTheme.typography.titleSmall)
        for (at in reminders) Text(shown(DateValue.At(at)))
    }
    item.body?.let { Text(it) }
}

@StringRes
private fun bucketName(bucket: AgendaList.Bucket): Int = when (bucket) {
    AgendaList.Bucket.PAST -> R.string.agenda_past
    AgendaList.Bucket.TODAY -> R.string.agenda_today
    AgendaList.Bucket.THIS_WEEK -> R.string.agenda_this_week
    AgendaList.Bucket.LATER -> R.string.agenda_later
    AgendaList.Bucket.UNDATED -> R.string.agenda_undated
}

@StringRes
private fun roleName(role: Agenda.Role): Int = when (role) {
    Agenda.Role.DUE -> R.string.cell_due_at
    Agenda.Role.HAPPENS -> R.string.agenda_happens
    Agenda.Role.OPENS -> R.string.agenda_opens
    Agenda.Role.SESSION -> R.string.kind_lecture_session
}

/** A date as shown: an instant on Seoul's clock (D11), a local date as it is. */
private fun shown(value: DateValue): String = when (value) {
    is DateValue.At -> SHOWN_AT.format(value.instant)
    is DateValue.On -> value.day.date.toString()
}

private val SHOWN_AT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of(DISPLAY_ZONE))

/** The key, and test tag, of a row of the list. */
fun agendaRowKey(row: AgendaList.Row): String = "agenda:${row.key}"

const val AGENDA_LIST = "agenda-list"
const val ITEM_SCREEN = "item-screen"
const val ITEM_DUE_DATE = "item-due-date"
const val ITEM_DUE_TIME = "item-due-time"
const val ITEM_DUE_MOVE_REMINDERS = "item-due-move-reminders"
const val ITEM_REMINDER_DATE = "item-reminder-date"
const val ITEM_REMINDER_TIME = "item-reminder-time"
