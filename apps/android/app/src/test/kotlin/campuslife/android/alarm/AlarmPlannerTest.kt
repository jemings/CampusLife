package campuslife.android.alarm

import campuslife.android.data.UserData
import campuslife.wire.AnnouncementFields
import campuslife.wire.AssignmentFields
import campuslife.wire.CourseFields
import campuslife.wire.EventFields
import campuslife.wire.ExamFields
import campuslife.wire.ItemFields
import campuslife.wire.ItemKind
import campuslife.wire.LocalTimeRule
import campuslife.wire.OpportunityFields
import campuslife.wire.Progress
import campuslife.wire.TaskFields
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

class AlarmPlannerTest {
    /** Monday 2026-03-02 08:00 in Seoul. */
    private val now = Instant.parse("2026-03-01T23:00:00Z")

    @Test
    fun `a class rings its lead before each meeting within the horizon`() {
        val course = view(ItemKind.COURSE, "자료구조", CourseFields(room = "공학관 301", scheduleSlots = listOf(SLOT)))

        val alarms = AlarmPlanner.plan(listOf(course), ClassAlarms(), now)

        assertEquals(
            listOf("2026-03-01T23:50:00Z", "2026-03-03T23:50:00Z", "2026-03-08T23:50:00Z"),
            alarms.map { it.at.toString() },
        )
        val first = alarms.first()
        assertEquals(
            listOf(AlarmKind.CLASS, course.id, "자료구조", Instant.parse("2026-03-02T00:00:00Z"), "공학관 301"),
            listOf(first.kind, first.itemId, first.title, first.startsAt, first.detail),
        )
        assertEquals(alarms.size, alarms.map { it.key }.toSet().size)
    }

    @Test
    fun `the lead is the device's setting, and with the pre-class alarm off no class rings`() {
        val course = view(ItemKind.COURSE, "자료구조", CourseFields(scheduleSlots = listOf(SLOT)))

        assertEquals(
            Instant.parse("2026-03-01T23:30:00Z"),
            AlarmPlanner.plan(listOf(course), ClassAlarms(leadMinutes = 30), now).first().at,
        )
        assertEquals(emptyList<Alarm>(), AlarmPlanner.plan(listOf(course), ClassAlarms(enabled = false), now))
    }

    @Test
    fun `an alarm whose moment has passed is left out though its class has not begun`() {
        val course = view(ItemKind.COURSE, "자료구조", CourseFields(scheduleSlots = listOf(SLOT)))

        val alarms = AlarmPlanner.plan(listOf(course), ClassAlarms(), Instant.parse("2026-03-01T23:55:00Z"))

        assertEquals(Instant.parse("2026-03-03T23:50:00Z"), alarms.first().at)
    }

    @Test
    fun `the reminders of every kind ring, the six that carry them and a kind this build does not know`() {
        val at = Instant.parse("2026-03-03T00:00:00Z")
        val items = listOf(
            view(ItemKind.TASK, "task", TaskFields(Progress.INBOX, reminders = listOf(at))),
            view(ItemKind.ASSIGNMENT, "assignment", AssignmentFields(COURSE_ID, reminders = listOf(at))),
            view(ItemKind.EXAM, "exam", ExamFields(COURSE_ID, reminders = listOf(at))),
            view(ItemKind.EVENT, "event", EventFields(reminders = listOf(at))),
            view(ItemKind.OPPORTUNITY, "opportunity", OpportunityFields(reminders = listOf(at))),
            view(ItemKind.ANNOUNCEMENT, "announcement", AnnouncementFields(reminders = listOf(at))),
            view(ItemKind("club_meeting"), "club", JsonObject(mapOf("reminders" to JsonArray(listOf(JsonPrimitive("2026-03-03T00:00:00.000Z")))))),
        )

        val alarms = AlarmPlanner.plan(items, ClassAlarms(), now)

        assertEquals(items.map { it.id to it.title }, alarms.map { it.itemId to it.title })
        assertEquals(setOf(AlarmKind.REMINDER to at), alarms.map { it.kind to it.at }.toSet())
    }

    @Test
    fun `reminders past or beyond the horizon wait, and one that is no instant is passed over`() {
        val task = view(
            ItemKind.TASK,
            "보고서",
            JsonObject(
                mapOf(
                    "progress" to JsonPrimitive("planned"),
                    "reminders" to JsonArray(
                        listOf(
                            "2026-03-01T22:59:59.999Z",
                            "2026-03-01T23:00:00.000Z",
                            "2026-03-01T23:00:00.001Z",
                            "tomorrow",
                            "2026-03-09T23:00:00.000Z",
                            "2026-03-09T23:00:00.001Z",
                        ).map(::JsonPrimitive),
                    ),
                ),
            ),
        )

        val alarms = AlarmPlanner.plan(listOf(task), ClassAlarms(), now)

        assertEquals(listOf("2026-03-01T23:00:00.001Z", "2026-03-09T23:00:00Z"), alarms.map { it.at.toString() })
    }

    @Test
    fun `a plan keeps the soonest alarms up to its cap`() {
        val many = (0 until AlarmPlanner.MAX_ALARMS + 20).map { now.plusSeconds(60L * (it + 1)) }
        val task = view(ItemKind.TASK, "많음", TaskFields(Progress.INBOX, reminders = many.reversed()))

        val alarms = AlarmPlanner.plan(listOf(task), ClassAlarms(), now)

        assertEquals(many.take(AlarmPlanner.MAX_ALARMS), alarms.map { it.at })
    }

    @Test
    fun `one meeting rings once, and a slot or a course that cannot be read leaves the rest planned`() {
        val twice = view(ItemKind.COURSE, "자료구조", CourseFields(scheduleSlots = listOf(SLOT, SLOT, SLOT.copy(tz = "Mars/Base"))))
        val unreadable = view(ItemKind.COURSE, "운영체제", JsonObject(mapOf("schedule_slots" to JsonPrimitive("월 9시"))))

        val alarms = AlarmPlanner.plan(listOf(unreadable, twice), ClassAlarms(), now)

        assertEquals(listOf(twice.id), alarms.map { it.itemId }.distinct())
        assertEquals(3, alarms.size)
    }

    /** #117 decision 1: Agenda.DONE leaves an Item's reminders out of the plan, and its reminders stay as they are. */
    @Test
    fun `a done item rings no reminder and keeps them, and any other progress or none rings`() {
        val at = Instant.parse("2026-03-03T00:00:00Z")
        val done = view(ItemKind.TASK, "completed", TaskFields(Progress.COMPLETED, reminders = listOf(at)))
        val items = listOf(
            done,
            view(ItemKind.ASSIGNMENT, "cancelled", AssignmentFields(COURSE_ID, progress = Progress.CANCELLED, reminders = listOf(at))),
            view(ItemKind.OPPORTUNITY, "opportunity completed", OpportunityFields(progress = Progress.COMPLETED, reminders = listOf(at))),
            view(ItemKind.TASK, "planned", TaskFields(Progress.PLANNED, reminders = listOf(at))),
            view(ItemKind.TASK, "blocked", TaskFields(Progress.BLOCKED, reminders = listOf(at))),
            view(
                ItemKind.TASK,
                "archived",
                JsonObject(mapOf("progress" to JsonPrimitive("archived"), "reminders" to JsonArray(listOf(JsonPrimitive("2026-03-03T00:00:00.000Z"))))),
            ),
            view(ItemKind.ASSIGNMENT, "none", AssignmentFields(COURSE_ID, reminders = listOf(at))),
        )

        val alarms = AlarmPlanner.plan(items, ClassAlarms(), now)

        assertEquals(listOf("planned", "blocked", "archived", "none"), alarms.map { it.title })
        assertEquals(TaskFields(Progress.COMPLETED, reminders = listOf(at)), done.typedFields())
    }

    private fun view(kind: ItemKind, title: String, fields: ItemFields) = view(kind, title, fields.toJson())

    private fun view(kind: ItemKind, title: String, fields: JsonObject): UserData.ItemView {
        val id = UUID.randomUUID().toString()
        val row = JsonObject(
            mapOf(
                "id" to JsonPrimitive(id),
                "kind" to JsonPrimitive(kind.value),
                "title" to JsonPrimitive(title),
                "fields" to fields,
            ),
        )
        return UserData.ItemView(id, kind, row, pending = false)
    }

    private companion object {
        const val COURSE_ID = "0b6c8f2e-3d4a-4e5b-9c6d-7e8f9a0b1c2d"

        /** Mondays and Wednesdays 09:00-10:15 in Seoul through the spring term. */
        val SLOT = LocalTimeRule(
            weekdays = listOf(1, 3),
            start = LocalTime.of(9, 0),
            end = LocalTime.of(10, 15),
            tz = "Asia/Seoul",
            fromDate = LocalDate.of(2026, 3, 2),
            untilDate = LocalDate.of(2026, 6, 19),
        )
    }
}
