package campuslife.android.ui

import campuslife.android.alarm.AlarmSettings
import campuslife.android.alarm.ClassAlarms
import campuslife.android.campus.Campus
import campuslife.android.data.FeedRead
import campuslife.android.data.isTooLong
import campuslife.android.data.over
import campuslife.wire.CourseFields
import campuslife.wire.LocalDay
import campuslife.wire.LocalTimeRule
import campuslife.wire.Semester
import campuslife.wire.TermFields
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** A term as the editor holds it: text as typed, read when saved. */
data class TermDraft(
    val title: String = "",
    val year: String = "",
    val semester: Semester = Semester.FIRST,
    /** YYYY-MM-DD. */
    val startsOn: String = "",
    val endsOn: String = "",
    /** The term as shown when editing began; null for a new one. */
    val original: Campus.Term? = null,
) {
    companion object {
        /** The editor's text for a term shown. */
        fun of(term: Campus.Term): TermDraft = TermDraft(
            title = term.title,
            year = term.fields.year.toString(),
            semester = term.fields.semester,
            startsOn = term.fields.startsOn.date.toString(),
            endsOn = term.fields.endsOn.date.toString(),
            original = term,
        )
    }
}

/** A weekly slot as the editor holds it; times HH:MM, dates YYYY-MM-DD. */
data class SlotDraft(
    /** ISO weekdays, Monday = 1. */
    val weekdays: Set<Int> = emptySet(),
    val start: String = "",
    val end: String = "",
    val from: String = "",
    val until: String = "",
    /** The slot's zone; null for a new slot, which takes the display zone. */
    val tz: String? = null,
    /** The weekdays in the order the slot shown had them; null for a new slot. */
    val shownOrder: List<Int>? = null,
)

data class CourseDraft(
    val title: String = "",
    val termId: String? = null,
    val instructor: String = "",
    val room: String = "",
    val credits: String = "",
    val slots: List<SlotDraft> = emptyList(),
    /** The course as shown when editing began; null for a new one. */
    val original: Campus.Course? = null,
) {
    companion object {
        /** The editor's text for a course shown. */
        fun of(course: Campus.Course): CourseDraft = CourseDraft(
            title = course.title,
            termId = course.fields.termId,
            instructor = course.fields.instructor.orEmpty(),
            room = course.fields.room.orEmpty(),
            credits = course.fields.credits?.toPlainString().orEmpty(),
            slots = course.fields.scheduleSlots.orEmpty().map { slot ->
                SlotDraft(
                    weekdays = slot.weekdays.toSet(),
                    start = WALL_TIME.format(slot.start),
                    end = WALL_TIME.format(slot.end),
                    from = slot.fromDate.toString(),
                    until = slot.untilDate.toString(),
                    tz = slot.tz,
                    shownOrder = slot.weekdays,
                )
            },
            original = course,
        )
    }
}

/**
 * What keeps [form] from being stored over what is shown; [removed] is what was deleted here in this process. The term or
 * the course of an editor was here as it opened, in this process, so before a pull has ended it is missing because it is
 * gone. The term a course names may never have been here, so then it is not said to be gone unless it was deleted here.
 */
internal fun Campus.Timetable.barOf(form: CampusModel.Form, removed: Set<String>): CampusModel.Bar? {
    if (form.storing) return null
    val id = form.began.id
    val here = id == null || if (form.began is CampusModel.Editing.Term) terms.any { it.id == id } else courses.any { it.id == id }
    val term = (form.typed as? CampusModel.Editing.Course)?.draft?.termId
    return when {
        here && (term == null || terms.any { it.id == term }) -> null
        read == FeedRead.AGAIN -> CampusModel.Bar.AWAITED
        !here -> CampusModel.Bar.GONE
        read == FeedRead.WHOLE || term in removed -> CampusModel.Bar.TERM_GONE
        else -> null
    }
}

/**
 * What the terms and courses screen shows, and the writes it starts in [scope]. What is typed on a term or a course is one
 * of [forms], here and not on the screen, so a row pressed beside it, a fold or another tab leaves it as it was (#15
 * decision 9).
 */
class CampusModel(
    private val campus: Campus,
    private val alarms: AlarmSettings,
    private val replan: () -> Unit,
    private val scope: CoroutineScope,
    /** The zone of new dates and slots (D11): the display zone. */
    private val zone: String = DISPLAY_ZONE,
    /** Whether the rows are all here. */
    feed: StateFlow<FeedRead> = MutableStateFlow(FeedRead.WHOLE),
    /** Told of a term or a course gone to the trash ([TrashModel.thrown]). */
    private val thrown: (id: String, title: String) -> Unit = { _, _ -> },
) {
    /** What is typed on a term or a course, a new one when its [id] is null. */
    sealed interface Editing {
        val id: String?
        val title: String

        data class Term(override val id: String?, val draft: TermDraft) : Editing {
            override val title: String get() = draft.title
        }

        data class Course(override val id: String?, val draft: CourseDraft) : Editing {
            override val title: String get() = draft.title
        }

        /** What tells its form from the others: one for each term and course, and one for a new one of each kind. */
        val key: String get() = "${if (this is Term) "term" else "course"}:${id.orEmpty()}"
    }

    /** What keeps an editor from being stored whatever is typed on it. */
    enum class Bar {
        /** Its term or course is deleted, here or on another device. */
        GONE,

        /** The term chosen for the course is. */
        TERM_GONE,

        /** One of the two is not here, and may only not have come yet. */
        AWAITED,
    }

    enum class Notice { NO_TITLE, TOO_LONG, BAD_YEAR, BAD_DATE, BAD_TIME, BAD_CREDITS, NO_WEEKDAY, REFUSED, FAILED, BROKEN, SAVED }

    /** An editor: what it [began] with, and what is typed since. */
    data class Form(
        val began: Editing,
        val typed: Editing = began,
        /** Its save or its removal is being stored: it takes no typing and no second press. */
        val storing: Boolean = false,
        /** Why its last save was not stored. */
        val notice: Notice? = null,
    ) {
        /** Something is typed on it that is not on its way to the store. */
        val changed: Boolean get() = !storing && typed != began
    }

    /** The editors: the one open, and those another was opened over with something typed, or closed as they were stored. */
    data class Forms(
        val open: String? = null,
        val all: Map<String, Form> = emptyMap(),
        /** How the last save or removal stored ended. */
        val done: Notice? = null,
        /** The terms and the courses deleted here in this process: missing, they are known to be gone whatever was read. */
        val removed: Set<String> = emptySet(),
    ) {
        val shown: Form? get() = open?.let { all[it] }
    }

    private val editors = MutableStateFlow(Forms())

    /** What the editors store, one at a time and in the order pressed (#239 decision 2). */
    private val writes = InOrder(scope)

    val forms: StateFlow<Forms> = editors.asStateFlow()

    val timetable: StateFlow<Campus.Timetable> = feed.over(campus.observe()) { shown, read -> shown.copy(read = read) }
        .stateIn(scope, SharingStarted.Eagerly, Campus.Timetable(emptyList(), emptyList()))

    private val leading = MutableStateFlow(classAlarms().leadMinutes.toString())

    /** The minutes before a class being typed. */
    val lead: StateFlow<String> = leading.asStateFlow()

    fun typeLead(text: String) {
        leading.value = text
    }

    /** Opens the editor [to] begins, as it was left if something was typed on it; the one open is set aside the same way. */
    fun edit(to: Editing) = editors.update { now ->
        // What the one open said was read; what another has to say is told above the lists, and here once it opens.
        val kept = now.all.mapValues { (key, form) -> if (key == now.open) form.copy(notice = null) else form }
            .filterValues { it.storing || it.typed != it.began || it.notice != null }
        now.copy(open = to.key, all = mapOf(to.key to Form(to)) + kept, done = null)
    }

    /** Changes what is typed on the editor open. */
    fun type(to: Editing) = editors.update { now ->
        val form = now.shown
        if (form == null || form.storing || to.key != now.open) now else now.with(form.copy(typed = to))
    }

    /**
     * Closes the editor as the back key does: what was typed on it waits for it to open again (D55), and one being stored is
     * told of if it fails.
     */
    fun close() = editors.update { now ->
        val form = now.shown
        if (form?.changed == true) now.with(form.copy(notice = null)).copy(open = null) else now.closed()
    }

    /** Closes the editor and ends what was typed on it, whatever it waits for. */
    fun cancel() = editors.update { it.closed() }

    private fun Forms.closed(): Forms {
        val form = shown
        return copy(open = null, all = if (form == null || form.storing) all else all - form.began.key)
    }

    /** Ends what is told of an editor not open: that its save failed. */
    fun dismiss(form: Form) = editors.update { now -> now.all[form.began.key]?.let { now.with(it.copy(notice = null)) } ?: now }

    /** Ends what is typed on a term or a course that is gone. */
    fun forget(form: Form) = editors.update { it.without(form.began.key) }

    /** Ends what is typed on the terms and the courses that are not [here] any more, in the trash neither. */
    fun forget(here: (id: String) -> Boolean) {
        val gone = editors.value.all.filterValues { form -> form.began.id?.let { !here(it) } == true }.keys
        editors.update { now -> gone.fold(now) { forms, key -> forms.without(key) } }
    }

    /** Stores what is typed on the editor open and closes it, or says there why not: at once where it does not read. */
    fun save() = store(Notice.SAVED) { typed ->
        when (typed) {
            is Editing.Term -> saveTerm(typed.id, typed.draft)
            is Editing.Course -> saveCourse(typed.id, typed.draft)
        }
    }

    /** Throws away the term or the course of the editor open, and closes it. */
    fun remove() {
        val title = editors.value.shown?.began?.title ?: return
        store(stored = null) { typed ->
            {
                typed.id?.let {
                    campus.remove(it)
                    thrown(it, title)
                }
            }
        }
    }

    /**
     * What saves a new term when [id] is null, its dates in [zone], otherwise the term [draft] began from, its dates in the
     * zones they had.
     */
    private fun saveTerm(id: String?, draft: TermDraft): () -> Unit {
        val title = titleOf(draft.title)
        val year = draft.year.trim().toIntOrNull() ?: throw Unread(Notice.BAD_YEAR)
        val was = draft.original?.fields
        val fields = TermFields(
            year,
            draft.semester,
            LocalDay(dateOf(draft.startsOn), was?.startsOn?.tz ?: zone),
            LocalDay(dateOf(draft.endsOn), was?.endsOn?.tz ?: zone),
        )
        return { if (id == null) campus.addTerm(title, fields) else campus.editTerm(requireNotNull(draft.original), title, fields) }
    }

    /**
     * What saves a new course when [id] is null, otherwise the course [draft] began from: the members the screen does not
     * show (its cloud policy, its confirmation) stay as they were, so only what the user changed goes out. A new slot
     * takes [zone].
     */
    private fun saveCourse(id: String?, draft: CourseDraft): () -> Unit {
        val title = titleOf(draft.title)
        val was = draft.original?.fields ?: CourseFields()
        val slots = draft.slots.map(::slotOf)
        val fields = was.copy(
            termId = draft.termId,
            instructor = textOf(draft.instructor),
            room = textOf(draft.room),
            credits = textOf(draft.credits)?.let { it.toBigDecimalOrNull() ?: throw Unread(Notice.BAD_CREDITS) },
            scheduleSlots = if (slots.isEmpty() && was.scheduleSlots.isNullOrEmpty()) was.scheduleSlots else slots,
        )
        return { if (id == null) campus.addCourse(title, fields) else campus.editCourse(requireNotNull(draft.original), title, fields) }
    }

    fun classAlarms(): ClassAlarms = alarms.classAlarms()

    /** Keeps the pre-class alarm setting and plans the alarms again. */
    fun setClassAlarms(value: ClassAlarms) {
        scope.launch {
            alarms.setClassAlarms(value)
            replan()
        }
    }

    /** Text the user typed that does not read as its field. */
    private class Unread(val notice: Notice) : Exception()

    /**
     * Runs what [writeOf] makes of the editor open, after those pressed before it, and ends on that editor whichever is open by
     * then; one at a time for each. What does not read is never begun, and so the editor takes typing on. [stored] is what the
     * lists say then, null when it was thrown away.
     */
    private fun store(stored: Notice?, writeOf: (Editing) -> () -> Unit) {
        val pressed = editors.value.shown?.takeUnless { it.storing } ?: return
        val write = try {
            writeOf(pressed.typed)
        } catch (text: Unread) {
            editors.update { now -> now.all[pressed.began.key]?.let { now.with(it.copy(notice = text.notice)) } ?: now }
            return
        }
        var begins = false
        editors.update { now ->
            begins = now.all[pressed.began.key] == pressed
            if (begins) now.with(pressed.copy(storing = true, notice = null)) else now
        }
        if (!begins) return
        writes.add {
            val why = when (written(write)) {
                Written.STORED -> null
                Written.GONE -> Notice.REFUSED
                Written.FAILED -> Notice.FAILED
                Written.NOT_HELD, Written.BROKEN -> Notice.BROKEN
            }
            editors.update { now ->
                if (why != null) return@update now.with(pressed.copy(notice = why))
                val removed = if (stored == null) now.removed + setOfNotNull(pressed.began.id) else now.removed
                now.without(pressed.began.key).copy(done = stored, removed = removed)
            }
        }
    }

    private fun Forms.with(form: Form) = copy(all = all + (form.began.key to form))

    private fun Forms.without(key: String) = copy(open = open.takeIf { it != key }, all = all - key)

    private fun titleOf(text: String): String = textOf(text) ?: throw Unread(Notice.NO_TITLE)

    /** [text] as a row takes it; null for none. */
    private fun textOf(text: String): String? =
        text.trim().ifEmpty { null }?.also { if (isTooLong(it)) throw Unread(Notice.TOO_LONG) }

    /**
     * The rule [draft] holds; its weekdays in the order the slot was shown with when they are still its days, so
     * turning a day off and on again changes nothing, and Monday first otherwise and for a new slot.
     */
    private fun slotOf(draft: SlotDraft): LocalTimeRule {
        if (draft.weekdays.isEmpty()) throw Unread(Notice.NO_WEEKDAY)
        return LocalTimeRule(
            weekdays = draft.shownOrder?.takeIf { it.size == draft.weekdays.size && it.toSet() == draft.weekdays } ?: draft.weekdays.sorted(),
            start = timeOf(draft.start),
            end = timeOf(draft.end),
            tz = draft.tz ?: zone,
            fromDate = dateOf(draft.from),
            untilDate = dateOf(draft.until),
        )
    }

    private fun dateOf(text: String): LocalDate = try {
        LocalDate.parse(text.trim(), DATE)
    } catch (_: DateTimeParseException) {
        throw Unread(Notice.BAD_DATE)
    }

    private fun timeOf(text: String): LocalTime = try {
        LocalTime.parse(text.trim(), WALL_TIME)
    } catch (_: DateTimeParseException) {
        throw Unread(Notice.BAD_TIME)
    }

    companion object {
        const val DISPLAY_ZONE = campuslife.wire.DISPLAY_ZONE
    }
}

private val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd").withResolverStyle(ResolverStyle.STRICT)
private val WALL_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm").withResolverStyle(ResolverStyle.STRICT)
