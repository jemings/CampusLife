package campuslife.wire

import java.time.LocalDate
import org.junit.Assert.assertThrows
import org.junit.Test

class AgendaTest {
    @Test
    fun `a range of dates cannot end before it starts`() {
        assertThrows(IllegalArgumentException::class.java) { DateRange(LocalDate.of(2026, 4, 2), LocalDate.of(2026, 4, 1)) }
    }
}
