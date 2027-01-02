package campuslife.android.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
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
import campuslife.android.agenda.ItemChange
import campuslife.android.agenda.ItemCreate
import campuslife.android.cards.StudyCourse
import campuslife.android.keys.Act
import campuslife.android.keys.Does
import campuslife.wire.DISPLAY_ZONE
import campuslife.wire.ItemKind
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * The form of decision 7: what has a time, once, or of a task or an event each week. Once, it takes reminders; repeating, its
 * dates and times come from the repeat and it takes none, as on the Hub's repeat form. Over an Item it changes that (D55),
 * whose kind stays; and it is the form of a card, which has no time. While its save is stored it takes no typing and its cancel still closes it (#205). [courses] are those an
 * assignment or an exam is of.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ItemCreateScreen(creator: ItemCreator, courses: List<StudyCourse>, modifier: Modifier = Modifier) {
    val open by creator.form.collectAsStateWithLifecycle()
    val saving by creator.savingForm.collectAsStateWithLifecycle()
    val lost by creator.lost.collectAsStateWithLifecycle()
    val form = open ?: return
    val draft = form.draft
    val typable = saving != form.id
    Does(Act.SAVE, enabled = saving == null) { creator.save() }
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp).testTag(CREATE_SCREEN),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        // This alone ends what is typed: back leaves it for the next time (D55).
        TextButton(onClick = creator::cancel) { Text(stringResource(R.string.item_cancel)) }
        lost?.let { LostSave(it, creator::dismissLost) }
        val isCard = draft.kind == ItemKind.FLASHCARD
        if (form.of != null || isCard) Text(kindName(draft.kind)) else FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (kind in ItemCreate.KINDS) {
                FilterChip(
                    selected = draft.kind == kind,
                    onClick = { creator.type { it.copy(kind = kind) } },
                    label = { Text(kindName(kind)) },
                    enabled = typable,
                )
            }
        }
        draft.lecture?.let { Text(stringResource(R.string.cards_of_lecture, it.title), style = MaterialTheme.typography.bodySmall) }
        Field(draft.title, if (isCard) R.string.cards_front else R.string.create_title, CREATE_TITLE, typable, Modifier.firstFocus()) { value -> creator.type { it.copy(title = value) } }
        if (draft.kind in ItemCreate.TAKES_COURSE) {
            val has = { id: String -> courses.any { it.id == id } }
            val chosen = form.withCourse(has).courseId
            CourseChoice(courses, chosen, typable, canBeNone = draft.kind !in ItemCreate.OF_COURSE) { id -> creator.type { it.copy(courseId = id) } }
            if (chosen != null && !has(chosen)) Text(stringResource(R.string.create_course_gone), style = MaterialTheme.typography.bodySmall)
        }
        val repeats = form.of == null && draft.kind in ItemCreate.REPEATED
        if (repeats) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = draft.repeat,
                    onCheckedChange = { on -> creator.type { it.copy(repeat = on) } },
                    modifier = Modifier.testTag(CREATE_REPEAT),
                    enabled = typable,
                )
                Text(stringResource(R.string.create_repeat))
            }
        }
        if (repeats && draft.repeat) {
            Repeat(draft, creator, typable)
        } else {
            if (draft.asks != ItemCreate.Dates.NONE) Dates(draft, creator, typable)
            form.of?.let { of ->
                val isStart = draft.asks == ItemCreate.Dates.SPAN
                RemindersWithDue(ItemChange.movesReminders(of, draft), draft.moveReminders, ItemChange.dueMove(of, draft), typable, isStart) { on ->
                    creator.type { it.copy(moveReminders = on) }
                }
            }
            if (form.of?.let(ItemChange::takesReminders) ?: !isCard) ReminderFields(draft, form.reminder, creator, typable)
        }
        DraftField(
            value = draft.body,
            onValueChange = { value -> creator.type { it.copy(body = value) } },
            modifier = Modifier.fillMaxWidth().testTag(CREATE_BODY),
            label = { Text(stringResource(if (isCard) R.string.cards_back else R.string.cell_body)) },
            enabled = typable,
        )
        if (isCard && form.of != null) Text(stringResource(R.string.cards_changed_keeps), style = MaterialTheme.typography.bodySmall)
        form.refusal?.let { Text(stringResource(refusalText(it)), color = MaterialTheme.colorScheme.error) }
        if (form.failed) Text(stringResource(R.string.create_failed), color = MaterialTheme.colorScheme.error)
        TextButton(onClick = { creator.save() }, enabled = saving == null, modifier = Modifier.testTag(CREATE_SAVE)) {
            Text(stringResource(if (form.of == null) R.string.create_save else R.string.item_save))
        }
    }
}

/** A save the store failed after its form closed, on the "할 일" tab and the form open (#205), until [onDismiss]. */
@Composable
fun LostSave(lost: ItemCreator.Lost, onDismiss: () -> Unit, modifier: Modifier = Modifier) =
    ToldLine(stringResource(R.string.create_lost, lost.title, lost.count), lost.title, onDismiss, modifier)

/** The course chosen of [courses], or none where it [canBeNone]. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CourseChoice(courses: List<StudyCourse>, chosen: String?, enabled: Boolean, canBeNone: Boolean = false, onChoose: (String?) -> Unit) {
    Text(stringResource(R.string.kind_course), style = MaterialTheme.typography.titleSmall)
    if (courses.isEmpty()) return Text(stringResource(R.string.create_no_course))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (canBeNone) FilterChip(selected = chosen == null, onClick = { onChoose(null) }, label = { Text(stringResource(R.string.create_course_none)) }, enabled = enabled)
        for (course in courses) FilterChip(selected = course.id == chosen, onClick = { onChoose(course.id) }, label = { Text(course.title) }, enabled = enabled)
    }
}

@Composable
private fun Dates(draft: ItemCreate.Draft, creator: ItemCreator, typable: Boolean) {
    val isDue = draft.asks == ItemCreate.Dates.DUE
    Field(draft.date, if (isDue) R.string.create_task_date else R.string.create_event_date, CREATE_DATE, typable) { value ->
        creator.type { it.copy(date = value) }
    }
    Field(draft.time, if (isDue) R.string.create_task_time else R.string.create_event_time, CREATE_TIME, typable) { value ->
        creator.type { it.copy(time = value) }
    }
    if (!isDue) {
        Field(draft.endDate, R.string.create_event_end_date, CREATE_END_DATE, typable) { value -> creator.type { it.copy(endDate = value) } }
        Field(draft.endTime, R.string.create_event_end, CREATE_END, typable) { value -> creator.type { it.copy(endTime = value) } }
    }
}

@Composable
private fun ReminderFields(draft: ItemCreate.Draft, reminder: ItemCreator.Reminder, creator: ItemCreator, typable: Boolean) {
    Text(stringResource(R.string.item_reminders), style = MaterialTheme.typography.titleSmall)
    for (at in draft.reminders.sorted()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(MOMENT.format(at), Modifier.weight(1f))
            TextButton(onClick = { creator.removeReminder(at) }, enabled = typable) { Text(stringResource(R.string.item_remove)) }
        }
    }
    Field(reminder.date, R.string.item_date, CREATE_REMINDER_DATE, typable) { creator.typeReminder(it, reminder.time) }
    Field(reminder.time, R.string.item_time, CREATE_REMINDER_TIME, typable) { creator.typeReminder(reminder.date, it) }
    TextButton(onClick = creator::addReminder, enabled = typable) { Text(stringResource(R.string.item_reminder_add)) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Repeat(draft: ItemCreate.Draft, creator: ItemCreator, typable: Boolean) {
    val names = stringArrayResource(R.array.weekdays)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (day in 1..7) {
            FilterChip(
                selected = day in draft.weekdays,
                onClick = { creator.type { it.copy(weekdays = if (day in it.weekdays) it.weekdays - day else it.weekdays + day) } },
                label = { Text(names[day - 1]) },
                enabled = typable,
            )
        }
    }
    Field(draft.start, R.string.create_repeat_start, CREATE_REPEAT_START, typable) { value -> creator.type { it.copy(start = value) } }
    Field(draft.end, R.string.create_repeat_end, CREATE_REPEAT_END, typable) { value -> creator.type { it.copy(end = value) } }
    Field(draft.from, R.string.create_repeat_from, CREATE_REPEAT_FROM, typable) { value -> creator.type { it.copy(from = value) } }
    Field(draft.until, R.string.create_repeat_until, CREATE_REPEAT_UNTIL, typable) { value -> creator.type { it.copy(until = value) } }
    Text(stringResource(R.string.create_repeat_note), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun Field(value: String, @StringRes label: Int, tag: String, enabled: Boolean, modifier: Modifier = Modifier, onChange: (String) -> Unit) {
    DraftField(
        value = value,
        onValueChange = onChange,
        label = { Text(stringResource(label)) },
        enabled = enabled,
        singleLine = true,
        modifier = modifier.testTag(tag),
    )
}

@StringRes
private fun refusalText(why: ItemCreate.Refusal): Int = when (why) {
    ItemCreate.Refusal.NO_TITLE -> R.string.create_refused_no_title
    ItemCreate.Refusal.TOO_LONG -> R.string.words_too_long
    ItemCreate.Refusal.NO_COURSE -> R.string.create_refused_no_course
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
const val CREATE_BODY = "create-body"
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
