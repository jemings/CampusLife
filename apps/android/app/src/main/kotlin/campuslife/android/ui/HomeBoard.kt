package campuslife.android.ui

import campuslife.android.agenda.AgendaList
import campuslife.android.campus.Campus
import java.time.Instant

/**
 * What home says of the courses' classes and the "할 일" list at [now] (#15 decision 5), on Seoul's days and weeks from
 * Monday to Sunday. It says so until [until], when a class starts or ends or the day turns. A value: any thread may read it.
 */
data class HomeBoard(
    val now: Instant,
    /** Whether there is any course to have a class of. */
    val hasCourses: Boolean,
    /** The class going on, or else the next one, however far; null when no course has one to come. */
    val next: Meeting?,
    /** Today's classes, those over too, in the order they start. */
    val today: List<Meeting>,
    /** How many classes this week has, those over too. */
    val thisWeek: Int,
    val agenda: AgendaList,
    /** How many Items of the list take a check and have none. */
    val remaining: Int,
    val until: Instant,
) {
    /** One class of a course. */
    data class Meeting(val courseId: String, val title: String, val room: String?, val start: Instant, val end: Instant)

    /** Whether [next] is going on now. */
    val on: Boolean get() = next != null && next.start <= now

    companion object {
        fun of(timetable: Campus.Timetable, agenda: AgendaList, now: Instant): HomeBoard =
            HomeBoard(now, timetable.terms.isNotEmpty(), null, emptyList(), 0, agenda, 0, now)
    }
}
