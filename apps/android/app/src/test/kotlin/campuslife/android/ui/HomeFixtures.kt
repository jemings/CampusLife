package campuslife.android.ui

import campuslife.android.agenda.AgendaList
import campuslife.android.campus.Campus
import campuslife.wire.Agenda
import campuslife.wire.CourseFields
import campuslife.wire.ItemKind
import campuslife.wire.LocalTimeRule
import campuslife.wire.Progress
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.serialization.json.JsonNull

/** Synthetic courses, slots and rows for the tests of home. */
internal object HomeFixtures {
    fun seoul(local: String): Instant = LocalDateTime.parse(local).atZone(ZoneId.of("Asia/Seoul")).toInstant()

    fun course(title: String, vararg slots: LocalTimeRule, room: String = "301호") =
        Campus.Course("id of $title", title, CourseFields(room = room, scheduleSlots = slots.toList()), pending = false)

    fun slot(
        weekdays: List<Int>,
        start: String,
        end: String,
        tz: String = "Asia/Seoul",
        from: String = "2026-03-02",
        until: String = "2026-06-19",
    ) = LocalTimeRule(weekdays, LocalTime.parse(start), LocalTime.parse(end), tz, LocalDate.parse(from), LocalDate.parse(until))

    fun row(id: String, kind: ItemKind, progress: Progress?, role: Agenda.Role? = Agenda.Role.DUE, title: String = id) = AgendaList.Row(
        itemId = id,
        title = title,
        kind = kind,
        role = role,
        start = null,
        end = null,
        allDay = false,
        shownProgress = JsonNull,
        progress = progress,
        pending = false,
        conflicted = false,
    )

    fun board(local: String, vararg courses: Campus.Course, agenda: AgendaList = AgendaList(emptyMap())): HomeBoard =
        HomeBoard.of(Campus.Timetable(emptyList(), courses.toList()), agenda, seoul(local))
}
