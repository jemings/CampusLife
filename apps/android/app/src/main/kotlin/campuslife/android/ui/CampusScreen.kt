package campuslife.android.ui

import android.Manifest
import android.app.AlarmManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import campuslife.android.R
import campuslife.android.alarm.ClassAlarms
import campuslife.android.campus.Campus
import campuslife.android.ui.CampusModel.Notice
import campuslife.wire.Semester

/** What the pane shows instead of the lists: an editor of a term or a course, new when its id is null. */
private sealed interface Editing {
    data class Term(val id: String?, val draft: TermDraft) : Editing

    data class Course(val id: String?, val draft: CourseDraft) : Editing
}

/** Terms, courses and their weekly slots, and the pre-class alarm; one compact pane (decision 18). */
@Composable
fun CampusScreen(model: CampusModel, modifier: Modifier = Modifier) {
    val timetable by model.timetable.collectAsState()
    val notice by model.notice.collectAsState()
    var editing by remember { mutableStateOf<Editing?>(null) }
    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        when (val open = editing) {
            null -> Lists(timetable, onEdit = { editing = it })
            is Editing.Term -> TermEditor(
                open,
                onChange = { editing = open.copy(draft = it) },
                onSave = { model.saveTerm(open.id, open.draft) { editing = null } },
                onDelete = open.id?.let { id -> { model.remove(id) { editing = null } } },
                onCancel = { editing = null },
            )
            is Editing.Course -> CourseEditor(
                open,
                timetable.terms,
                onChange = { editing = open.copy(draft = it) },
                onSave = { model.saveCourse(open.id, open.draft) { editing = null } },
                onDelete = open.id?.let { id -> { model.remove(id) { editing = null } } },
                onCancel = { editing = null },
            )
        }
        notice?.let { Text(stringResource(it.text)) }
        if (editing == null) {
            HorizontalDivider()
            AlarmSettings(model)
        }
    }
}

@Composable
private fun Lists(timetable: Campus.Timetable, onEdit: (Editing) -> Unit) {
    Text(stringResource(R.string.campus_terms), style = MaterialTheme.typography.titleMedium)
    for (term in timetable.terms) {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable { onEdit(Editing.Term(term.id, TermDraft.of(term))) },
        ) {
            Column {
                Text(term.title + if (term.pending) " " + stringResource(R.string.campus_pending) else "")
                Text(
                    stringResource(R.string.campus_term_dates, term.fields.startsOn.date.toString(), term.fields.endsOn.date.toString()),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
    OutlinedButton(onClick = { onEdit(Editing.Term(null, TermDraft())) }) { Text(stringResource(R.string.campus_add_term)) }
    Text(stringResource(R.string.campus_courses), style = MaterialTheme.typography.titleMedium)
    val weekdays = stringArrayResource(R.array.weekdays)
    for (course in timetable.courses) {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable { onEdit(Editing.Course(course.id, CourseDraft.of(course))) },
        ) {
            Column {
                Text(course.title + if (course.pending) " " + stringResource(R.string.campus_pending) else "")
                for (slot in CourseDraft.of(course).slots) {
                    Text(
                        slot.weekdays.sorted().joinToString("·") { weekdays[it - 1] } + " ${slot.start}–${slot.end}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
    OutlinedButton(onClick = { onEdit(Editing.Course(null, CourseDraft())) }) { Text(stringResource(R.string.campus_add_course)) }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun TermEditor(
    open: Editing.Term,
    onChange: (TermDraft) -> Unit,
    onSave: () -> Unit,
    onDelete: (() -> Unit)?,
    onCancel: () -> Unit,
) {
    val draft = open.draft
    Field(draft.title, R.string.campus_title) { onChange(draft.copy(title = it)) }
    Field(draft.year, R.string.campus_year, KeyboardType.Number) { onChange(draft.copy(year = it)) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (semester in Semester.entries) {
            FilterChip(
                selected = draft.semester == semester,
                onClick = { onChange(draft.copy(semester = semester)) },
                label = { Text(stringResource(semester.text)) },
            )
        }
    }
    Field(draft.startsOn, R.string.campus_starts_on) { onChange(draft.copy(startsOn = it)) }
    Field(draft.endsOn, R.string.campus_ends_on) { onChange(draft.copy(endsOn = it)) }
    Actions(onSave, onDelete, onCancel)
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun CourseEditor(
    open: Editing.Course,
    terms: List<Campus.Term>,
    onChange: (CourseDraft) -> Unit,
    onSave: () -> Unit,
    onDelete: (() -> Unit)?,
    onCancel: () -> Unit,
) {
    val draft = open.draft
    Field(draft.title, R.string.campus_title) { onChange(draft.copy(title = it)) }
    Field(draft.instructor, R.string.campus_instructor) { onChange(draft.copy(instructor = it)) }
    Field(draft.room, R.string.campus_room) { onChange(draft.copy(room = it)) }
    Field(draft.credits, R.string.campus_credits, KeyboardType.Decimal) { onChange(draft.copy(credits = it)) }
    Text(stringResource(R.string.campus_term_of_course))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(
            selected = draft.termId == null,
            onClick = { onChange(draft.copy(termId = null)) },
            label = { Text(stringResource(R.string.campus_no_term)) },
        )
        for (term in terms) {
            FilterChip(selected = draft.termId == term.id, onClick = { onChange(draft.copy(termId = term.id)) }, label = { Text(term.title) })
        }
    }
    Text(stringResource(R.string.campus_slots), style = MaterialTheme.typography.titleSmall)
    val weekdays = stringArrayResource(R.array.weekdays)
    draft.slots.forEachIndexed { index, slot ->
        fun changed(to: SlotDraft) = onChange(draft.copy(slots = draft.slots.toMutableList().also { it[index] = to }))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for (day in 1..7) {
                FilterChip(
                    selected = day in slot.weekdays,
                    onClick = { changed(slot.copy(weekdays = if (day in slot.weekdays) slot.weekdays - day else slot.weekdays + day)) },
                    label = { Text(weekdays[day - 1]) },
                )
            }
        }
        Field(slot.start, R.string.campus_slot_start) { changed(slot.copy(start = it)) }
        Field(slot.end, R.string.campus_slot_end) { changed(slot.copy(end = it)) }
        Field(slot.from, R.string.campus_slot_from) { changed(slot.copy(from = it)) }
        Field(slot.until, R.string.campus_slot_until) { changed(slot.copy(until = it)) }
        TextButton(onClick = { onChange(draft.copy(slots = draft.slots.filterIndexed { at, _ -> at != index })) }) {
            Text(stringResource(R.string.campus_remove_slot))
        }
    }
    OutlinedButton(onClick = { onChange(draft.copy(slots = draft.slots + SlotDraft())) }) { Text(stringResource(R.string.campus_add_slot)) }
    Actions(onSave, onDelete, onCancel)
}

@Composable
private fun Field(value: String, @StringRes label: Int, keyboard: KeyboardType = KeyboardType.Text, onValue: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onValue,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(label)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard),
    )
}

@Composable
private fun Actions(onSave: () -> Unit, onDelete: (() -> Unit)?, onCancel: () -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = onSave) { Text(stringResource(R.string.campus_save)) }
        OutlinedButton(onClick = onCancel) { Text(stringResource(R.string.campus_cancel)) }
        onDelete?.let { TextButton(onClick = it) { Text(stringResource(R.string.campus_delete)) } }
    }
}

/** The pre-class alarm (decision 9) and the leave Android asks for to post notifications and ring on time. */
@Composable
private fun AlarmSettings(model: CampusModel) {
    val context = LocalContext.current
    var setting by remember { mutableStateOf(model.classAlarms()) }
    var lead by remember { mutableStateOf(setting.leadMinutes.toString()) }
    fun notifying() = context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    fun exact() = context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
    var mayNotify by remember { mutableStateOf(notifying()) }
    var onTime by remember { mutableStateOf(exact()) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        mayNotify = notifying()
        onTime = exact()
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { mayNotify = it }
    fun keep(to: ClassAlarms) {
        setting = to
        model.setClassAlarms(to)
    }
    Text(stringResource(R.string.alarm_settings), style = MaterialTheme.typography.titleMedium)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.alarm_class_enabled))
        Switch(checked = setting.enabled, onCheckedChange = { keep(setting.copy(enabled = it)) })
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = lead,
            onValueChange = { lead = it },
            modifier = Modifier.weight(1f),
            label = { Text(stringResource(R.string.alarm_lead_minutes)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        )
        val minutes = lead.trim().toIntOrNull()?.takeIf { it in 0..ClassAlarms.MAX_LEAD_MINUTES }
        TextButton(onClick = { minutes?.let { keep(setting.copy(leadMinutes = it)) } }, enabled = minutes != null) {
            Text(stringResource(R.string.alarm_lead_apply))
        }
    }
    if (!mayNotify) {
        OutlinedButton(onClick = { ask.launch(Manifest.permission.POST_NOTIFICATIONS) }) { Text(stringResource(R.string.alarm_allow_notifications)) }
    }
    if (!onTime) {
        Text(stringResource(R.string.alarm_approximate), style = MaterialTheme.typography.bodySmall)
        OutlinedButton(
            onClick = {
                context.startActivity(
                    Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.fromParts("package", context.packageName, null)),
                )
            },
        ) { Text(stringResource(R.string.alarm_allow_exact)) }
    }
}

@get:StringRes
private val Semester.text: Int
    get() = when (this) {
        Semester.FIRST -> R.string.semester_first
        Semester.SUMMER -> R.string.semester_summer
        Semester.SECOND -> R.string.semester_second
        Semester.WINTER -> R.string.semester_winter
    }

@get:StringRes
private val Notice.text: Int
    get() = when (this) {
        Notice.NO_TITLE -> R.string.campus_notice_no_title
        Notice.BAD_YEAR -> R.string.campus_notice_bad_year
        Notice.BAD_DATE -> R.string.campus_notice_bad_date
        Notice.BAD_TIME -> R.string.campus_notice_bad_time
        Notice.BAD_CREDITS -> R.string.campus_notice_bad_credits
        Notice.NO_WEEKDAY -> R.string.campus_notice_no_weekday
        Notice.REFUSED -> R.string.campus_notice_refused
        Notice.SAVED -> R.string.campus_notice_saved
        Notice.REMOVED -> R.string.campus_notice_removed
    }
