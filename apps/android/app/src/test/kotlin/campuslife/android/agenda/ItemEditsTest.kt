package campuslife.android.agenda

import campuslife.wire.DateValue
import campuslife.wire.ItemKind
import campuslife.wire.LocalDay
import campuslife.wire.Progress
import java.time.Instant
import java.time.LocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Item screen's edits as values (#117 decisions 6, 9). The moves and the late reminders are the expected values of
 * the contract's vectors (fixtures/reminders/moved, late), written out: the screen binds Wire's rule, it does not
 * make its own.
 */
class ItemEditsTest {
    @Test
    fun `a task chooses among the six progress values, an assignment and an opportunity also none, another kind nothing`() {
        val six = listOf(Progress.INBOX, Progress.PLANNED, Progress.IN_PROGRESS, Progress.BLOCKED, Progress.COMPLETED, Progress.CANCELLED)
        assertEquals(six, ItemEdits.progressChoices(ItemKind.TASK))
        assertEquals(six + null, ItemEdits.progressChoices(ItemKind.ASSIGNMENT))
        assertEquals(six + null, ItemEdits.progressChoices(ItemKind.OPPORTUNITY))
        assertEquals(emptyList<Progress?>(), ItemEdits.progressChoices(ItemKind.EXAM))
    }

    /** moved/by_the_length_of_an_instant_move. */
    @Test
    fun `a due time moved by two hours moves its reminders by two hours`() {
        val move = ItemEdits.dueMove(at("2026-03-31T23:00:00.000Z"), At("2026-04-01T00:00:00.000Z"), At("2026-04-01T02:00:00.000Z"), move = true)

        assertEquals(at("2026-04-01T01:00:00.000Z"), move.reminders)
        assertFalse(move.notMoved)
        assertFalse(move.merged)
    }

    /** moved/by_the_days_of_an_all_day_move. */
    @Test
    fun `an all-day due date moved two days moves its reminders two days`() {
        val move = ItemEdits.dueMove(at("2026-03-31T15:00:00.000Z", "2026-04-01T00:00:00.000Z"), On("2026-04-01"), On("2026-04-03"), move = true)

        assertEquals(at("2026-04-02T15:00:00.000Z", "2026-04-03T00:00:00.000Z"), move.reminders)
    }

    /** moved/in_their_own_order: the array keeps its order, which a later `seen` compares. */
    @Test
    fun `moved reminders keep their own order`() {
        val move = ItemEdits.dueMove(at("2026-03-31T12:00:00.000Z", "2026-03-30T12:00:00.000Z"), At("2026-04-01T00:00:00.000Z"), At("2026-04-02T00:00:00.000Z"), true)

        assertEquals(at("2026-04-01T12:00:00.000Z", "2026-03-31T12:00:00.000Z"), move.reminders)
    }

    /** moved/two_reminders_the_move_makes_one_keep_the_first. */
    @Test
    fun `two reminders the move puts at one moment are kept as one, and the screen says so`() {
        val held = at("1987-10-10T16:30:00.000Z", "1987-10-01T00:00:00.000Z", "1987-10-10T17:30:00.000Z")

        val move = ItemEdits.dueMove(held, On("2026-03-03"), On("2026-03-04"), move = true)

        assertEquals(at("1987-10-11T17:30:00.000Z", "1987-10-02T00:00:00.000Z"), move.reminders)
        assertTrue(move.merged)
    }

    /** moved/a_move_past_the_last_year: nothing moves, and the screen says so. */
    @Test
    fun `a move that would take a reminder past the last year moves none of them`() {
        val move = ItemEdits.dueMove(at("2025-12-30T00:00:00.000Z", "2027-01-02T00:00:00.000Z"), On("2026-01-01"), On("9998-12-31"), move = true)

        assertNull(move.reminders)
        assertTrue(move.notMoved)
    }

    @Test
    fun `reminders stay when the move is not asked for, when there are none, or when there was no due time`() {
        val held = at("2026-03-31T23:00:00.000Z")
        assertNull(ItemEdits.dueMove(held, At("2026-04-01T00:00:00.000Z"), At("2026-04-01T02:00:00.000Z"), move = false).reminders)
        val none = ItemEdits.dueMove(emptyList(), At("2026-04-01T00:00:00.000Z"), At("2026-04-01T02:00:00.000Z"), move = true)
        assertNull(none.reminders)
        // No reminders is no move that failed.
        assertFalse(none.notMoved)
        val fromNone = ItemEdits.dueMove(held, null, At("2026-04-01T02:00:00.000Z"), move = true)
        assertNull(fromNone.reminders)
        assertFalse(fromNone.notMoved)
    }

    /** late/after_a_due_instant, with the reminders staying. */
    @Test
    fun `a due time moved before its reminders warns of the ones that ring after it`() {
        val held = at("2026-04-01T09:00:00.000Z", "2026-04-01T15:00:00.000Z", "2026-04-02T00:00:00.000Z")

        val move = ItemEdits.dueMove(held, At("2026-04-03T00:00:00.000Z"), At("2026-04-01T14:59:59.999Z"), move = false)

        assertEquals(at("2026-04-01T15:00:00.000Z", "2026-04-02T00:00:00.000Z"), move.late)
    }

    /** late/an_all_day_due_date_from_midnight_after_it: an all-day date ends at Seoul's midnight after it. */
    @Test
    fun `an all-day due date warns of the reminders from the midnight after it in Seoul`() {
        val held = at("2026-03-31T15:00:00.000Z", "2026-04-01T14:59:59.999Z", "2026-04-01T15:00:00.000Z")

        assertEquals(at("2026-04-01T15:00:00.000Z"), ItemEdits.dueMove(held, On("2026-04-05"), On("2026-04-01"), move = false).late)
    }

    @Test
    fun `the late warning is of the reminders the move leaves`() {
        // Moved with the due time, none rings after it.
        val move = ItemEdits.dueMove(at("2026-03-31T23:00:00.000Z"), At("2026-04-01T00:00:00.000Z"), At("2026-03-31T00:00:00.000Z"), move = true)
        assertEquals(at("2026-03-30T23:00:00.000Z"), move.reminders)
        assertEquals(emptyList<Instant>(), move.late)
    }

    /** #117 PR3 review: the Hub's Item form writes no key whose text is left as drawn (item_form.py). */
    @Test
    fun `a due time left as drawn changes nothing, though the drawn text drops its seconds`() {
        val drawn = At("2026-03-05T14:59:59.999Z")
        assertEquals("2026-03-05" to "23:59", ItemEdits.dueText(drawn))

        val change = ItemEdits.dueChange(drawn, false, at("2026-03-05T00:00:00.000Z"), at("2026-03-05T00:00:00.000Z"), "2026-03-05", " 23:59", move = true)

        assertEquals(ItemEdits.DueChange.Unchanged, change)
        assertEquals(
            ItemEdits.DueChange.Unchanged,
            ItemEdits.dueChange(On("2026-04-01", "America/New_York"), true, emptyList(), emptyList(), "2026-04-01", "", move = true),
        )
    }

    /** moved/by_the_length_of_an_instant_move, typed on Seoul's clock. */
    @Test
    fun `a due time typed anew moves its reminders by Wire's rule`() {
        val change = ItemEdits.dueChange(At("2026-04-01T00:00:00.000Z"), false, at("2026-03-31T23:00:00.000Z"), at("2026-03-31T23:00:00.000Z"), "2026-04-01", "11:00", true)

        val move = (change as ItemEdits.DueChange.Saves).move
        assertEquals(At("2026-04-01T02:00:00.000Z"), move.to)
        assertEquals(at("2026-04-01T01:00:00.000Z"), move.reminders)
    }

    /** The one check before the Outbox covers the due time too: what the Hub's instant pattern refuses is never queued. */
    @Test
    fun `a due time outside the years the contract writes is refused`() {
        // Seoul's clock in year 1 is +08:27:52, so 08:00 there is in year 0 in UTC.
        val refused = ItemEdits.DueChange.Refused(ItemEdits.Refusal.OUT_OF_YEARS)
        assertEquals(refused, ItemEdits.dueChange(At("2026-04-01T00:00:00.000Z"), false, emptyList(), emptyList(), "0001-01-01", "08:00", true))
        // 10000-01-01 08:00 in Seoul is still 9999 in UTC, which the contract writes; 10:00 is not.
        assertEquals(At("9999-12-31T23:00:00.000Z"), (ItemEdits.dueChange(At("2026-04-01T00:00:00.000Z"), false, emptyList(), emptyList(), "+10000-01-01", "08:00", true) as ItemEdits.DueChange.Saves).move.to)
        assertEquals(refused, ItemEdits.dueChange(At("2026-04-01T00:00:00.000Z"), false, emptyList(), emptyList(), "+10000-01-01", "10:00", true))
        assertEquals(refused, ItemEdits.dueChange(On("2026-04-01"), true, emptyList(), emptyList(), "+10000-01-01", "", true))
        assertEquals(
            ItemEdits.DueChange.Refused(ItemEdits.Refusal.NOT_A_TIME),
            ItemEdits.dueChange(At("2026-04-01T00:00:00.000Z"), false, emptyList(), emptyList(), "2026-04-01", "", true),
        )
    }

    @Test
    fun `reminders this build cannot read stay as the due time moves, and the late warning reads the ones it can`() {
        val change = ItemEdits.dueChange(At("2026-04-03T00:00:00.000Z"), false, null, at("2026-04-02T00:00:00.000Z"), "2026-04-01", "09:00", move = true)

        val move = (change as ItemEdits.DueChange.Saves).move
        assertNull(move.reminders)
        assertFalse(move.notMoved)
        assertEquals(at("2026-04-02T00:00:00.000Z"), move.late)
    }

    @Test
    fun `a due time typed keeps the shape the Item has, an all-day date in its own zone`() {
        assertEquals(On("2026-04-03", "America/New_York"), ItemEdits.typedDue(allDay = true, tz = "America/New_York", date = "2026-04-03", time = "09:00"))
        assertEquals(At("2026-04-03T00:30:00Z"), ItemEdits.typedDue(allDay = false, tz = "Asia/Seoul", date = "2026-04-03", time = "09:30"))
        assertNull(ItemEdits.typedDue(allDay = false, tz = "Asia/Seoul", date = "2026-04-03", time = ""))
        assertNull(ItemEdits.typedDue(allDay = true, tz = "Asia/Seoul", date = "4월 3일", time = ""))
    }

    @Test
    fun `a reminder typed reads on Seoul's clock`() {
        assertEquals(Instant.parse("2026-04-02T23:00:00Z"), ItemEdits.typedInstant("2026-04-03", "08:00"))
        assertNull(ItemEdits.typedInstant("2026-04-03", "8시"))
        assertNull(ItemEdits.typedInstant("2026-02-30", "08:00"))
    }

    @Test
    fun `a reminder added goes after the ones held, in their own order, and one already there is refused`() {
        val held = at("2026-04-02T00:00:00.000Z", "2026-04-01T00:00:00.000Z")

        assertEquals(
            ItemEdits.Checked.Ok(at("2026-04-02T00:00:00.000Z", "2026-04-01T00:00:00.000Z", "2026-03-31T00:00:00.000Z")),
            ItemEdits.added(held, Instant.parse("2026-03-31T00:00:00Z")),
        )
        assertEquals(ItemEdits.Checked.Refused(ItemEdits.Refusal.ALREADY_THERE), ItemEdits.added(held, Instant.parse("2026-04-01T00:00:00Z")))
    }

    @Test
    fun `a reminder removed leaves the others in their own order`() {
        val held = at("2026-04-03T00:00:00.000Z", "2026-04-01T00:00:00.000Z", "2026-04-02T00:00:00.000Z")

        assertEquals(
            ItemEdits.Checked.Ok(at("2026-04-03T00:00:00.000Z", "2026-04-02T00:00:00.000Z")),
            ItemEdits.removed(held, Instant.parse("2026-04-01T00:00:00Z")),
        )
    }

    /** The one check before the Outbox: what the schema and the Hub refuse is never queued. */
    @Test
    fun `the check before the Outbox refuses a moment twice and one outside the years, and writes milliseconds`() {
        assertEquals(
            ItemEdits.Checked.Refused(ItemEdits.Refusal.ALREADY_THERE),
            ItemEdits.checked(listOf(Instant.parse("2026-04-01T00:00:00.000Z"), Instant.parse("2026-04-01T00:00:00.000400Z"))),
        )
        assertEquals(ItemEdits.Checked.Refused(ItemEdits.Refusal.OUT_OF_YEARS), ItemEdits.checked(listOf(Instant.parse("+10000-01-01T00:00:00Z"))))
        assertEquals(ItemEdits.Checked.Refused(ItemEdits.Refusal.OUT_OF_YEARS), ItemEdits.checked(listOf(Instant.parse("-0001-12-31T00:00:00Z"))))
        assertEquals(ItemEdits.Checked.Ok(at("2026-04-01T00:00:00.123Z")), ItemEdits.checked(listOf(Instant.parse("2026-04-01T00:00:00.123456Z"))))
    }

    @Test
    fun `no reminders left are written as none, and the reminders held read in their own order`() {
        assertEquals(JsonNull, ItemEdits.json(emptyList()))
        assertEquals(Json.parseToJsonElement("""["2026-04-02T00:00:00.000Z","2026-04-01T00:00:00.000Z"]"""), ItemEdits.json(at("2026-04-02T00:00:00.000Z", "2026-04-01T00:00:00.000Z")))
        assertEquals(at("2026-04-02T00:00:00.000Z", "2026-04-01T00:00:00.000Z"), ItemEdits.held(fields("""{"reminders":["2026-04-02T00:00:00.000Z","2026-04-01T00:00:00.000Z"]}""")))
        assertEquals(emptyList<Instant>(), ItemEdits.held(fields("{}")))
        assertNull(ItemEdits.held(fields("""{"reminders":"tomorrow"}""")))
    }

    private fun at(vararg instants: String): List<Instant> = instants.map(Instant::parse)

    private fun fields(json: String) = Json.parseToJsonElement(json) as JsonObject

    @Suppress("TestFunctionName")
    private fun At(instant: String) = DateValue.At(Instant.parse(instant))

    @Suppress("TestFunctionName")
    private fun On(date: String, tz: String = "Asia/Seoul") = DateValue.On(LocalDay(LocalDate.parse(date), tz))
}
