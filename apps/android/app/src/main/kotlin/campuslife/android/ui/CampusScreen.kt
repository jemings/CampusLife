package campuslife.android.ui

import android.Manifest
import android.app.AlarmManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import campuslife.android.R
import campuslife.android.alarm.ClassAlarms
import campuslife.android.campus.Campus
import campuslife.android.keys.Act
import campuslife.android.keys.Does
import campuslife.android.ui.CampusModel.Bar
import campuslife.android.ui.CampusModel.Editing
import campuslife.android.ui.CampusModel.Notice
import campuslife.wire.Semester

/**
 * Terms, courses and their weekly slots, and the pre-class alarm, and beside them or in their place the editor open. Back
 * closes the editor. One that failed to save after another was opened, and one whose term or course is gone or not here
 * again yet, is told of above the lists.
 */
@Composable
fun CampusScreen(layout: AppLayout, model: CampusModel, modifier: Modifier = Modifier) {
    val timetable by model.timetable.collectAsState()
    val forms by model.forms.collectAsState()
    val open = forms.shown
    var isOnAlarm by remember { mutableStateOf(false) }
    // Kept here, as one pane has the lists go while an editor is open.
    val scrolled = rememberScrollState()
    BackHandler(enabled = open != null, onBack = model::close)
    Panes(
        layout,
        detailOpen = open != null,
        modifier,
        detailTitle = open?.let { nameOf(it.began) },
        list = {
            Column(Modifier.fillMaxSize()) {
                StatusArea(toldOf(forms, timetable, model), each = true)
                Column(
                    Modifier.weight(1f).fillMaxWidth().verticalScroll(scrolled).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Lists(timetable, forms, onEdit = model::edit)
                    forms.done?.let { Text(stringResource(it.text)) }
                    HorizontalDivider()
                    AlarmSettings(model, isOnAlarm) { isOnAlarm = it }
                }
            }
        },
        detail = {
            if (open == null) {
                Text(stringResource(R.string.campus_none_open), Modifier.padding(16.dp))
            } else {
                // Each from its top, its fields its own.
                key(open.began.key) { Editor(open, timetable.barOf(open, forms.removed), timetable, model, savedByKey = !isOnAlarm) }
            }
        },
    )
}

/** What an editor is of: the title it began with, or for a new one that it is new. */
@Composable
private fun nameOf(editing: Editing): String = editing.title.ifBlank {
    stringResource(if (editing is Editing.Term) R.string.campus_add_term else R.string.campus_add_course)
}

private val Bar.text: Int
    @StringRes get() = when (this) {
        Bar.GONE -> R.string.campus_gone
        Bar.TERM_GONE -> R.string.campus_term_gone
        Bar.AWAITED -> R.string.campus_awaited
    }

/** The editors not open that have something to say: a save that failed since, or that what they change is gone or not here yet. */
@Composable
private fun toldOf(forms: CampusModel.Forms, timetable: Campus.Timetable, model: CampusModel): List<StatusLine> {
    val line = Modifier.padding(horizontal = 16.dp)
    return buildList {
        for ((key, form) in forms.all) {
            if (key == forms.open) continue
            val bar = timetable.barOf(form, forms.removed)
            val gone = bar == Bar.GONE
            val name = nameOf(form.typed)
            if (bar == Bar.AWAITED && form.changed) {
                add(awaited(key, R.string.campus_edit_awaited, name, { model.forget(form) }, onOpen = { model.edit(form.began) }))
                continue
            }
            if (!gone && form.notice == null) continue
            val text = stringResource(if (gone) R.string.campus_edit_gone else R.string.campus_edit_lost, name)
            val end = if (gone) model::forget else model::dismiss
            add(StatusLine("$key:$gone") { ToldLine(text, name, { end(form) }, line, onOpen = { model.edit(form.began) }) })
        }
    }
}

@Composable
private fun Editor(form: CampusModel.Form, bar: Bar?, timetable: Campus.Timetable, model: CampusModel, savedByKey: Boolean) {
    val saves = !form.storing && bar == null
    Does(Act.SAVE, enabled = saves && savedByKey, does = model::save)
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(nameOf(form.began), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        if (bar != null) {
            Text(stringResource(bar.text), color = if (bar == Bar.AWAITED) Color.Unspecified else MaterialTheme.colorScheme.error)
        }
        when (val typed = form.typed) {
            is Editing.Term -> TermCells(typed.draft, !form.storing) { model.type(typed.copy(draft = it)) }
            is Editing.Course -> CourseCells(typed.draft, timetable.terms, !form.storing) { model.type(typed.copy(draft = it)) }
        }
        Actions(
            saves = saves,
            deletes = !form.storing && (bar == null || bar == Bar.TERM_GONE),
            onSave = model::save,
            onDelete = if (form.began.id != null) model::remove else null,
            onCancel = model::cancel,
        )
        if (bar == null) form.notice?.let { BroughtNotice(stringResource(it.text)) }
    }
}

@Composable
private fun Lists(timetable: Campus.Timetable, forms: CampusModel.Forms, onEdit: (Editing) -> Unit) {
    SectionTitle(R.string.campus_terms)
    for (term in timetable.terms) {
        val editing = Editing.Term(term.id, TermDraft.of(term))
        Entry(editing, forms, onEdit) {
            Text(term.title)
            Text(
                stringResource(R.string.campus_term_dates, term.fields.startsOn.date.toString(), term.fields.endsOn.date.toString()),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
    New(Editing.Term(null, TermDraft()), R.string.campus_add_term, forms, onEdit)
    SectionTitle(R.string.campus_courses)
    val weekdays = stringArrayResource(R.array.weekdays)
    for (course in timetable.courses) {
        val editing = Editing.Course(course.id, CourseDraft.of(course))
        Entry(editing, forms, onEdit) {
            Text(course.title)
            for (slot in editing.draft.slots) {
                Text(
                    slot.weekdays.sorted().joinToString("·") { weekdays[it - 1] } + " ${slot.start}–${slot.end}" +
                        slot.tz?.takeIf { it != Campus.DISPLAY_ZONE }?.let { " ($it)" }.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
    New(Editing.Course(null, CourseDraft()), R.string.campus_add_course, forms, onEdit)
}

@Composable
private fun New(editing: Editing, @StringRes text: Int, forms: CampusModel.Forms, onEdit: (Editing) -> Unit) {
    OutlinedButton(onClick = { onEdit(editing) }) { Text(stringResource(text)) }
    Kept(editing, forms)
}

/** Says that something typed waits on [editing], which is not the one open; nothing else in the lists tells of it. */
@Composable
private fun Kept(editing: Editing, forms: CampusModel.Forms) {
    if (editing.key != forms.open && forms.all[editing.key]?.changed == true) {
        Waits()
    }
}

@Composable
private fun SectionTitle(@StringRes text: Int) =
    Text(stringResource(text), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)

/** A term or a course of the lists, shown as selected while its editor is the one open of [forms]. */
@Composable
private fun Entry(editing: Editing, forms: CampusModel.Forms, onEdit: (Editing) -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val shown = if (editing.key == forms.open) Modifier.background(MaterialTheme.colorScheme.secondaryContainer).semantics { selected = true } else Modifier
    Column(
        Modifier.fillMaxWidth().then(shown).clickable { onEdit(editing) }.heightIn(min = 48.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        content()
        Kept(editing, forms)
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun TermCells(draft: TermDraft, enabled: Boolean, onChange: (TermDraft) -> Unit) {
    Field(draft.title, R.string.campus_title, enabled, modifier = Modifier.firstFocus()) { onChange(draft.copy(title = it)) }
    Field(draft.year, R.string.campus_year, enabled, KeyboardType.Number) { onChange(draft.copy(year = it)) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (semester in Semester.entries) {
            FilterChip(
                selected = draft.semester == semester,
                onClick = { onChange(draft.copy(semester = semester)) },
                label = { Text(stringResource(semester.text)) },
                enabled = enabled,
            )
        }
    }
    Field(draft.startsOn, R.string.campus_starts_on, enabled) { onChange(draft.copy(startsOn = it)) }
    Field(draft.endsOn, R.string.campus_ends_on, enabled) { onChange(draft.copy(endsOn = it)) }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun CourseCells(draft: CourseDraft, terms: List<Campus.Term>, enabled: Boolean, onChange: (CourseDraft) -> Unit) {
    Field(draft.title, R.string.campus_title, enabled, modifier = Modifier.firstFocus()) { onChange(draft.copy(title = it)) }
    Field(draft.instructor, R.string.campus_instructor, enabled) { onChange(draft.copy(instructor = it)) }
    Field(draft.room, R.string.campus_room, enabled) { onChange(draft.copy(room = it)) }
    Field(draft.credits, R.string.campus_credits, enabled, KeyboardType.Decimal) { onChange(draft.copy(credits = it)) }
    Text(stringResource(R.string.campus_term_of_course))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(
            selected = draft.termId == null,
            onClick = { onChange(draft.copy(termId = null)) },
            label = { Text(stringResource(R.string.campus_no_term)) },
            enabled = enabled,
        )
        for (term in terms) {
            FilterChip(
                selected = draft.termId == term.id,
                onClick = { onChange(draft.copy(termId = term.id)) },
                label = { Text(term.title) },
                enabled = enabled,
            )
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
                    enabled = enabled,
                )
            }
        }
        Field(slot.start, R.string.campus_slot_start, enabled) { changed(slot.copy(start = it)) }
        Field(slot.end, R.string.campus_slot_end, enabled) { changed(slot.copy(end = it)) }
        Field(slot.from, R.string.campus_slot_from, enabled) { changed(slot.copy(from = it)) }
        Field(slot.until, R.string.campus_slot_until, enabled) { changed(slot.copy(until = it)) }
        TextButton(onClick = { onChange(draft.copy(slots = draft.slots.filterIndexed { at, _ -> at != index })) }, enabled = enabled) {
            Text(stringResource(R.string.campus_remove_slot))
        }
    }
    OutlinedButton(onClick = { onChange(draft.copy(slots = draft.slots + SlotDraft())) }, enabled = enabled) {
        Text(stringResource(R.string.campus_add_slot))
    }
}

@Composable
private fun Field(
    value: String,
    @StringRes label: Int,
    enabled: Boolean,
    keyboard: KeyboardType = KeyboardType.Text,
    modifier: Modifier = Modifier,
    onValue: (String) -> Unit,
) {
    DraftField(
        value = value,
        onValueChange = onValue,
        modifier = modifier.fillMaxWidth(),
        label = { Text(stringResource(label)) },
        enabled = enabled,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard),
    )
}

/** While what is typed cannot be stored ([saves]) it can still be left. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Actions(saves: Boolean, deletes: Boolean, onSave: () -> Unit, onDelete: (() -> Unit)?, onCancel: () -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = onSave, enabled = saves) { Text(stringResource(R.string.campus_save)) }
        OutlinedButton(onClick = onCancel) { Text(stringResource(R.string.campus_cancel)) }
        onDelete?.let { TextButton(onClick = it, enabled = deletes) { Text(stringResource(R.string.trash_throw)) } }
    }
}

/**
 * The pre-class alarm (decision 9) and the leave Android asks for to post notifications and ring on time. What is typed here is
 * saved by a key only while the focus [isHere], as an editor may be open beside it.
 */
@Composable
private fun AlarmSettings(model: CampusModel, isHere: Boolean, onHere: (Boolean) -> Unit) {
    val context = LocalContext.current
    var setting by remember { mutableStateOf(model.classAlarms()) }
    val lead by model.lead.collectAsState()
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
    SectionTitle(R.string.alarm_settings)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.alarm_class_enabled), Modifier.weight(1f, fill = false))
        Switch(checked = setting.enabled, onCheckedChange = { keep(setting.copy(enabled = it)) })
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        DraftField(
            value = lead,
            onValueChange = model::typeLead,
            modifier = Modifier.weight(1f).onFocusChanged { onHere(it.isFocused) },
            label = { Text(stringResource(R.string.alarm_lead_minutes)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        )
        val minutes = lead.trim().toIntOrNull()?.takeIf { it in 0..ClassAlarms.MAX_LEAD_MINUTES }
        val apply = { minutes?.let { keep(setting.copy(leadMinutes = it)) } ?: Unit }
        Does(Act.SAVE, enabled = isHere && minutes != null, does = apply)
        TextButton(onClick = apply, enabled = minutes != null) {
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
        Notice.TOO_LONG -> R.string.words_too_long
        Notice.BAD_YEAR -> R.string.campus_notice_bad_year
        Notice.BAD_DATE -> R.string.campus_notice_bad_date
        Notice.BAD_TIME -> R.string.campus_notice_bad_time
        Notice.BAD_CREDITS -> R.string.campus_notice_bad_credits
        Notice.NO_WEEKDAY -> R.string.campus_notice_no_weekday
        Notice.REFUSED -> R.string.campus_notice_refused
        Notice.FAILED -> R.string.campus_notice_failed
        Notice.BROKEN -> R.string.campus_notice_broken
        Notice.SAVED -> R.string.campus_notice_saved
    }
