package campuslife.android.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import campuslife.android.R
import campuslife.android.agenda.ItemCreate
import campuslife.wire.DISPLAY_ZONE
import campuslife.wire.ItemKind
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * The create form of decision 7: a task or an event, once or each week. Once, it takes reminders; repeating, its dates
 * and times come from the repeat and it takes none, as on the Hub's repeat form.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ItemCreateScreen(creator: ItemCreator, modifier: Modifier = Modifier) {
    val typed by creator.draft.collectAsStateWithLifecycle()
    val reminder by creator.reminder.collectAsStateWithLifecycle()
    val refusal by creator.refusal.collectAsStateWithLifecycle()
    val saving by creator.saving.collectAsStateWithLifecycle()
    val failed by creator.failed.collectAsStateWithLifecycle()
    val draft = typed ?: return
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp).testTag(CREATE_SCREEN),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        TextButton(onClick = creator::cancel) { Text(stringResource(R.string.item_back)) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (kind in ItemCreate.KINDS) {
                FilterChip(
                    selected = draft.kind == kind,
                    onClick = { creator.type { it.copy(kind = kind) } },
                    label = { Text(kindName(kind)) },
                )
            }
        }
        Field(draft.title, R.string.create_title, CREATE_TITLE) { value -> creator.type { it.copy(title = value) } }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(
                checked = draft.repeat,
                onCheckedChange = { on -> creator.type { it.copy(repeat = on) } },
                modifier = Modifier.testTag(CREATE_REPEAT),
            )
            Text(stringResource(R.string.create_repeat))
        }
        if (draft.repeat) Repeat(draft, creator) else Once(draft, reminder, creator)
        refusal?.let { Text(stringResource(refusalText(it)), color = MaterialTheme.colorScheme.error) }
        if (failed) Text(stringResource(R.string.create_failed), color = MaterialTheme.colorScheme.error)
        TextButton(onClick = { creator.save() }, enabled = !saving, modifier = Modifier.testTag(CREATE_SAVE)) { Text(stringResource(R.string.create_save)) }
    }
}

@Composable
private fun Once(draft: ItemCreate.Draft, reminder: ItemCreator.Reminder, creator: ItemCreator) {
    val task = draft.kind == ItemKind.TASK
    Field(draft.date, if (task) R.string.create_task_date else R.string.create_event_date, CREATE_DATE) { value ->
        creator.type { it.copy(date = value) }
    }
    Field(draft.time, if (task) R.string.create_task_time else R.string.create_event_time, CREATE_TIME) { value ->
        creator.type { it.copy(time = value) }
    }
    if (!task) {
        Field(draft.endDate, R.string.create_event_end_date, CREATE_END_DATE) { value -> creator.type { it.copy(endDate = value) } }
        Field(draft.endTime, R.string.create_event_end, CREATE_END) { value -> creator.type { it.copy(endTime = value) } }
    }
    Text(stringResource(R.string.item_reminders), style = MaterialTheme.typography.titleSmall)
    for (at in draft.reminders.sorted()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(MOMENT.format(at), Modifier.weight(1f))
            TextButton(onClick = { creator.removeReminder(at) }) { Text(stringResource(R.string.item_remove)) }
        }
    }
    Field(reminder.date, R.string.item_date, CREATE_REMINDER_DATE) { creator.typeReminder(it, reminder.time) }
    Field(reminder.time, R.string.item_time, CREATE_REMINDER_TIME) { creator.typeReminder(reminder.date, it) }
    TextButton(onClick = creator::addReminder) { Text(stringResource(R.string.item_reminder_add)) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Repeat(draft: ItemCreate.Draft, creator: ItemCreator) {
    val names = stringArrayResource(R.array.weekdays)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (day in 1..7) {
            FilterChip(
                selected = day in draft.weekdays,
                onClick = { creator.type { it.copy(weekdays = if (day in it.weekdays) it.weekdays - day else it.weekdays + day) } },
                label = { Text(names[day - 1]) },
            )
        }
    }
    Field(draft.start, R.string.create_repeat_start, CREATE_REPEAT_START) { value -> creator.type { it.copy(start = value) } }
    Field(draft.end, R.string.create_repeat_end, CREATE_REPEAT_END) { value -> creator.type { it.copy(end = value) } }
    Field(draft.from, R.string.create_repeat_from, CREATE_REPEAT_FROM) { value -> creator.type { it.copy(from = value) } }
    Field(draft.until, R.string.create_repeat_until, CREATE_REPEAT_UNTIL) { value -> creator.type { it.copy(until = value) } }
    Text(stringResource(R.string.create_repeat_note), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun Field(value: String, @StringRes label: Int, tag: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(stringResource(label)) },
        singleLine = true,
        modifier = Modifier.testTag(tag),
    )
}

@StringRes
private fun refusalText(why: ItemCreate.Refusal): Int = when (why) {
    ItemCreate.Refusal.NO_TITLE -> R.string.create_refused_no_title
    ItemCreate.Refusal.NOT_A_KIND -> R.string.create_refused_not_a_kind
    ItemCreate.Refusal.NOT_A_TIME -> R.string.item_refused_not_a_time
    ItemCreate.Refusal.NO_START -> R.string.create_refused_no_start
    ItemCreate.Refusal.ENDS_BEFORE_START -> R.string.create_refused_ends_before_start
    ItemCreate.Refusal.OUT_OF_YEARS -> R.string.item_refused_out_of_years
    ItemCreate.Refusal.REMINDER_TWICE -> R.string.item_refused_already_there
    ItemCreate.Refusal.REMINDERS_ON_REPEAT -> R.string.create_refused_reminders_on_repeat
    ItemCreate.Refusal.NO_WEEKDAY -> R.string.create_refused_no_weekday
    ItemCreate.Refusal.NO_UNTIL -> R.string.create_refused_no_until
    ItemCreate.Refusal.UNTIL_BEFORE_FROM -> R.string.create_refused_until_before_from
    ItemCreate.Refusal.TOO_MANY -> R.string.create_refused_too_many
    ItemCreate.Refusal.NO_DAY -> R.string.create_refused_no_day
}

private val MOMENT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of(DISPLAY_ZONE))

const val CREATE_SCREEN = "create-screen"
const val CREATE_TITLE = "create-title"
const val CREATE_REPEAT = "create-repeat"
const val CREATE_DATE = "create-date"
const val CREATE_TIME = "create-time"
const val CREATE_END = "create-end"
const val CREATE_END_DATE = "create-end-date"
const val CREATE_REMINDER_DATE = "create-reminder-date"
const val CREATE_REMINDER_TIME = "create-reminder-time"
const val CREATE_REPEAT_START = "create-repeat-start"
const val CREATE_REPEAT_END = "create-repeat-end"
const val CREATE_REPEAT_FROM = "create-repeat-from"
const val CREATE_REPEAT_UNTIL = "create-repeat-until"
const val CREATE_SAVE = "create-save"
const val AGENDA_CREATE = "agenda-create"
