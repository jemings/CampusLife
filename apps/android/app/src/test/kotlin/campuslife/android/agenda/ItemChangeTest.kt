package campuslife.android.agenda

import campuslife.android.agenda.ItemChange.Checked
import campuslife.android.agenda.ItemCreate.Refusal
import campuslife.android.data.UserData
import campuslife.wire.ItemKind
import campuslife.wire.wireJson
import java.time.Instant
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** An Item changed on the form that makes one: what it is drawn as, and that only what was typed otherwise is written. */
class ItemChangeTest {
    private fun item(kind: String, fields: String = "{}", columns: String = "") = UserData.ItemView(
        ID, ItemKind(kind), wireJson.parseToJsonElement("""{"id":"$ID","kind":"$kind","title":"보고서","fields":$fields$columns}""").jsonObject,
    )

    private fun changed(view: UserData.ItemView, type: ItemCreate.Draft.() -> ItemCreate.Draft): Map<String, String> =
        (ItemChange.check(view, ItemChange.draftOf(view).type()) as Checked.Ok).values.mapValues { "${it.value}" }

    private fun refused(view: UserData.ItemView, type: ItemCreate.Draft.() -> ItemCreate.Draft): Refusal =
        (ItemChange.check(view, ItemChange.draftOf(view).type()) as Checked.Refused).why

    private val assignment = item(
        "assignment", """{"course_id":"$COURSE","reminders":["2026-03-04T23:00:00.000Z"]}""", ""","body":"세 쪽","due_at":"2026-03-05T14:59:30.000Z"""",
    )
    private val exam = item(
        "exam", """{"course_id":"$COURSE"}""",
        ""","all_day":true,"starts_at":{"date":"2026-04-20","tz":"Asia/Seoul"},"ends_at":{"date":"2026-04-21","tz":"Asia/Seoul"}""",
    )

    @Test
    fun `the form shows an Item as it stands, and left so it writes nothing`() {
        assertEquals(
            ItemCreate.Draft(
                ItemKind.ASSIGNMENT, "보고서", body = "세 쪽", courseId = COURSE, date = "2026-03-05", time = "23:59", reminders = listOf(Instant.parse("2026-03-04T23:00:00Z")),
                dates = ItemCreate.Dates.DUE,
            ),
            ItemChange.draftOf(assignment),
        )
        assertEquals(listOf("2026-04-20", "", "2026-04-21", ""), ItemChange.draftOf(exam).run { listOf(date, time, endDate, endTime) })
        for (view in listOf(assignment, exam, item("note"), item("task", """{"progress":"planned"}"""), item("event"))) assertEquals(emptyMap<String, String>(), changed(view) { this })
    }

    @Test
    fun `each field typed otherwise is written alone`() {
        assertEquals(mapOf("title" to "\"고친 보고서\""), changed(assignment) { copy(title = " 고친 보고서 ") })
        assertEquals(mapOf("body" to "\"네 쪽\""), changed(assignment) { copy(body = "네 쪽") })
        assertEquals(mapOf("body" to "null"), changed(assignment) { copy(body = "") })
        assertEquals(mapOf("fields.course_id" to "\"$OTHER\""), changed(assignment) { copy(courseId = OTHER) })
        assertEquals(mapOf("fields.reminders" to "null"), changed(assignment) { copy(reminders = emptyList()) })
        assertEquals(mapOf("due_at" to "\"2026-03-05T15:00:00.000Z\""), changed(assignment) { copy(date = "2026-03-06", time = "00:00", moveReminders = false) })
    }

    /** What an exam is known by first is its day; its hour comes later. */
    @Test
    fun `a day gets its hours and loses them, and a due time goes`() {
        assertEquals(
            mapOf("starts_at" to "\"2026-04-20T01:00:00.000Z\"", "ends_at" to "\"2026-04-20T02:15:00.000Z\"", "all_day" to "null"),
            changed(exam) { copy(time = "10:00", endDate = "", endTime = "11:15") },
        )
        assertEquals(mapOf("due_at" to """{"date":"2026-03-05","tz":"Asia/Seoul"}""", "all_day" to "true"), changed(assignment) { copy(time = "") })
        assertEquals(mapOf("due_at" to "null"), changed(assignment) { copy(date = "", time = "") })
        assertEquals(mapOf("ends_at" to "null"), changed(exam) { copy(endDate = "") })
    }

    /** One made by a weekly repeat is a task with a start and an end. */
    @Test
    fun `a task with a start and an end is asked for them, and one with a start and a due time for neither`() {
        val lab = item("task", """{"progress":"planned"}""", ""","starts_at":"2026-03-05T01:00:00.000Z","ends_at":"2026-03-05T02:00:00.000Z"""")
        assertEquals(mapOf("ends_at" to "\"2026-03-05T03:00:00.000Z\""), changed(lab) { copy(endTime = "12:00") })

        // The form shows no seconds, and a start it did not change keeps them.
        val stamped = item("event", columns = ""","starts_at":"2026-03-05T01:00:30.000Z","ends_at":"2026-03-05T02:00:30.000Z"""")
        assertEquals(mapOf("ends_at" to "\"2026-03-05T03:00:00.000Z\""), changed(stamped) { copy(endTime = "12:00") })

        val both = item("task", """{"progress":"planned"}""", ""","starts_at":"2026-03-05T01:00:00.000Z","due_at":"2026-03-06T02:00:00.000Z"""")
        assertEquals(ItemCreate.Dates.NONE, ItemChange.draftOf(both).dates)
        assertEquals(mapOf("title" to "\"x\""), changed(both) { copy(title = "x") })
    }

    /** The form shows neither the seconds nor the zone, so the user typed none. */
    @Test
    fun `a date not typed otherwise is as it was, and a day moved stays in its zone`() {
        val stamped = item("event", columns = ""","starts_at":"2026-03-05T01:00:30.000Z","ends_at":"2026-03-05T02:00:30.000Z"""")
        assertEquals(mapOf("starts_at" to "\"2026-03-05T01:30:00.000Z\""), changed(stamped) { copy(time = "10:30") })
        assertEquals(mapOf("ends_at" to "\"2026-03-05T02:30:00.000Z\""), changed(stamped) { copy(endTime = "11:30") })
        assertEquals("to the seconds", Refusal.ENDS_BEFORE_START, refused(stamped) { copy(endTime = "10:00") })

        val abroad = item("event", columns = ""","all_day":true,"starts_at":{"date":"2026-03-05","tz":"America/New_York"},"ends_at":{"date":"2026-03-07","tz":"America/New_York"}""")
        assertEquals(mapOf("starts_at" to """{"date":"2026-03-06","tz":"America/New_York"}"""), changed(abroad) { copy(date = "2026-03-06") })
        assertEquals(mapOf("ends_at" to """{"date":"2026-03-08","tz":"America/New_York"}"""), changed(abroad) { copy(endDate = "2026-03-08") })
        val due = item("task", columns = ""","all_day":true,"due_at":{"date":"2026-03-05","tz":"America/New_York"}""")
        assertEquals(mapOf("due_at" to """{"date":"2026-03-06","tz":"America/New_York"}"""), changed(due) { copy(date = "2026-03-06") })
    }

    @Test
    fun `a title shown with blanks around it is not written for them`() {
        val spaced = UserData.ItemView(ID, ItemKind.NOTE, wireJson.parseToJsonElement("""{"id":"$ID","kind":"note","title":" 메모 ","fields":{}}""").jsonObject)

        assertEquals(mapOf("body" to "\"큐\""), changed(spaced) { copy(body = "큐") })
    }

    /** The rule of "마감 바꾸기" ([ItemEdits.dueMove]). */
    @Test
    fun `a due time moved takes the reminders along, unless the user has them stay`() {
        val at = Instant.parse("2026-03-01T00:00:00Z")
        fun ItemCreate.Draft.later() = copy(date = "2026-03-12")

        assertEquals(mapOf("due_at" to "\"2026-03-12T14:59:00.000Z\"", "fields.reminders" to """["2026-03-11T22:59:30.000Z"]"""), changed(assignment) { later() })
        assertEquals(mapOf("due_at" to "\"2026-03-12T14:59:00.000Z\""), changed(assignment) { later().copy(moveReminders = false) })
        assertEquals(
            "one typed on the form is where it was put",
            """["2026-03-11T22:59:30.000Z","2026-03-01T00:00:00.000Z"]""",
            changed(assignment) { later().copy(reminders = reminders + at) }["fields.reminders"],
        )
        assertEquals("one taken away stays away", "null", changed(assignment) { later().copy(reminders = emptyList()) }["fields.reminders"])
        assertEquals("with no due time there is nowhere to move", setOf("due_at"), changed(assignment) { copy(date = "", time = "") }.keys)
    }

    /** The end is typed as an hour alone while it is on the day it starts. */
    @Test
    fun `an event of one day whose day alone is moved ends on the day it is moved to`() {
        val event = item("event", columns = ""","starts_at":"2026-03-05T01:00:00.000Z","ends_at":"2026-03-05T02:00:00.000Z"""")

        assertEquals(mapOf("starts_at" to "\"2026-03-12T01:00:00.000Z\"", "ends_at" to "\"2026-03-12T02:00:00.000Z\""), changed(event) { copy(date = "2026-03-12") })
    }

    /** The choice to take them along is shown for it alone. */
    @Test
    fun `reminders with no time of the Item to go by do not move with one`() {
        val undated = item("task", """{"progress":"planned","reminders":["2026-03-04T23:00:00.000Z"]}""")

        assertEquals(listOf(false, true), listOf(undated, assignment).map { ItemChange.movesReminders(it, ItemChange.draftOf(it)) })
    }

    /** What is due has become what begins and ends, as on another screen: a due time typed is no start. */
    @Test
    fun `a time typed is not put over an Item asked for other times since, and the words are`() {
        val lab = ItemChange.draftOf(item("task", """{"progress":"planned"}""", ""","starts_at":"2026-03-05T01:00:00.000Z","ends_at":"2026-03-05T02:00:00.000Z""""))
        val drawn = ItemChange.draftOf(item("task", """{"progress":"planned"}""", ""","due_at":"2026-03-05T01:00:00.000Z""""))

        assertEquals(lab.copy(title = "실습"), ItemChange.retyped(drawn.copy(title = "실습", date = "2026-03-20", time = "18:00"), drawn, now = lab))
    }

    /** What begins late is late for the same reminders as what is due late (D55). */
    @Test
    fun `a start moved takes the reminders along as a due time does, and an end moved leaves them`() {
        val held = Instant.parse("2026-04-19T23:00:00Z")
        for (kind in listOf("exam", "event")) {
            val of = item(
                kind, """{"course_id":"$COURSE","reminders":["2026-04-19T23:00:00.000Z"]}""", ""","starts_at":"2026-04-20T01:00:30.000Z","ends_at":"2026-04-20T02:00:00.000Z"""",
            )
            fun move(type: ItemCreate.Draft.() -> ItemCreate.Draft) = ItemChange.dueMove(of, ItemChange.draftOf(of).type())
            assertEquals(kind, true, ItemChange.movesReminders(of, ItemChange.draftOf(of)))
            val earlier = changed(of) { copy(time = "09:00", endTime = "10:00") }
            assertEquals(kind, setOf("starts_at", "ends_at", "fields.reminders"), earlier.keys)
            assertEquals(kind, """["2026-04-19T21:59:30.000Z"]""", earlier["fields.reminders"])
            assertEquals(kind, setOf("starts_at"), changed(of) { copy(time = "09:00", moveReminders = false) }.keys)
            assertEquals("the end alone", setOf("ends_at"), changed(of) { copy(endTime = "11:30") }.keys)
            assertEquals(null, move { copy(endTime = "11:30") })
            assertEquals(null to listOf(held), move { copy(time = "07:30", moveReminders = false) }?.run { reminders to late })
            assertEquals("from a moment to a day there is no length", true, move { copy(time = "", endTime = "") }?.reshaped)
        }
    }

    @Test
    fun `the form tells where the reminders go, which ring too late, and why they stay`() {
        fun move(type: ItemCreate.Draft.() -> ItemCreate.Draft) = ItemChange.dueMove(assignment, ItemChange.draftOf(assignment).type())
        val (held, typed) = listOf("2026-03-04T23:00:00Z", "2026-03-04T00:00:00Z").map(Instant::parse)

        assertEquals(null, move { this })
        assertEquals(null, move { copy(date = "2026-03-") })
        assertEquals(listOf(Instant.parse("2026-03-02T22:59:30Z")) to emptyList<Instant>(), move { copy(date = "2026-03-03") }?.run { reminders to late })
        assertEquals(null to listOf(held), move { copy(date = "2026-03-03", moveReminders = false) }?.run { reminders to late })
        assertEquals("one typed too", listOf(typed), move { copy(date = "2026-03-03", reminders = reminders + typed) }?.late)
        assertEquals("from a moment to a day there is no length", listOf(true, true), move { copy(time = "") }?.run { listOf(notMoved, reshaped) })
    }

    /** The form asks a start of an exam, and this one has none: its due time is moved on its screen alone. */
    @Test
    fun `an exam with a due time and no start keeps it, and has its words alone`() {
        val due = item("exam", """{"course_id":"$COURSE"}""", ""","due_at":"2026-03-06T02:00:00.000Z"""")

        assertEquals(ItemCreate.Dates.NONE, ItemChange.draftOf(due).dates)
        assertEquals(mapOf("title" to "\"x\""), changed(due) { copy(title = "x") })
    }

    /** Two screens change one Item: what the form did not type is as the other left it, each reminder of its own. */
    @Test
    fun `what was typed is put over an Item changed since, and the rest is as it is now`() {
        val typed = ItemChange.draftOf(assignment).copy(title = "고친 보고서", reminders = emptyList())
        val moved = item("assignment", """{"course_id":"$OTHER","reminders":["2026-03-05T23:00:00.000Z"]}""", ""","body":"네 쪽","due_at":"2026-03-06T14:59:30.000Z"""")

        assertEquals(
            ItemChange.draftOf(moved).copy(title = "고친 보고서"),
            ItemChange.retyped(typed, drawn = ItemChange.draftOf(assignment), now = ItemChange.draftOf(moved)),
        )
        val same = ItemChange.draftOf(assignment).copy(title = "새 보고서")
        assertEquals(same.copy(title = "고친 보고서", reminders = emptyList()), ItemChange.retyped(typed, drawn = ItemChange.draftOf(assignment), now = same))
        val now = ItemChange.draftOf(moved).copy(title = "다른 데서 고친 보고서")
        assertEquals(now, ItemChange.retyped(ItemChange.draftOf(assignment), drawn = ItemChange.draftOf(assignment), now))
    }

    @Test
    fun `an Item of another kind has its words alone, and one with no day yet keeps none`() {
        assertEquals(mapOf("title" to "\"2주차\"", "body" to "\"큐\""), changed(item("note")) { copy(title = "2주차", body = "큐") })
        assertEquals(ItemCreate.Dates.NONE, ItemChange.draftOf(item("lecture_session", """{"course_id":"$COURSE"}""")).dates)
        assertEquals(mapOf("title" to "\"중간\""), changed(item("exam", """{"course_id":"$COURSE"}""")) { copy(title = "중간") })
    }

    @Test
    fun `a card's front, back and course are changed, and its choices and where it came from stay`() {
        val card = item("flashcard", """{"course_id":"$COURSE","forked_from_artifact":"$OTHER","mcq":{"choices":["가","나"],"answer":1}}""", ""","body":"해설"""")

        assertEquals(mapOf("title" to "\"앞\"", "body" to "\"뒤\""), changed(card) { copy(title = "앞", body = "뒤") })
        assertEquals(mapOf("fields.course_id" to "null"), changed(card) { copy(courseId = null) })
        assertEquals(mapOf("fields.course_id" to "\"$OTHER\""), changed(card) { copy(courseId = OTHER) })
    }

    @Test
    fun `what the owner would refuse is refused on the form`() {
        assertEquals(Refusal.NO_TITLE, refused(assignment) { copy(title = " ") })
        assertEquals(Refusal.TOO_LONG, refused(assignment) { copy(body = "가".repeat(100_001)) })
        assertEquals(Refusal.NO_COURSE, refused(assignment) { copy(courseId = null) })
        assertEquals(Refusal.NOT_A_TIME, refused(assignment) { copy(time = "24:00") })
        assertEquals(Refusal.NO_START, refused(exam) { copy(date = "", endDate = "") })
        assertEquals(Refusal.ENDS_BEFORE_START, refused(exam) { copy(endDate = "2026-04-19") })
    }

    /** They stay as they are: written from what this build reads of them, the rest would be lost. */
    @Test
    fun `reminders this build cannot read are neither shown nor written`() {
        val odd = item("task", """{"progress":"planned","reminders":["later",{"at":1}]}""")

        assertEquals(mapOf("title" to "\"x\""), changed(odd) { copy(title = "x", reminders = listOf(Instant.parse("2026-03-04T23:00:00Z"))) })
        assertEquals(false, ItemChange.takesReminders(odd))
        assertEquals(true, ItemChange.takesReminders(assignment))
    }

    private companion object {
        const val ID = "10000000-0000-4000-8000-000000000001"
        const val COURSE = "10000000-0000-4000-8000-000000000002"
        const val OTHER = "10000000-0000-4000-8000-000000000003"
    }
}
