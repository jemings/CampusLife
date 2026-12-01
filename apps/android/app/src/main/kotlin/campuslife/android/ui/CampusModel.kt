package campuslife.android.ui

import campuslife.android.alarm.AlarmSettings
import campuslife.android.alarm.ClassAlarms
import campuslife.android.campus.Campus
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
                )
            },
            original = course,
        )
    }
}

/** What the terms and courses screen shows, and the writes it starts in [scope]. */
class CampusModel(
    private val campus: Campus,
    private val alarms: AlarmSettings,
    private val replan: () -> Unit,
    private val scope: CoroutineScope,
    /** The zone of new dates and slots (D11): the display zone. */
    private val zone: String = DISPLAY_ZONE,
) {
    /** What the pane shows instead of the lists: an editor of a term or a course, new when its id is null. */
    sealed interface Editing {
        data class Term(val id: String?, val draft: TermDraft) : Editing

        data class Course(val id: String?, val draft: CourseDraft) : Editing
    }

    enum class Notice { NO_TITLE, BAD_YEAR, BAD_DATE, BAD_TIME, BAD_CREDITS, NO_WEEKDAY, REFUSED, SAVED, REMOVED }

    private val notices = MutableStateFlow<Notice?>(null)

    val timetable: StateFlow<Campus.Timetable> =
        campus.observe().stateIn(scope, SharingStarted.Eagerly, Campus.Timetable(emptyList(), emptyList()))

    val notice: StateFlow<Notice?> = notices.asStateFlow()

    /** The editor open, kept here so a fold or a rotation does not lose what was typed. */
    private val open = MutableStateFlow<Editing?>(null)

    val editing: StateFlow<Editing?> = open.asStateFlow()

    fun edit(to: Editing?) {
        open.value = to
    }

    /**
     * Saves a new term when [id] is null, its dates in [zone], otherwise the term [draft] began from, its dates in the
     * zones they had; [done] runs once it is saved.
     */
    fun saveTerm(id: String?, draft: TermDraft, done: () -> Unit = {}) = write(Notice.SAVED, done) {
        val title = titleOf(draft.title)
        val year = draft.year.trim().toIntOrNull() ?: throw Unread(Notice.BAD_YEAR)
        val was = draft.original?.fields
        val fields = TermFields(
            year,
            draft.semester,
            LocalDay(dateOf(draft.startsOn), was?.startsOn?.tz ?: zone),
            LocalDay(dateOf(draft.endsOn), was?.endsOn?.tz ?: zone),
        )
        if (id == null) campus.addTerm(title, fields) else campus.editTerm(requireNotNull(draft.original), title, fields)
    }

    /**
     * Saves a new course when [id] is null, otherwise the course [draft] began from: the members the screen does not
     * show (its cloud policy, its confirmation) stay as they were, so only what the user changed goes out. A new slot
     * takes [zone]; [done] runs once it is saved.
     */
    fun saveCourse(id: String?, draft: CourseDraft, done: () -> Unit = {}) = write(Notice.SAVED, done) {
        val title = titleOf(draft.title)
        val was = draft.original?.fields ?: CourseFields()
        val shownOrders = was.scheduleSlots.orEmpty().map { it.weekdays }
        val slots = draft.slots.map { slotOf(it, shownOrders) }
        val fields = was.copy(
            termId = draft.termId,
            instructor = draft.instructor.trim().ifEmpty { null },
            room = draft.room.trim().ifEmpty { null },
            credits = draft.credits.trim().ifEmpty { null }?.let { it.toBigDecimalOrNull() ?: throw Unread(Notice.BAD_CREDITS) },
            scheduleSlots = if (slots.isEmpty() && was.scheduleSlots.isNullOrEmpty()) was.scheduleSlots else slots,
        )
        if (id == null) campus.addCourse(title, fields) else campus.editCourse(requireNotNull(draft.original), title, fields)
    }

    fun remove(id: String, done: () -> Unit = {}) = write(Notice.REMOVED, done) { campus.remove(id) }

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

    private fun write(notice: Notice, done: () -> Unit, body: () -> Unit) {
        scope.launch {
            notices.value = try {
                body()
                done()
                notice
            } catch (unread: Unread) {
                unread.notice
            } catch (_: IllegalArgumentException) {
                Notice.REFUSED
            }
        }
    }

    private fun titleOf(text: String): String = text.trim().ifEmpty { throw Unread(Notice.NO_TITLE) }

    /**
     * The rule [draft] holds; its weekdays in the order a slot shown had them when they are the same days, so turning
     * a day off and on again changes nothing, and Monday first otherwise.
     */
    private fun slotOf(draft: SlotDraft, shownOrders: List<List<Int>>): LocalTimeRule {
        if (draft.weekdays.isEmpty()) throw Unread(Notice.NO_WEEKDAY)
        return LocalTimeRule(
            weekdays = shownOrders.firstOrNull { it.size == draft.weekdays.size && it.toSet() == draft.weekdays } ?: draft.weekdays.sorted(),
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
        const val DISPLAY_ZONE = Campus.DISPLAY_ZONE
    }
}

private val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd").withResolverStyle(ResolverStyle.STRICT)
private val WALL_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm").withResolverStyle(ResolverStyle.STRICT)
