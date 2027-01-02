package campuslife.android.ui

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import campuslife.android.R
import campuslife.android.agenda.AgendaList
import campuslife.android.agenda.ItemChange
import campuslife.android.agenda.ItemCreate
import campuslife.android.agenda.ItemEdits
import campuslife.android.data.UserData
import campuslife.android.keys.Act
import campuslife.android.keys.Does
import campuslife.wire.Agenda
import campuslife.wire.DISPLAY_ZONE
import campuslife.wire.DateValue
import campuslife.wire.Progress
import campuslife.wire.Reminders
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * The "할 일" tab: the list, which reports a row pressed through [AgendaModel.open] and opens nothing itself (#117), and
 * beside it or in its place the Item [AgendaModel.openItem] names or the create form. Back closes whichever is open (#15).
 */
@Composable
fun AgendaScreen(layout: AppLayout, model: AgendaModel, modifier: Modifier = Modifier, onThrowAway: ((UserData.ItemView) -> Unit)? = null) {
    val open by model.openItem.collectAsStateWithLifecycle()
    val items by model.items.collectAsStateWithLifecycle()
    val conflicted by model.conflicted.collectAsStateWithLifecycle()
    val list by model.list.collectAsStateWithLifecycle()
    val undo by model.lastCheck.collectAsStateWithLifecycle()
    val creating by model.creator.form.collectAsStateWithLifecycle()
    val waiting by model.creator.waiting.collectAsStateWithLifecycle()
    val courses by model.courses.collectAsStateWithLifecycle()
    val lost by model.creator.lost.collectAsStateWithLifecycle()
    val editsFailed by model.editor.failed.collectAsStateWithLifecycle()
    // A day turned while the screen was away buckets the list anew. Leaving the tab ends "되돌리기" (MainActivity), and a
    // screen made again, as turned or folded, keeps it.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { model.lookAgain() }
    // Kept here, as one pane has the list go while something is open.
    val scrolled = rememberLazyListState()
    var unfolded by rememberSaveable { mutableStateOf(emptySet<AgendaList.Fold>()) }
    val detailOpen = creating != null || open != null
    BackHandler(enabled = detailOpen, onBack = model::close)
    Panes(
        layout,
        detailOpen,
        modifier,
        detailTitle = when {
            creating != null -> stringResource(if (creating?.of == null) R.string.agenda_create else R.string.item_edit)
            open != null -> items?.let { shown -> shown.firstOrNull { it.id == open }?.title ?: stringResource(R.string.item_missing) }
            else -> null
        },
        list = {
            AgendaRows(
                list,
                undo != null,
                lost,
                onOpen = model::open,
                onCheck = model::check,
                onUncheck = model::uncheck,
                onUndo = model::undo,
                onDismissLost = model.creator::dismissLost,
                state = scrolled,
                onCreate = model.creator::start,
                isFormWaiting = null in waiting,
                open = open,
                // The one open says so itself.
                editsFailed = items.orEmpty().filter { it.id in editsFailed && it.id != open },
                onDismissEdit = model.editor::dismissFailed,
                unfolded = unfolded,
                onFold = { unfolded = if (it in unfolded) unfolded - it else unfolded + it },
            )
        },
        detail = {
            AgendaDetail(
                model,
                onClose = model::close,
                onThrowAway = onThrowAway?.let { throwAway ->
                    { view ->
                        model.close()
                        throwAway(view)
                    }
                },
            )
        },
    )
}

/**
 * The Item [AgendaModel.openItem] names, or the create form over it, as the "할 일" tab and the search show it. [onClose] is what
 * its way back does, and [onThrowAway] closes the Item too.
 */
@Composable
internal fun AgendaDetail(model: AgendaModel, onClose: () -> Unit, onThrowAway: ((UserData.ItemView) -> Unit)? = null) {
    val open by model.openItem.collectAsStateWithLifecycle()
    val items by model.items.collectAsStateWithLifecycle()
    val conflicted by model.conflicted.collectAsStateWithLifecycle()
    val creating by model.creator.form.collectAsStateWithLifecycle()
    val waiting by model.creator.waiting.collectAsStateWithLifecycle()
    val courses by model.courses.collectAsStateWithLifecycle()
    val id = open
    when {
        creating != null -> key(creating?.id) { ItemCreateScreen(model.creator, courses) }
        // Each Item from its top, and not where the one before it was scrolled to.
        id != null -> key(id) {
            ItemScreen(
                items?.let { shown -> ItemShown.of(shown.firstOrNull { it.id == id }) },
                conflicted = id in conflicted,
                onClose = onClose,
                editor = model.editor,
                onEdit = model.creator::change,
                isFormWaiting = id in waiting,
                beyondBody = model.beyondBody,
                onThrowAway = onThrowAway,
            )
        }
        else -> Text(stringResource(R.string.agenda_none_open), Modifier.padding(16.dp))
    }
}

/** Says that something half typed waits where this stands: nothing else tells of it. */
@Composable
internal fun Waits() = Text(stringResource(R.string.campus_edit_kept), style = MaterialTheme.typography.bodySmall)

/** What the Item screen shows of an Item: [Missing] when this device does not have it (#117 decision 8). */
sealed interface ItemShown {
    data object Missing : ItemShown

    data class Here(val view: UserData.ItemView) : ItemShown

    companion object {
        fun of(view: UserData.ItemView?): ItemShown = view?.let(::Here) ?: Missing
    }
}

/**
 * The list of decision 3, bucket by bucket, with a check of decision 4 on each row that takes one. Above it, in sight
 * however far it is scrolled, "되돌리기" while the last check can be taken back ([undoable]), and what the store failed
 * (#205): a create form's save [lost] after the form closed until [onDismissLost], and the last edit or check of each of
 * [editsFailed] until [onDismissEdit]. A row pressed is reported through [onOpen]; the list opens nothing, and shows the
 * rows of the Item [open] as selected. At its end stand those no bucket has, in sight while [unfolded]. Under what makes a new
 * one it says when a form half typed [isFormWaiting] there.
 */
@Composable
fun AgendaRows(
    list: AgendaList?,
    undoable: Boolean,
    lost: ItemCreator.Lost?,
    onOpen: (String) -> Unit,
    onCheck: (AgendaList.Row) -> Unit,
    onUncheck: (AgendaList.Row) -> Unit,
    onUndo: () -> Unit,
    onDismissLost: () -> Unit,
    modifier: Modifier = Modifier,
    state: LazyListState = rememberLazyListState(),
    onCreate: (() -> Unit)? = null,
    isFormWaiting: Boolean = false,
    open: String? = null,
    editsFailed: List<UserData.ItemView> = emptyList(),
    onDismissEdit: (itemId: String) -> Unit = {},
    unfolded: Set<AgendaList.Fold> = emptySet(),
    onFold: (AgendaList.Fold) -> Unit = {},
) = Column(modifier.fillMaxSize()) {
    val line = Modifier.padding(horizontal = 16.dp)
    StatusArea(
        buildList {
            if (undoable) {
                add(
                    StatusLine("undo") {
                        Row(line, verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.agenda_checked), Modifier.weight(1f))
                            TextButton(onClick = onUndo) { Text(stringResource(R.string.agenda_undo)) }
                        }
                    },
                )
            }
            if (lost != null) add(StatusLine("lost") { LostSave(lost, onDismissLost, line) })
            for (item in editsFailed) {
                add(
                    StatusLine("edit:${item.id}") {
                        ToldLine(stringResource(R.string.item_lost, item.title), item.title, { onDismissEdit(item.id) }, line, onOpen = { onOpen(item.id) })
                    },
                )
            }
        },
        each = true,
    )
    if (list == null) {
        Text(stringResource(R.string.agenda_loading), Modifier.padding(16.dp))
        return@Column
    }
    LazyColumn(
        Modifier.weight(1f).fillMaxWidth().testTag(AGENDA_LIST),
        state,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (onCreate != null) {
            item(key = "create") {
                Column {
                    TextButton(onClick = onCreate, modifier = Modifier.testTag(AGENDA_CREATE)) { Text(stringResource(R.string.agenda_create)) }
                    if (isFormWaiting) Waits()
                }
            }
        }
        if (list.rows.isEmpty() && list.folded.isEmpty()) item(key = "empty") { Text(stringResource(R.string.agenda_empty)) }
        for (bucket in AgendaList.Bucket.entries) {
            val rows = list.buckets[bucket].orEmpty()
            if (rows.isEmpty()) continue
            item(key = "bucket:${bucket.name}") {
                Text(stringResource(bucketName(bucket)), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
            }
            items(rows, key = { agendaRowKey(it) }) { row -> AgendaRow(row, row.itemId == open, onOpen, onCheck, onUncheck) }
        }
        for (fold in AgendaList.Fold.entries) {
            val rows = list.folded[fold].orEmpty()
            if (rows.isEmpty()) continue
            val isShown = fold in unfolded
            item(key = "fold:${fold.name}") {
                TextButton(onClick = { onFold(fold) }, modifier = Modifier.testTag(AGENDA_FOLD + fold.name).semantics { heading() }) {
                    Text(stringResource(if (isShown) R.string.agenda_hide else R.string.agenda_show, stringResource(foldName(fold)), rows.size))
                }
            }
            if (isShown) items(rows, key = { agendaRowKey(it) }) { row -> AgendaRow(row, row.itemId == open, onOpen, onCheck, onUncheck) }
        }
    }
}

@Composable
private fun AgendaRow(
    row: AgendaList.Row,
    open: Boolean,
    onOpen: (String) -> Unit,
    onCheck: (AgendaList.Row) -> Unit,
    onUncheck: (AgendaList.Row) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (row.checkable) {
            val named = stringResource(R.string.agenda_check_named, row.title)
            Checkbox(
                checked = row.checked,
                onCheckedChange = { if (it) onCheck(row) else onUncheck(row) },
                modifier = Modifier.semantics { contentDescription = named },
            )
        }
        val shown = if (open) Modifier.background(MaterialTheme.colorScheme.secondaryContainer).semantics { selected = true } else Modifier
        AgendaRowText(row, Modifier.weight(1f).then(shown).clickable { onOpen(row.itemId) }.padding(vertical = 4.dp))
    }
}

/**
 * What a row says, here and on home: its title, what it is and when, and whether an edit of it was lost. With no check
 * beside it, [done] has it say that it is done.
 */
@Composable
internal fun AgendaRowText(row: AgendaList.Row, modifier: Modifier = Modifier, done: Boolean = false) {
    Column(modifier) {
        Text(row.title)
        val line = listOfNotNull(
            row.role?.let { stringResource(roleName(it)) },
            row.start?.let { start -> listOfNotNull(shown(start), row.end?.let(::shown)).joinToString(" ~ ") },
            stringResource(R.string.progress_completed).takeIf { done && row.checked },
            stringResource(R.string.progress_cancelled).takeIf { row.cancelled },
        ).joinToString(" · ")
        if (line.isNotEmpty()) Text(line, style = MaterialTheme.typography.bodySmall)
        if (row.conflicted) Text(stringResource(R.string.agenda_conflict), color = MaterialTheme.colorScheme.error)
    }
}

/**
 * The Item [shown]: its kind, progress, dates and reminders in Seoul, its body and what the Capture it was made of says
 * [beyondBody]; with an [editor], its progress, its reminders and its due time change here (#117 decision 6). Null while the
 * Items are read. [onEdit] opens the form that changes it, which may be one half typed that [isFormWaiting], and [onThrowAway]
 * throws it away.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ItemScreen(
    shown: ItemShown?,
    conflicted: Boolean,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    editor: ItemEditor? = null,
    onEdit: ((UserData.ItemView) -> Unit)? = null,
    isFormWaiting: Boolean = false,
    beyondBody: (itemId: String) -> String? = { null },
    onThrowAway: ((UserData.ItemView) -> Unit)? = null,
) {
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp).testTag(ITEM_SCREEN),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = onClose) { Text(stringResource(R.string.item_back)) }
            val isTypingDue = shown is ItemShown.Here && editor?.due?.collectAsStateWithLifecycle()?.value?.itemId == shown.view.id
            if (onEdit != null && shown is ItemShown.Here) TextButton({ onEdit(shown.view) }, enabled = !isTypingDue) { Text(stringResource(R.string.item_edit)) }
            if (onThrowAway != null && shown is ItemShown.Here) TextButton({ onThrowAway(shown.view) }) { Text(stringResource(R.string.trash_throw)) }
        }
        if (isFormWaiting) Waits()
        when (shown) {
            null -> Text(stringResource(R.string.agenda_loading))
            ItemShown.Missing -> Text(stringResource(R.string.item_missing))
            is ItemShown.Here -> ItemDetails(shown.view, conflicted, editor, beyondBody)
        }
    }
}

@Composable
private fun ItemDetails(view: UserData.ItemView, conflicted: Boolean, editor: ItemEditor?, beyondBody: (String) -> String?) {
    val item = AgendaList.itemOf(view)
    Text(view.title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
    Text(kindName(view.kind))
    if (conflicted) Text(stringResource(R.string.agenda_conflict), color = MaterialTheme.colorScheme.error)
    if (item == null) return
    val progress = Agenda.progressOf(item.fields)
    val choices = ItemEdits.progressChoices(view.kind)
    if (editor != null && choices.isNotEmpty()) {
        ProgressChoices(choices, progress) { editor.setProgress(view, it) }
    } else {
        progress?.let { Text("${stringResource(R.string.cell_progress)} · ${stringResource(InboxNames.progress(it))}") }
    }
    for ((label, value) in listOf(R.string.cell_starts_at to item.startsAt, R.string.cell_ends_at to item.endsAt)) {
        value?.let { Text("${stringResource(label)} · ${shown(it)}") }
    }
    val held = ItemEdits.held(item.fields)
    val dated = editor?.takeIf { view.kind in ItemEdits.DATED }
    // A reminders array with one this build cannot read is shown as far as it reads and not edited; the due time
    // still moves here, its reminders staying where they are (the contract lets due_at go alone).
    // One form at a time: while the due time is typed, its reminders are edited by the move alone.
    val typingDue = editor?.due?.collectAsStateWithLifecycle()?.value?.itemId == view.id
    val remindersEdited = dated?.takeIf { held != null && !typingDue }
    item.dueAt?.let { Text("${stringResource(R.string.cell_due_at)} · ${shown(it)}") }
    if (dated != null && (ItemCreate.Dates.of(view.kind) != ItemCreate.Dates.SPAN || item.dueAt != null)) DueEdit(view, item.allDay == true, canMove = item.dueAt != null && !held.isNullOrEmpty(), dated)
    val reminders = held ?: ItemEdits.readable(item.fields)
    if (reminders.isNotEmpty() || dated != null) Text(stringResource(R.string.item_reminders), style = MaterialTheme.typography.titleSmall)
    if (dated != null && held == null) Text(stringResource(R.string.item_reminders_unread), style = MaterialTheme.typography.bodySmall)
    // Shown in time order; the array goes out as it is held (decision 9).
    for (at in reminders.sorted()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(shown(DateValue.At(at)), Modifier.weight(1f))
            if (remindersEdited != null) {
                val named = stringResource(R.string.item_reminder_remove, shown(DateValue.At(at)))
                TextButton(onClick = { remindersEdited.removeReminder(view, at) }, Modifier.semantics { contentDescription = named }) {
                    Text(stringResource(R.string.item_remove))
                }
            }
        }
    }
    Reminders.late(item.dueAt, reminders).takeIf { it.isNotEmpty() }?.let { late ->
        Text(stringResource(R.string.item_late, late.sorted().joinToString(", ") { shown(DateValue.At(it)) }), color = MaterialTheme.colorScheme.error)
    }
    if (remindersEdited != null) ReminderAdd(view, remindersEdited)
    Refusal(view.id, editor)
    Failed(view.id, editor)
    item.body?.let { Words(it) }
    BeyondBody(view.id, beyondBody)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProgressChoices(choices: List<Progress?>, chosen: Progress?, onChoose: (Progress?) -> Unit) {
    Text(stringResource(R.string.cell_progress), style = MaterialTheme.typography.labelLarge)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (choice in choices) {
            val name = choice?.let { stringResource(InboxNames.progress(it)) } ?: stringResource(R.string.item_progress_none)
            FilterChip(selected = choice == chosen, onClick = { onChoose(choice) }, label = { Text(name) })
        }
    }
}

/** The due time typed in the Item's own shape, its reminders moved with it and the late ones warned of, as Wire reads them. */
@Composable
private fun DueEdit(view: UserData.ItemView, allDay: Boolean, canMove: Boolean, editor: ItemEditor) {
    val draft by editor.due.collectAsStateWithLifecycle()
    val typing = draft?.takeIf { it.itemId == view.id }
    var isAsked by remember { mutableStateOf(false) }
    if (typing == null) {
        TextButton(onClick = {
            isAsked = true
            editor.startDue(view)
        }) { Text(stringResource(R.string.item_due_move)) }
        return
    }
    val typable = !typing.saving
    Does(Act.SAVE, enabled = typable) { editor.saveDue(view) }
    // What was left half typed is there as the Item opens, and takes nothing.
    val first = if (isAsked) Modifier.firstFocus() else Modifier
    DraftField(
        value = typing.date,
        onValueChange = { editor.typeDue(it, typing.time) },
        label = { Text(stringResource(R.string.item_date)) },
        enabled = typable,
        singleLine = true,
        modifier = first.testTag(ITEM_DUE_DATE),
    )
    if (!allDay) {
        DraftField(
            value = typing.time,
            onValueChange = { editor.typeDue(typing.date, it) },
            label = { Text(stringResource(R.string.item_time)) },
            enabled = typable,
            singleLine = true,
            modifier = Modifier.testTag(ITEM_DUE_TIME),
        )
    }
    if (ItemChange.draftOf(view).dates == ItemCreate.Dates.DUE) Text(stringResource(R.string.item_due_shape), style = MaterialTheme.typography.bodySmall)
    RemindersWithDue(canMove, typing.moveReminders, (editor.plan(view) as? ItemEdits.DueChange.Saves)?.move, typable, onMoves = editor::moveRemindersWithDue)
    Row {
        TextButton(onClick = { editor.saveDue(view) }, enabled = typable) { Text(stringResource(R.string.item_save)) }
        TextButton(onClick = editor::cancelDue) { Text(stringResource(R.string.item_cancel)) }
    }
}

/** Whether the reminders go with a due time being typed, or a start when it [isStart], asked where there [canMove] any, and what [move] does to them. */
@Composable
internal fun RemindersWithDue(canMove: Boolean, moves: Boolean, move: ItemEdits.DueMove?, enabled: Boolean, isStart: Boolean = false, onMoves: (Boolean) -> Unit) {
    fun listed(reminders: List<Instant>) = reminders.sorted().joinToString(", ") { shown(DateValue.At(it)) }
    if (canMove) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = moves, onCheckedChange = onMoves, modifier = Modifier.testTag(ITEM_DUE_MOVE_REMINDERS), enabled = enabled)
            Text(stringResource(R.string.item_due_move_reminders))
        }
    }
    if (move == null) return
    move.reminders?.let { Text(stringResource(R.string.item_due_moved, listed(it))) }
    if (move.notMoved) Text(stringResource(if (move.reshaped) R.string.item_due_reshaped else R.string.item_due_not_moved))
    if (move.merged) Text(stringResource(R.string.item_due_merged))
    if (move.late.isNotEmpty()) {
        Text(stringResource(if (isStart) R.string.item_start_late else R.string.item_due_late, listed(move.late)), color = MaterialTheme.colorScheme.error)
    }
}

@Composable
private fun ReminderAdd(view: UserData.ItemView, editor: ItemEditor) {
    val draft by editor.reminder.collectAsStateWithLifecycle()
    val typing = draft?.takeIf { it.itemId == view.id } ?: ItemEditor.ReminderDraft(view.id, "", "")
    Does(Act.SAVE, enabled = typing.date.isNotEmpty() || typing.time.isNotEmpty()) { editor.addReminder(view) }
    DraftField(
        value = typing.date,
        onValueChange = { editor.typeReminder(view.id, it, typing.time) },
        label = { Text(stringResource(R.string.item_date)) },
        singleLine = true,
        modifier = Modifier.testTag(ITEM_REMINDER_DATE),
    )
    DraftField(
        value = typing.time,
        onValueChange = { editor.typeReminder(view.id, typing.date, it) },
        label = { Text(stringResource(R.string.item_time)) },
        singleLine = true,
        modifier = Modifier.testTag(ITEM_REMINDER_TIME),
    )
    TextButton(onClick = { editor.addReminder(view) }) { Text(stringResource(R.string.item_reminder_add)) }
}

@Composable
private fun Refusal(itemId: String, editor: ItemEditor?) {
    if (editor == null) return
    val refused by editor.refusal.collectAsStateWithLifecycle()
    val why = refused?.takeIf { it.itemId == itemId }?.why ?: return
    val text = when (why) {
        ItemEdits.Refusal.TOO_LONG -> R.string.words_too_long
        ItemEdits.Refusal.NOT_A_TIME -> R.string.item_refused_not_a_time
        ItemEdits.Refusal.ALREADY_THERE -> R.string.item_refused_already_there
        ItemEdits.Refusal.OUT_OF_YEARS -> R.string.item_refused_out_of_years
        ItemEdits.Refusal.DUE_OPEN -> R.string.item_refused_due_open
    }
    Text(stringResource(text), color = MaterialTheme.colorScheme.error)
}

@Composable
private fun Failed(itemId: String, editor: ItemEditor?) {
    if (editor == null) return
    val failed by editor.failed.collectAsStateWithLifecycle()
    if (itemId in failed) BroughtNotice(stringResource(R.string.item_failed))
}

@StringRes
internal fun bucketName(bucket: AgendaList.Bucket): Int = when (bucket) {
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

private fun foldName(fold: AgendaList.Fold): Int = when (fold) {
    AgendaList.Fold.LATER -> R.string.agenda_far
    AgendaList.Fold.PAST -> R.string.agenda_long_past
    AgendaList.Fold.DONE -> R.string.agenda_done
}

/** The key, and test tag, of a row of the list. */
fun agendaRowKey(row: AgendaList.Row): String = "agenda:${row.key}"

const val AGENDA_LIST = "agenda-list"
/** Before the name of an [AgendaList.Fold]. */
const val AGENDA_FOLD = "agenda-fold-"
const val ITEM_SCREEN = "item-screen"
const val ITEM_DUE_DATE = "item-due-date"
const val ITEM_DUE_TIME = "item-due-time"
const val ITEM_DUE_MOVE_REMINDERS = "item-due-move-reminders"
const val ITEM_REMINDER_DATE = "item-reminder-date"
const val ITEM_REMINDER_TIME = "item-reminder-time"
