package campuslife.wire

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import kotlinx.serialization.json.JsonObject

/** The IANA zone the agenda places dates in and every screen shows instants in (D11); the Hub keeps them in UTC. */
const val DISPLAY_ZONE = "Asia/Seoul"

private val displayZone: ZoneId = ZoneId.of(DISPLAY_ZONE)

/** Local dates from [first] to [last], both included. */
data class DateRange(val first: LocalDate, val last: LocalDate) {
    init {
        require(first <= last) { "a date range from $first cannot end on $last" }
    }

    /** Whether the two share a day. */
    fun meets(other: DateRange): Boolean = first <= other.last && other.first <= last
}

/**
 * The agenda (#10 decision 11, #117 decision 2): on which local dates of [DISPLAY_ZONE] each date of an Item falls, as
 * the Hub's agenda.entries places them. An instant falls on its day there, so 15:00:00.000Z is the next day; a local_date
 * on its own date whatever its zone; a time that ends at 00:00 there after it starts ends on the day before. A course's
 * classes are not entries here: its timetable expands with [occurrences]. The contract's agenda vectors hold the rule.
 */
object Agenda {
    /** What an entry's date is to its Item. */
    enum class Role(val wire: String) {
        /** It is due: due_at. */
        DUE("due"),

        /** It takes place: starts_at, to ends_at when it has one. */
        HAPPENS("happens"),

        /** Applications open: an opportunity's starts_at. */
        OPENS("opens"),

        /** A lecture_session's date. */
        SESSION("session"),
    }

    /** One date of an Item on the agenda, and the local dates it falls on. */
    data class Entry(val item: Item, val role: Role, val start: DateValue, val end: DateValue?, val allDay: Boolean) {
        val days: DateRange = DateRange(dayOf(start), if (end == null) dayOf(start) else lastDayOf(start, end))
    }

    /** The progress of a done Item, which the Hub's planner leaves out of what is coming (D35). */
    val DONE: Set<Progress> = setOf(Progress.COMPLETED, Progress.CANCELLED)

    /**
     * The progress an Item's [fields] hold; null when they hold none, or one this build does not know, which is not
     * done.
     */
    fun progressOf(fields: JsonObject?): Progress? =
        fields?.get(PROGRESS)?.let { runCatching { wireJson.decodeFromJsonElement(Progress.serializer(), it) }.getOrNull() }

    /** Whether an Item's [fields] say it is done (#117 decision 1): its reminders ring on no device, and are kept. */
    fun isDone(fields: JsonObject?): Boolean = progressOf(fields) in DONE

    private const val PROGRESS = "progress"

    /** The role of a starts_at that does not take place, by kind; any other kind's starts_at HAPPENS. */
    private val STARTS: Map<ItemKind, Role> = mapOf(ItemKind.OPPORTUNITY to Role.OPENS)

    private val ORDER: Comparator<Entry> =
        compareBy<Entry>({ it.days.first }, { !it.allDay }, { it.start.text() }, { it.role.wire }, { it.item.id })

    /** Every entry of an Item out of the trash that falls on a day of [window]: by its first day, all-day ones first, then by start. */
    fun entries(items: Iterable<Item>, window: DateRange): List<Entry> =
        items.filter { it.deletedAt == null }.flatMap(::own).filter { window.meets(it.days) }.sortedWith(ORDER)

    private fun own(item: Item): List<Entry> {
        val allDay = item.allDay == true
        val session = (item.takeIf { it.kind == ItemKind.LECTURE_SESSION }?.typedFields() as? LectureSessionFields)?.date
        return listOfNotNull(
            item.startsAt?.let { Entry(item, STARTS[item.kind] ?: Role.HAPPENS, it, item.endsAt, allDay) },
            item.dueAt?.let { Entry(item, Role.DUE, it, null, allDay) },
            session?.let { Entry(item, Role.SESSION, DateValue.On(it), null, true) },
        )
    }

    private fun dayOf(moment: DateValue): LocalDate = when (moment) {
        is DateValue.At -> moment.instant.atZone(displayZone).toLocalDate()
        is DateValue.On -> moment.day.date
    }

    /** The day [end] falls on, or the day before when it is a time after [start] at 00:00 in [DISPLAY_ZONE]. */
    private fun lastDayOf(start: DateValue, end: DateValue): LocalDate {
        val last = dayOf(end)
        if (start !is DateValue.At || end !is DateValue.At || end.instant <= start.instant) return last
        return if (end.instant.atZone(displayZone).toLocalTime() == LocalTime.MIDNIGHT) last.minusDays(1) else last
    }

    private fun DateValue.text(): String = when (this) {
        is DateValue.At -> InstantSerializer.text(instant)
        is DateValue.On -> CalendarDateSerializer.text(day.date)
    }
}

/**
 * An Item's reminders beside its due time, as the Hub's Item form reads them (#10 decision 1, D35); the contract's
 * reminder vectors hold the rule. Both keep the reminders in their own order: a patch's `from` is the array as cached.
 */
object Reminders {
    /** The [reminders] after [dueAt]: after the instant, or for an all-day due date from 00:00 of the next day in [DISPLAY_ZONE]. */
    fun late(dueAt: DateValue?, reminders: List<Instant>): List<Instant> = when (dueAt) {
        null -> emptyList()
        is DateValue.At -> reminders.filter { it > dueAt.instant }
        is DateValue.On -> dueAt.day.date.plusDays(1).atStartOfDay(displayZone).toInstant().let { bound -> reminders.filter { it >= bound } }
    }

    /**
     * [reminders] moved by as much as the due time moves from [from] to [to]: an instant by its length, an all-day date by
     * its days on [DISPLAY_ZONE]'s wall clock, where two the wall clock makes one are kept once where the first was. None
     * when there are none to move, when a move from one shape to the other has no length, or when a reminder would leave
     * the years an instant holds.
     */
    fun moved(reminders: List<Instant>, from: DateValue, to: DateValue): List<Instant>? {
        if (reminders.isEmpty()) return null
        val moved = when {
            from is DateValue.At && to is DateValue.At ->
                Duration.between(from.instant, to.instant).let { length -> reminders.map { it + length } }
            from is DateValue.On && to is DateValue.On ->
                ChronoUnit.DAYS.between(from.day.date, to.day.date).let { days -> reminders.map { it.daysLater(days) }.distinct() }
            else -> return null
        }
        return moved.takeIf { it.all(::holdsInstant) }
    }

    /** As many days later on [DISPLAY_ZONE]'s wall clock; a wall time it skips is read later by the length of the gap. */
    private fun Instant.daysLater(days: Long): Instant =
        ZonedDateTime.ofLocal(atZone(displayZone).toLocalDateTime().plusDays(days), displayZone, null).toInstant()
}
