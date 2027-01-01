package campuslife.android.agenda

import campuslife.android.agenda.ItemCreate.Checked
import campuslife.android.agenda.ItemCreate.Draft
import campuslife.android.agenda.ItemCreate.Refusal
import campuslife.wire.DateValue
import campuslife.wire.ItemData
import campuslife.wire.ItemFields
import campuslife.wire.ItemKind
import campuslife.wire.LocalDay
import campuslife.wire.LocalTimeRule
import campuslife.wire.occurrences
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The create form's rules (#117 decision 7): task and event only, a new task planned, one Item with its reminders or a
 * weekly repeat as the Hub's repeat form makes it (item_form.py repeat_rule/occurrences, item_admin.py creates).
 */
class ItemCreateTest {
    @Test
    fun `what has a time is made here, and no other kind`() {
        assertEquals(listOf(ItemKind.TASK, ItemKind.ASSIGNMENT, ItemKind.EXAM, ItemKind.EVENT), ItemCreate.KINDS)
        for (kind in ItemFields.knownKinds - ItemCreate.KINDS.toSet() - ItemKind.FLASHCARD + ItemKind("club_meeting")) {
            assertEquals(kind.value, refused(Refusal.NOT_A_KIND), ItemCreate.check(Draft(kind = kind, title = "x")))
        }
    }

    @Test
    fun `an assignment is due for its course, with what was written of it, and has no progress until the user says so`() {
        val made = single(Draft(kind = ItemKind.ASSIGNMENT, title = "보고서", courseId = COURSE, date = "2026-03-05", time = "23:59", body = "세 쪽 이내\n", reminders = listOf(Instant.parse("2026-03-04T23:00:00Z"))))

        assertEquals(DateValue.At(Instant.parse("2026-03-05T14:59:00Z")), made.dueAt)
        assertEquals(null, made.startsAt)
        assertEquals("세 쪽 이내\n", made.body)
        assertEquals(json("""{"course_id":"$COURSE","reminders":["2026-03-04T23:00:00.000Z"]}"""), made.fields)
        assertEquals(json("""{"course_id":"$COURSE"}"""), single(Draft(kind = ItemKind.ASSIGNMENT, title = "날짜 없음", courseId = COURSE)).fields)
        assertEquals(refused(Refusal.NO_COURSE), ItemCreate.check(Draft(kind = ItemKind.ASSIGNMENT, title = "x")))
    }

    @Test
    fun `an exam starts and ends for its course, and a course left from it goes with no task`() {
        val exam = Draft(kind = ItemKind.EXAM, title = "중간고사", courseId = COURSE, date = "2026-04-20", time = "10:00", endTime = "11:15")
        val made = single(exam)

        assertEquals(DateValue.At(Instant.parse("2026-04-20T01:00:00Z")), made.startsAt)
        assertEquals(DateValue.At(Instant.parse("2026-04-20T02:15:00Z")), made.endsAt)
        assertEquals(null, made.dueAt)
        assertEquals(json("""{"course_id":"$COURSE"}"""), made.fields)
        assertEquals(true, single(exam.copy(time = "", endTime = "")).allDay)
        assertEquals(
            json("""{"course_id":"$COURSE","reminders":["2026-04-19T23:00:00.000Z"]}"""),
            single(exam.copy(reminders = listOf(Instant.parse("2026-04-19T23:00:00Z")))).fields,
        )
        assertEquals(refused(Refusal.NO_COURSE), ItemCreate.check(exam.copy(courseId = null)))
        assertEquals(refused(Refusal.NO_START), ItemCreate.check(exam.copy(date = "", time = "", endTime = "")))
        assertEquals(json("""{"progress":"planned"}"""), single(Draft(title = "할 일", courseId = COURSE)).fields)
    }

    /** "카드 복습" and the page of a lecture make one on the form of its own ([ItemCreate.KINDS] are those of "할 일"). */
    @Test
    fun `a card has its front and back, and a course or none`() {
        val card = Draft(kind = ItemKind.FLASHCARD, title = " 스택은? ", body = "나중에 넣은 것이 먼저", courseId = COURSE)

        assertEquals(ItemData(ItemKind.FLASHCARD, "스택은?", "나중에 넣은 것이 먼저", fields = json("""{"course_id":"$COURSE"}""")), single(card))
        assertEquals(json("{}"), single(card.copy(courseId = null, date = "left", time = "over", reminders = List(2) { Instant.EPOCH })).fields)
        assertEquals(null, single(card.copy(body = "")).body)
        assertEquals(refused(Refusal.NO_TITLE), ItemCreate.check(card.copy(title = " ")))
    }

    /** As on the Hub's form, whose repeat is of times: an assignment is due once, and an exam is held once. */
    @Test
    fun `only a task and an event repeat`() {
        val weekly = Draft(title = "x", courseId = COURSE, date = "2026-03-05", repeat = true, weekdays = setOf(1), start = "10:00", end = "11:00", from = "2026-03-02", until = "2026-03-30")

        assertEquals(listOf(5, 1, 1, 5), ItemCreate.KINDS.map { (ItemCreate.check(weekly.copy(kind = it)) as Checked.Ok).items.size })
    }

    @Test
    fun `what is written of an Item goes with each of a repeat, a blank one with none, and one longer than a row holds is refused`() {
        val weekly = Draft(title = "x", body = "연습실", repeat = true, weekdays = setOf(1), start = "10:00", end = "11:00", from = "2026-03-02", until = "2026-03-09")

        assertEquals(listOf("연습실", "연습실"), (ItemCreate.check(weekly) as Checked.Ok).items.map { it.body })
        assertEquals(null, single(Draft(title = "x", body = " \n")).body)
        assertEquals(refused(Refusal.TOO_LONG), ItemCreate.check(Draft(title = "x", body = "가".repeat(100_001))))
    }

    @Test
    fun `a new task is planned, its title trimmed as on the Hub, and with no date it has no due time`() {
        val made = single(Draft(kind = ItemKind.TASK, title = "  보고서 "))
        assertEquals(ItemData(kind = ItemKind.TASK, title = "보고서", fields = json("""{"progress":"planned"}""")), made)
        assertEquals(refused(Refusal.NO_TITLE), ItemCreate.check(Draft(title = "   ")))
        assertEquals(refused(Refusal.TOO_LONG), ItemCreate.check(Draft(title = "가".repeat(100_001))))
        val long = "a".repeat(600_000)
        val event = Draft(ItemKind.EVENT, "x", date = "2026-03-05", time = "10:00", endDate = "2026-03-05", endTime = "11:00")
        for (typed in listOf(event.copy(date = long), event.copy(time = long), event.copy(endDate = long), event.copy(endTime = long))) assertEquals(refused(Refusal.TOO_LONG), ItemCreate.check(typed))
        val weekly = Draft(title = "x", repeat = true, weekdays = setOf(1), start = "10:00", end = "11:00", from = "2026-03-02", until = "2026-03-30")
        for (typed in listOf(weekly.copy(start = long), weekly.copy(end = long), weekly.copy(from = long), weekly.copy(until = long))) assertEquals(refused(Refusal.TOO_LONG), ItemCreate.check(typed))
        assertEquals("what is hidden does not count", true, ItemCreate.check(weekly.copy(date = long)) is Checked.Ok)
    }

    @Test
    fun `a task's date and time are its due time on Seoul's clock, a date alone an all-day due date`() {
        val timed = single(Draft(title = "보고서", date = "2026-03-05", time = "10:00"))
        assertEquals(DateValue.At(Instant.parse("2026-03-05T01:00:00Z")), timed.dueAt)
        assertEquals(null, timed.allDay)
        assertEquals(null, timed.startsAt)

        val allDay = single(Draft(title = "보고서", date = "2026-03-05"))
        assertEquals(DateValue.On(LocalDay(LocalDate.parse("2026-03-05"), "Asia/Seoul")), allDay.dueAt)
        assertEquals(true, allDay.allDay)
    }

    @Test
    fun `an event starts at its date, to its end time, and takes no end before its start or no date`() {
        val made = single(Draft(kind = ItemKind.EVENT, title = "세미나", date = "2026-03-05", time = "14:00", endTime = "15:30"))
        assertEquals(DateValue.At(Instant.parse("2026-03-05T05:00:00Z")), made.startsAt)
        assertEquals(DateValue.At(Instant.parse("2026-03-05T06:30:00Z")), made.endsAt)
        assertEquals(null, made.dueAt)
        assertEquals(json("{}"), made.fields)

        val allDay = single(Draft(kind = ItemKind.EVENT, title = "축제", date = "2026-03-05"))
        assertEquals(DateValue.On(LocalDay(LocalDate.parse("2026-03-05"), "Asia/Seoul")), allDay.startsAt)
        assertEquals(true, allDay.allDay)

        assertEquals(refused(Refusal.ENDS_BEFORE_START), ItemCreate.check(Draft(kind = ItemKind.EVENT, title = "x", date = "2026-03-05", time = "14:00", endTime = "13:00")))
        assertEquals(refused(Refusal.NO_START), ItemCreate.check(Draft(kind = ItemKind.EVENT, title = "x")))
    }

    @Test
    fun `one Item takes its reminders, and the Hub's rules for them are kept before the Outbox`() {
        val at = Instant.parse("2026-03-04T23:00:00Z")
        val made = single(Draft(title = "보고서", date = "2026-03-05", time = "10:00", reminders = listOf(at)))
        assertEquals(json("""{"progress":"planned","reminders":["2026-03-04T23:00:00.000Z"]}"""), made.fields)
        val event = single(Draft(kind = ItemKind.EVENT, title = "세미나", date = "2026-03-05", time = "14:00", reminders = listOf(at)))
        assertEquals(json("""{"reminders":["2026-03-04T23:00:00.000Z"]}"""), event.fields)

        assertEquals(refused(Refusal.REMINDER_TWICE), ItemCreate.check(Draft(title = "x", reminders = listOf(at, at))))
        assertEquals(refused(Refusal.OUT_OF_YEARS), ItemCreate.check(Draft(title = "x", reminders = listOf(Instant.parse("9999-12-31T23:59:59Z").plusSeconds(1)))))
    }

    @Test
    fun `dates and times that do not read, or fall outside the years 0001 to 9999, are refused before the Outbox`() {
        assertEquals(refused(Refusal.NOT_A_TIME), ItemCreate.check(Draft(title = "x", date = "2026-3-5")))
        assertEquals(refused(Refusal.NOT_A_TIME), ItemCreate.check(Draft(title = "x", date = "2026-03-05", time = "9시")))
        assertEquals(refused(Refusal.NOT_A_TIME), ItemCreate.check(Draft(title = "x", time = "10:00")))
        assertEquals(refused(Refusal.OUT_OF_YEARS), ItemCreate.check(Draft(title = "x", date = "+10000-01-01")))
        // 0001-01-01 08:00 in Seoul (its mean time then, +8:27:52) is in the year 0, before the first an instant is written in.
        assertEquals(refused(Refusal.OUT_OF_YEARS), ItemCreate.check(Draft(title = "x", date = "0001-01-01", time = "08:00")))
        assertEquals(1, repeat(Draft(title = "x", date = "0001-01-01", time = "10:00")).size)
        assertEquals(1, repeat(Draft(title = "x", date = "9999-12-31", time = "23:00")).size)
    }

    @Test
    fun `a repeat makes one Item for each day of a Seoul rule, from its start to its end, and no series`() {
        val made = repeat(Draft(kind = ItemKind.EVENT, title = "스터디", repeat = true, weekdays = setOf(1, 3), start = "09:00", end = "10:30", from = "2026-03-02", until = "2026-03-11"))

        assertEquals(
            listOf("2026-03-02", "2026-03-04", "2026-03-09", "2026-03-11").map { day ->
                ItemData(
                    kind = ItemKind.EVENT,
                    title = "스터디",
                    startsAt = DateValue.At(Instant.parse("${day}T00:00:00Z")),
                    endsAt = DateValue.At(Instant.parse("${day}T01:30:00Z")),
                    fields = json("{}"),
                )
            },
            made,
        )
        val rule = LocalTimeRule(listOf(1, 3), LocalTime.parse("09:00"), LocalTime.parse("10:30"), "Asia/Seoul", LocalDate.parse("2026-03-02"), LocalDate.parse("2026-03-11"))
        assertEquals(rule.occurrences().map { DateValue.At(it.start) to DateValue.At(it.end) }, made.map { it.startsAt to it.endsAt })
    }

    /** A task's occurrences take place (role HAPPENS) as the Hub's repeat form writes them: a start and an end, no due. */
    @Test
    fun `a repeated task is planned, with each day's start and end and no due time`() {
        val made = repeat(Draft(kind = ItemKind.TASK, title = "스터디", repeat = true, weekdays = setOf(3), start = "09:00", end = "10:30", from = "2026-03-02", until = "2026-03-08"))

        assertEquals(
            listOf(ItemData(kind = ItemKind.TASK, title = "스터디", startsAt = DateValue.At(Instant.parse("2026-03-04T00:00:00Z")), endsAt = DateValue.At(Instant.parse("2026-03-04T01:30:00Z")), fields = json("""{"progress":"planned"}"""))),
            made,
        )
    }

    private val weekly = Draft(kind = ItemKind.EVENT, title = "동아리", repeat = true, weekdays = setOf(5), start = "18:00", end = "20:00", from = "2026-03-02", until = "2026-03-31")

    /** Fix 1 row 3: the form hides the single reminders while it repeats, so they neither go out nor stop the save. */
    @Test
    fun `a repeat takes no reminders, as on the Hub, and ones left from the single form do not go out`() {
        assertEquals(4, repeat(weekly).size)
        val made = repeat(weekly.copy(reminders = listOf(Instant.parse("2026-03-06T08:00:00Z"))))
        assertEquals(List(4) { json("{}") }, made.map { it.fields })
    }

    @Test
    fun `what the kind or the repeat hides neither goes out nor decides the save`() {
        val task = single(Draft(title = "보고서", date = "2026-03-05", time = "10:00", endDate = "2026-03-04", endTime = "9시"))
        assertEquals(DateValue.At(Instant.parse("2026-03-05T01:00:00Z")), task.dueAt)
        assertEquals(null, task.endsAt)

        val once = single(Draft(kind = ItemKind.EVENT, title = "세미나", date = "2026-03-05", time = "14:00", weekdays = setOf(9), start = "x", until = "y"))
        assertEquals(DateValue.At(Instant.parse("2026-03-05T05:00:00Z")), once.startsAt)

        assertEquals(4, repeat(weekly.copy(date = "x", time = "25:00", endDate = "y", endTime = "z")).size)
        assertEquals(weekly.copy(date = "", time = ""), ItemCreate.shown(weekly.copy(date = "2026-03-05", time = "10:00")))
    }

    @Test
    fun `24 00 and 25 00 are no time, on a single Item, its end, a repeat or a reminder, and 23 59 is one`() {
        for (time in listOf("24:00", "25:00", "23:60")) {
            assertEquals(time, refused(Refusal.NOT_A_TIME), ItemCreate.check(Draft(title = "x", date = "2026-03-05", time = time)))
            assertEquals(time, refused(Refusal.NOT_A_TIME), ItemCreate.check(Draft(kind = ItemKind.EVENT, title = "x", date = "2026-03-05", time = "10:00", endTime = time)))
            assertEquals(time, refused(Refusal.NOT_A_TIME), ItemCreate.check(weekly.copy(end = time)))
            assertEquals(time, null, ItemEdits.typedInstant("2026-03-05", time))
        }
        assertEquals(DateValue.At(Instant.parse("2026-03-05T14:59:00Z")), single(Draft(title = "x", date = "2026-03-05", time = "23:59")).dueAt)
        assertEquals(4, repeat(weekly.copy(end = "23:59")).size)
        assertEquals(refused(Refusal.NOT_A_TIME), ItemCreate.check(Draft(title = "x", date = "2026-02-30")))
    }

    /** Fix 1 row 4: the Hub's single form takes ends_at as a moment of its own, at or after the start. */
    @Test
    fun `an event's end may fall on a later day, at its start too, but not before it`() {
        val night = single(Draft(kind = ItemKind.EVENT, title = "관측회", date = "2026-03-05", time = "23:00", endDate = "2026-03-06", endTime = "01:00"))
        assertEquals(DateValue.At(Instant.parse("2026-03-05T14:00:00Z")), night.startsAt)
        assertEquals(DateValue.At(Instant.parse("2026-03-05T16:00:00Z")), night.endsAt)
        assertEquals(refused(Refusal.ENDS_BEFORE_START), ItemCreate.check(Draft(kind = ItemKind.EVENT, title = "x", date = "2026-03-05", time = "23:00", endTime = "01:00")))
        assertEquals(refused(Refusal.NOT_A_TIME), ItemCreate.check(Draft(kind = ItemKind.EVENT, title = "x", date = "2026-03-05", time = "23:00", endDate = "2026-03-06")))

        val instant = single(Draft(kind = ItemKind.EVENT, title = "x", date = "2026-03-05", time = "14:00", endTime = "14:00"))
        assertEquals(instant.startsAt, instant.endsAt)

        val days = single(Draft(kind = ItemKind.EVENT, title = "축제", date = "2026-03-05", endDate = "2026-03-07"))
        assertEquals(DateValue.On(LocalDay(LocalDate.parse("2026-03-07"), "Asia/Seoul")), days.endsAt)
        assertEquals(true, days.allDay)
        assertEquals(DateValue.On(LocalDay(LocalDate.parse("2026-03-05"), "Asia/Seoul")), single(Draft(kind = ItemKind.EVENT, title = "x", date = "2026-03-05", endDate = "2026-03-05")).endsAt)
        assertEquals(refused(Refusal.ENDS_BEFORE_START), ItemCreate.check(Draft(kind = ItemKind.EVENT, title = "x", date = "2026-03-05", endDate = "2026-03-04")))
        assertEquals(refused(Refusal.OUT_OF_YEARS), ItemCreate.check(Draft(kind = ItemKind.EVENT, title = "x", date = "2026-03-05", endDate = "+10000-01-01")))
    }

    /** The repeat's own rule (common/local_time_rule): until may be from, the end must be after the start. */
    @Test
    fun `a repeat of one day makes one Item, and one ending at its start is refused`() {
        val made = repeat(weekly.copy(from = "2026-03-06", until = "2026-03-06"))
        assertEquals(listOf(DateValue.At(Instant.parse("2026-03-06T09:00:00Z"))), made.map { it.startsAt })
        assertEquals(refused(Refusal.ENDS_BEFORE_START), ItemCreate.check(weekly.copy(end = weekly.start)))
    }

    @Test
    fun `a repeat needs the date it runs until, on or after the one it runs from`() {
        assertEquals(refused(Refusal.NO_UNTIL), ItemCreate.check(weekly.copy(until = "")))
        assertEquals(refused(Refusal.UNTIL_BEFORE_FROM), ItemCreate.check(weekly.copy(until = "2026-03-01")))
    }

    @Test
    fun `a repeat needs a weekday, a start before its end, a day between its dates, and dates in the years written`() {
        assertEquals(refused(Refusal.NO_WEEKDAY), ItemCreate.check(weekly.copy(weekdays = emptySet())))
        assertEquals(refused(Refusal.ENDS_BEFORE_START), ItemCreate.check(weekly.copy(end = "18:00")))
        assertEquals(refused(Refusal.NOT_A_TIME), ItemCreate.check(weekly.copy(start = "")))
        assertEquals(refused(Refusal.NO_DAY), ItemCreate.check(weekly.copy(from = "2026-03-02", until = "2026-03-05")))
        assertEquals(refused(Refusal.OUT_OF_YEARS), ItemCreate.check(weekly.copy(until = "+10000-01-01")))
    }

    @Test
    fun `a repeat makes at most 200 Items, one batch of Mutations`() {
        val daily = Draft(title = "운동", repeat = true, weekdays = (1..7).toSet(), start = "07:00", end = "08:00", from = "2026-01-01")
        assertEquals(200, repeat(daily.copy(until = "2026-07-19")).size)
        assertEquals(refused(Refusal.TOO_MANY), ItemCreate.check(daily.copy(until = "2026-07-20")))
        // The whole calendar on one weekday: counted, not walked, as the Hub's _days_of.
        assertEquals(refused(Refusal.TOO_MANY), ItemCreate.check(daily.copy(weekdays = setOf(2), from = "0001-01-01", until = "9999-12-31")))
    }

    @Test
    fun `a repeat's days are counted as its walk finds them, before it is walked`() {
        for ((days, from, until) in listOf(Triple(setOf(1, 3), "2026-03-02", "2026-03-11"), Triple(setOf(2, 6, 7), "2026-02-25", "2026-05-03"), Triple(setOf(4), "2026-03-06", "2026-03-11"))) {
            val rule = LocalTimeRule(days.sorted(), LocalTime.parse("07:00"), LocalTime.parse("08:00"), "Asia/Seoul", LocalDate.parse(from), LocalDate.parse(until))
            assertEquals("$days $from..$until", rule.occurrences().size.toLong(), ItemCreate.daysOf(days.sorted(), rule.fromDate, rule.untilDate))
        }
    }

    private fun single(draft: Draft): ItemData = repeat(draft).single()

    private fun repeat(draft: Draft): List<ItemData> = (ItemCreate.check(draft) as ItemCreate.Checked.Ok).items

    private fun refused(why: Refusal) = ItemCreate.Checked.Refused(why)

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text) as JsonObject

    private companion object {
        const val COURSE = "10000000-0000-4000-8000-000000000002"
    }
}
