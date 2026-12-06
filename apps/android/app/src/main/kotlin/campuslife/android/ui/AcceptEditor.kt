package campuslife.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import campuslife.android.R
import campuslife.android.campus.Campus
import campuslife.android.data.Review
import campuslife.wire.AcceptForm
import campuslife.wire.Cell
import campuslife.wire.CellValue
import campuslife.wire.Edits
import campuslife.wire.ItemKind
import campuslife.wire.Priority
import campuslife.wire.Progress
import campuslife.wire.Proposal
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * Accepting a card with edits (#64 decision 2): a cell for each value the user may change, holding what was proposed.
 * Each change is judged by the card's form as it is made; a value the contract refuses is told under its cell, and
 * the accept waits until none is. Times show in the display zone and are picked with date and time pickers; while the
 * Item is all-day only the day is picked.
 */
@Composable
internal fun AcceptEditor(
    card: Review.Card,
    busy: Boolean,
    notSent: Boolean,
    onAccept: (Map<Cell, CellValue>) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val form = requireNotNull(card.form) { "a card without a form is only dismissed" }
    var changes by rememberSaveable(card.suggestion.id, stateSaver = ChangesSaver) { mutableStateOf(emptyMap<Cell, CellValue>()) }
    val judged = remember(form, changes) { form.edits(changes) }
    val allDay = (changes[Cell.ALL_DAY] as? CellValue.Flag)?.on ?: form.allDay
    val kind = (card.suggestion.proposal() as? Proposal.NewItem)?.item?.kind
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(stringResource(R.string.inbox_edit), style = MaterialTheme.typography.titleMedium)
        if (card.suggestion.proposal() is Proposal.ItemPatch) Headline(card)
        for (cell in form.cells) {
            CellInput(
                cell = cell,
                form = form,
                value = changes[cell] ?: form.held(cell, allDay),
                allDay = allDay,
                kind = kind,
                cardId = card.suggestion.id,
                changed = cell in changes,
                onChange = { changes = changes + (cell to it) },
                onUndo = { changes = changes - cell },
            )
            val refused = (judged as? Edits.Invalid)?.takeIf { it.cell == cell }
            if (refused != null) Text(stringResource(InboxNames.rule(refused.rule)), color = MaterialTheme.colorScheme.error)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { onAccept(changes) }, enabled = judged is Edits.Ok && !busy) { Text(stringResource(R.string.inbox_accept)) }
            OutlinedButton(onClick = onCancel) { Text(stringResource(R.string.inbox_cancel)) }
        }
        if (notSent) {
            val notice = remember { BringIntoViewRequester() }
            Text(
                stringResource(R.string.inbox_edit_not_sent),
                Modifier.bringIntoViewRequester(notice),
                color = MaterialTheme.colorScheme.error,
            )
            LaunchedEffect(Unit) { notice.bringIntoView() }
        }
    }
}

@Composable
private fun CellInput(
    cell: Cell,
    form: AcceptForm,
    value: CellValue,
    allDay: Boolean,
    kind: ItemKind?,
    cardId: String,
    changed: Boolean,
    onChange: (CellValue) -> Unit,
    onUndo: () -> Unit,
) {
    val label = stringResource(InboxNames.cell(cell))
    when (cell) {
        Cell.TITLE, Cell.PLACE_TEXT, Cell.URL, Cell.DUE_TEXT, Cell.ELIGIBILITY_TEXT, Cell.DOCUMENTS_TEXT, Cell.SCOPE_TEXT, Cell.SUBMISSION ->
            TextInput(label, value, singleLine = true, onChange)
        Cell.BODY -> TextInput(label, value, singleLine = false, onChange)
        Cell.STARTS_AT, Cell.DUE_AT, Cell.ENDS_AT -> WhenInput(label, value as? CellValue.When, allDay, changed, onChange, onUndo)
        Cell.ALL_DAY -> {
            val on = (value as CellValue.Flag).on
            Row(
                Modifier.fillMaxWidth().toggleable(value = on, role = Role.Switch, onValueChange = { onChange(CellValue.Flag(it)) }),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(label, Modifier.weight(1f))
                Switch(checked = on, onCheckedChange = null)
            }
        }
        Cell.CATEGORY -> CategoryInput(label, (form.proposed(cell) as? CellValue.Text)?.text, value, kind, cardId, onChange)
        Cell.PROGRESS -> Choices(label, Progress.entries, (value as? CellValue.OfProgress)?.progress, InboxNames::progress) {
            onChange(CellValue.OfProgress(it))
        }
        Cell.PRIORITY -> Choices(label, Priority.entries, (value as? CellValue.OfPriority)?.priority, InboxNames::priority) {
            onChange(CellValue.OfPriority(it))
        }
    }
}

@Composable
private fun TextInput(label: String, value: CellValue, singleLine: Boolean, onChange: (CellValue) -> Unit) {
    OutlinedTextField(
        value = (value as? CellValue.Text)?.text.orEmpty(),
        onValueChange = { onChange(CellValue.Text(it)) },
        modifier = Modifier.fillMaxWidth(),
        label = { Text(label) },
        singleLine = singleLine,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> Choices(label: String, entries: List<T>, chosen: T?, name: (T) -> Int, onChoose: (T) -> Unit) {
    Text(label, style = MaterialTheme.typography.labelLarge)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (each in entries) {
            FilterChip(selected = each == chosen, onClick = { onChoose(each) }, label = { Text(stringResource(name(each))) })
        }
    }
}

/**
 * The examples of the Item's kind by name, the proposed category among them when it is none of them, and a slug the
 * user types, which the form judges as an open name (#64 decision 10). The value shown and sent is the cell's
 * [value]; whether the user is typing a slug is the input's own mode, kept over recreation, so a slug that passes
 * through an example's name while typed keeps its field. While what is typed is blank the proposal goes out.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CategoryInput(label: String, proposed: String?, value: CellValue, kind: ItemKind?, cardId: String, onChange: (CellValue) -> Unit) {
    val current = (value as? CellValue.Text)?.text
    val examples = Categories.choices(kind)
    val choices = if (proposed != null && proposed !in examples) examples + proposed else examples
    var own by rememberSaveable(cardId) { mutableStateOf(current != null && current !in choices) }
    val sent = current?.takeIf { it.isNotBlank() } ?: proposed
    Text(label, style = MaterialTheme.typography.labelLarge)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (slug in choices) {
            FilterChip(
                selected = !own && sent == slug,
                onClick = {
                    own = false
                    onChange(CellValue.Text(slug))
                },
                label = { Text(Categories.name(slug)?.let { stringResource(it) } ?: slug) },
            )
        }
        FilterChip(
            selected = own,
            onClick = {
                if (!own) onChange(CellValue.Text(""))
                own = true
            },
            label = { Text(stringResource(R.string.category_own)) },
        )
    }
    if (own) {
        OutlinedTextField(
            value = current.orEmpty(),
            onValueChange = { onChange(CellValue.Text(it)) },
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.category_own_label)) },
            singleLine = true,
        )
    }
}

private enum class Picking { DATE, TIME }

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WhenInput(label: String, value: CellValue.When?, allDay: Boolean, changed: Boolean, onChange: (CellValue) -> Unit, onUndo: () -> Unit) {
    var picking by remember { mutableStateOf<Picking?>(null) }
    Text(label, style = MaterialTheme.typography.labelLarge)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (value == null) {
            Text(stringResource(R.string.inbox_no_date), Modifier.align(Alignment.CenterVertically))
        } else {
            Text(value.date.format(DateTimeFormatter.ISO_LOCAL_DATE), Modifier.align(Alignment.CenterVertically))
            if (!allDay) Text(SHOWN_TIME.format(value.time), Modifier.align(Alignment.CenterVertically))
        }
        TextButton(onClick = { picking = Picking.DATE }) { Text(stringResource(R.string.inbox_pick_date)) }
        if (value != null && !allDay) TextButton(onClick = { picking = Picking.TIME }) { Text(stringResource(R.string.inbox_pick_time)) }
        if (changed) TextButton(onClick = onUndo) { Text(stringResource(R.string.inbox_undo)) }
    }
    when (picking) {
        Picking.DATE -> DateDialog(
            value?.date ?: LocalDate.now(ZoneId.of(Campus.DISPLAY_ZONE)),
            onPick = { onChange(CellValue.When(it, value?.time ?: LocalTime.MIDNIGHT)) },
            onDismiss = { picking = null },
        )
        Picking.TIME -> if (value != null) {
            TimeDialog(value.time, onPick = { onChange(CellValue.When(value.date, it)) }, onDismiss = { picking = null })
        }
        null -> Unit
    }
}

/** Material's date picker counts a day as the UTC midnight it starts at, whatever the zone the day is read in. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DateDialog(initial: LocalDate, onPick: (LocalDate) -> Unit, onDismiss: () -> Unit) {
    val state = rememberDatePickerState(initialSelectedDateMillis = initial.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(
                onClick = {
                    state.selectedDateMillis?.let { onPick(Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate()) }
                    onDismiss()
                },
            ) { Text(stringResource(R.string.inbox_ok)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.inbox_cancel)) } },
    ) { DatePicker(state) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TimeDialog(initial: LocalTime, onPick: (LocalTime) -> Unit, onDismiss: () -> Unit) {
    val state = rememberTimePickerState(initialHour = initial.hour, initialMinute = initial.minute, is24Hour = true)
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(
                onClick = {
                    onPick(if (state.hour == initial.hour && state.minute == initial.minute) initial else LocalTime.of(state.hour, state.minute))
                    onDismiss()
                },
            ) { Text(stringResource(R.string.inbox_ok)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.inbox_cancel)) } },
        text = { TimePicker(state) },
    )
}

private val SHOWN_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

/**
 * Keeps an editor's changes over the activity being made again, as folding the phone does: each as its cell's name and
 * a tagged text of its value.
 */
private val ChangesSaver: Saver<Map<Cell, CellValue>, ArrayList<String>> = Saver(
    save = { changes -> ArrayList(changes.map { (cell, value) -> cell.name + "=" + saved(value) }) },
    restore = { lines ->
        lines.associate { line ->
            val (cell, value) = line.split("=", limit = 2)
            Cell.valueOf(cell) to restored(value)
        }
    },
)

private fun saved(value: CellValue): String = when (value) {
    CellValue.Empty -> "E"
    is CellValue.Text -> "T" + value.text
    is CellValue.When -> "W" + LocalDateTime.of(value.date, value.time)
    is CellValue.Flag -> "F" + value.on
    is CellValue.OfProgress -> "P" + value.progress.name
    is CellValue.OfPriority -> "R" + value.priority.name
}

private fun restored(saved: String): CellValue {
    val text = saved.substring(1)
    return when (saved[0]) {
        'E' -> CellValue.Empty
        'T' -> CellValue.Text(text)
        'W' -> LocalDateTime.parse(text).let { CellValue.When(it.toLocalDate(), it.toLocalTime()) }
        'F' -> CellValue.Flag(text.toBooleanStrict())
        'P' -> CellValue.OfProgress(Progress.valueOf(text))
        'R' -> CellValue.OfPriority(Priority.valueOf(text))
        else -> error("not a saved cell value: $saved")
    }
}
