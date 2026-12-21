package campuslife.wire

import java.time.LocalDate
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AgendaTest {
    @Test
    fun `a range of dates cannot end before it starts`() {
        assertThrows(IllegalArgumentException::class.java) { DateRange(LocalDate.of(2026, 4, 2), LocalDate.of(2026, 4, 1)) }
    }

    /** #117 decision 1: done is DONE's progress read from fields; one this build does not know, or none, is not done. */
    @Test
    fun `fields are done when their progress is one of DONE, and not when it is another, unknown or absent`() {
        fun fields(progress: JsonElement?): JsonObject =
            JsonObject(listOfNotNull(progress?.let { "progress" to it }).toMap() + ("reminders" to JsonArray(emptyList())))

        val done = Progress.entries.filter { Agenda.isDone(fields(wireJson.encodeToJsonElement(Progress.serializer(), it))) }

        assertEquals(Agenda.DONE, done.toSet())
        assertEquals(Progress.IN_PROGRESS, Agenda.progressOf(fields(JsonPrimitive("in_progress"))))
        for (other in listOf(JsonPrimitive("archived"), JsonPrimitive(1), JsonNull, null)) {
            assertEquals(other.toString(), null, Agenda.progressOf(fields(other)))
            assertEquals(other.toString(), false, Agenda.isDone(fields(other)))
        }
        assertEquals(false, Agenda.isDone(null))
    }
}
