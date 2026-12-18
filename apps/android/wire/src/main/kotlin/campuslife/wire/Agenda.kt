package campuslife.wire

import java.time.Instant
import java.time.LocalDate

/** Local dates from [first] to [last], both included. */
data class DateRange(val first: LocalDate, val last: LocalDate) {
    fun meets(other: DateRange): Boolean = false
}

/** The agenda, the Hub's agenda.entries over cached Items. */
object Agenda {
    enum class Role(val wire: String) {
        DUE("due"),
        HAPPENS("happens"),
        OPENS("opens"),
        SESSION("session"),
    }

    data class Entry(val item: Item, val role: Role, val start: DateValue, val end: DateValue?, val allDay: Boolean, val days: DateRange)

    val DONE: Set<Progress> = emptySet()

    fun entries(items: Iterable<Item>, window: DateRange): List<Entry> = emptyList()
}

object Reminders {
    fun late(dueAt: DateValue?, reminders: List<Instant>): List<Instant> = emptyList()

    fun moved(reminders: List<Instant>, from: DateValue, to: DateValue): List<Instant>? = null
}
