package campuslife.wire

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import org.junit.Assert.assertEquals
import org.junit.Test

class TimeRuleTest {
    /** Mondays and Wednesdays 09:00-10:15 in Seoul, 2026-03-02 (a Monday) to 2026-03-18. */
    private val rule = LocalTimeRule(
        weekdays = listOf(1, 3),
        start = LocalTime.of(9, 0),
        end = LocalTime.of(10, 15),
        tz = "Asia/Seoul",
        fromDate = LocalDate.of(2026, 3, 2),
        untilDate = LocalDate.of(2026, 3, 18),
    )

    @Test
    fun `a window keeps the days in both it and the rule, both ends included`() {
        assertEquals(
            listOf(
                Occurrence(Instant.parse("2026-03-09T00:00:00Z"), Instant.parse("2026-03-09T01:15:00Z")),
                Occurrence(Instant.parse("2026-03-11T00:00:00Z"), Instant.parse("2026-03-11T01:15:00Z")),
            ),
            rule.occurrences(LocalDate.of(2026, 3, 9), LocalDate.of(2026, 3, 11)),
        )
    }

    @Test
    fun `a window past either end of the rule walks only the rule's days`() {
        assertEquals(
            listOf("2026-03-02T00:00:00Z", "2026-03-18T00:00:00Z"),
            (rule.occurrences(LocalDate.of(2026, 2, 1), LocalDate.of(2026, 3, 2)) +
                rule.occurrences(LocalDate.of(2026, 3, 18), LocalDate.of(2026, 12, 31))).map { it.start.toString() },
        )
        assertEquals(emptyList<Occurrence>(), rule.occurrences(LocalDate.of(2026, 4, 1), LocalDate.of(2026, 4, 30)))
    }

    @Test
    fun `a rule to the last day of the calendar ends there`() {
        val last = rule.copy(weekdays = (1..7).toList(), fromDate = LocalDate.of(9999, 12, 30), untilDate = LocalDate.of(9999, 12, 31))

        assertEquals(2, last.occurrences().size)
    }
}
