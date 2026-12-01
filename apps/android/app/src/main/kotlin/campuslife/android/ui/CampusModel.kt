package campuslife.android.ui

import campuslife.android.alarm.AlarmSettings
import campuslife.android.alarm.ClassAlarms
import campuslife.android.campus.Campus
import campuslife.wire.Semester
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A term as the editor holds it: text as typed, read when saved. */
data class TermDraft(
    val title: String = "",
    val year: String = "",
    val semester: Semester = Semester.FIRST,
    /** YYYY-MM-DD. */
    val startsOn: String = "",
    val endsOn: String = "",
) {
    companion object {
        /** The editor's text for a term shown. */
        fun of(term: Campus.Term): TermDraft = TODO()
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
)

data class CourseDraft(
    val title: String = "",
    val termId: String? = null,
    val instructor: String = "",
    val room: String = "",
    val credits: String = "",
    val slots: List<SlotDraft> = emptyList(),
) {
    companion object {
        /** The editor's text for a course shown. */
        fun of(course: Campus.Course): CourseDraft = TODO()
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
    enum class Notice { NO_TITLE, BAD_YEAR, BAD_DATE, BAD_TIME, BAD_CREDITS, NO_WEEKDAY, REFUSED, SAVED, REMOVED }

    private val notices = MutableStateFlow<Notice?>(null)

    val timetable: StateFlow<Campus.Timetable> = MutableStateFlow(Campus.Timetable(emptyList(), emptyList())).asStateFlow()

    val notice: StateFlow<Notice?> = notices.asStateFlow()

    /** Saves a new term when [id] is null, otherwise that term. */
    fun saveTerm(id: String?, draft: TermDraft) {}

    /** Saves a new course when [id] is null, otherwise that course. */
    fun saveCourse(id: String?, draft: CourseDraft) {}

    fun remove(id: String) {}

    fun classAlarms(): ClassAlarms = alarms.classAlarms()

    /** Keeps the pre-class alarm setting and plans the alarms again. */
    fun setClassAlarms(value: ClassAlarms) {}

    companion object {
        const val DISPLAY_ZONE = "Asia/Seoul"
    }
}
