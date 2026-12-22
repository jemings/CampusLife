package campuslife.android.ui

import campuslife.android.agenda.AgendaList
import campuslife.android.campus.Campus
import campuslife.wire.DISPLAY_ZONE
import campuslife.wire.LocalTimeRule
import campuslife.wire.Occurrence
import campuslife.wire.occurrences
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

/**
 * What home says of the courses' classes and the "할 일" list at [now] (#15 decision 5), on Seoul's days and weeks from
 * Monday to Sunday. It says so until [until], when a class starts or ends or the day turns. A value: any thread may read it.
 */
data class HomeBoard(
    val now: Instant,
    /** Whether there is any course to have a class of. */
    val hasCourses: Boolean,
    /** Of the classes going on the one that started last, or else the next one, however far; null when none is to come. */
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
        private val SEOUL: ZoneId = ZoneId.of(DISPLAY_ZONE)

        fun of(timetable: Campus.Timetable, agenda: AgendaList, now: Instant): HomeBoard {
            val day = now.atZone(SEOUL).toLocalDate()
            val monday = day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            val sunday = day.with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY))
            // A slot in another zone may meet on the day before or after its day in Seoul.
            val week = meetings(timetable) { slot -> slot.occurrences(monday.minusDays(1), sunday.plusDays(1)) }
                .filter { dayOf(it) in monday..sunday }
            val left = meetings(timetable) { it.comingAt(now) }.filter { it.end > now }
            val coming = left.firstOrNull { it.start > now }
            val next = left.filter { it.start <= now }.maxByOrNull { it.start } ?: coming
            val midnight = day.plusDays(1).atStartOfDay(SEOUL).toInstant()
            return HomeBoard(
                now = now,
                hasCourses = timetable.courses.isNotEmpty(),
                next = next,
                today = week.filter { dayOf(it) == day },
                thisWeek = week.size,
                agenda = agenda,
                remaining = agenda.rows.filter { it.checkable && !it.checked }.distinctBy { it.itemId }.size,
                until = listOfNotNull(midnight, coming?.start, next?.end).min(),
            )
        }

        private fun dayOf(meeting: Meeting): LocalDate = meeting.start.atZone(SEOUL).toLocalDate()

        /** What [expand] gives of each slot, in the order they start; of two slots of a course that start together, the longer. */
        private fun meetings(timetable: Campus.Timetable, expand: (LocalTimeRule) -> List<Occurrence>): List<Meeting> =
            timetable.courses.flatMap { course ->
                course.fields.scheduleSlots.orEmpty()
                    // A slot in a zone this device does not know has no classes here, as in the alarms (AlarmPlanner).
                    .flatMap { slot -> runCatching { expand(slot) }.getOrDefault(emptyList()) }
                    .map { Meeting(course.id, course.title, course.fields.room, it.start, it.end) }
            }.sortedByDescending { it.end }.distinctBy { it.courseId to it.start }.sortedWith(compareBy({ it.start }, { it.title }, { it.courseId }))

        /**
         * The slot's meetings of the first eight days it has from the day before [now]: a slot meets each week, so its
         * next one is there, and a slot of a term far off or years long takes no longer to look through.
         */
        private fun LocalTimeRule.comingAt(now: Instant): List<Occurrence> {
            val yesterday = now.atZone(ZoneId.of(tz)).toLocalDate().minusDays(1)
            val from = if (yesterday.isAfter(fromDate)) yesterday else fromDate
            return occurrences(from, from.plusDays(DAYS_TO_NEXT))
        }

        /** Yesterday's class may go on past midnight, and today's may be over: the next is then today's of next week. */
        private const val DAYS_TO_NEXT = 8L
    }
}
