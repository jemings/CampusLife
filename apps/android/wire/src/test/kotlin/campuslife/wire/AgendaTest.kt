package campuslife.wire

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AgendaTest {
    @Test
    fun `an Item is done when it is completed or cancelled, as the Hub's planner says`() {
        assertEquals(setOf(Progress.COMPLETED, Progress.CANCELLED), Agenda.DONE)
    }

    @Test
    fun `a range of dates cannot end before it starts`() {
        assertThrows(IllegalArgumentException::class.java) { DateRange(LocalDate.of(2026, 4, 2), LocalDate.of(2026, 4, 1)) }
    }
}
