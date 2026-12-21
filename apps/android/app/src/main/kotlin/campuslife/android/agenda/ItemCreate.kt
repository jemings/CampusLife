package campuslife.android.agenda

import campuslife.wire.DISPLAY_ZONE
import campuslife.wire.DateValue
import campuslife.wire.EventFields
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.LocalDay
import campuslife.wire.LocalTimeRule
import campuslife.wire.Progress
import campuslife.wire.TaskFields
import campuslife.wire.occurrences
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * The Items the "할 일" tab makes (#117 decision 7), as values: a task or an event, one, or one for each day of a weekly
 * repeat as the Hub's repeat form makes them (times only, a rule on Seoul's clock, an until, at most [REPEAT_LIMIT],
 * no reminders and no link between them). [check] is the one check before the Outbox: what it lets through is what
 * the Hub takes, so no create waits there to be refused.
 */
object ItemCreate {
    /** The kinds made here: an assignment or an exam takes a course, which this screen does not choose. */
    val KINDS: List<ItemKind> = listOf(ItemKind.TASK, ItemKind.EVENT)

    /** The most Items one repeat makes: the Hub's REPEAT_LIMIT, one batch of Mutations (batch_request maxItems). */
    const val REPEAT_LIMIT = 200

    enum class Refusal {
        NO_TITLE,
        NOT_A_KIND,

        /** A date or a time that does not read as yyyy-MM-dd or HH:mm. */
        NOT_A_TIME,

        /** An event starts at a date, with a time or all day. */
        NO_START,
        ENDS_BEFORE_START,

        /** A moment or a date outside the years 0001–9999 the contract writes. */
        OUT_OF_YEARS,
        REMINDER_TWICE,

        /** A repeat makes Items that take their dates from it and no reminders, as on the Hub. */
        REMINDERS_ON_REPEAT,
        NO_WEEKDAY,
        NO_UNTIL,
        UNTIL_BEFORE_FROM,
        TOO_MANY,

        /** No day of the repeat falls between its dates. */
        NO_DAY,
    }

    /** The create form as typed: one Item from [date], [time] and [endTime], or a repeat from the rest when [repeat]. */
    data class Draft(
        val kind: ItemKind = ItemKind.TASK,
        val title: String = "",
        val repeat: Boolean = false,
        val date: String = "",
        val time: String = "",
        val endTime: String = "",
        val reminders: List<Instant> = emptyList(),
        val weekdays: Set<Int> = emptySet(),
        val start: String = "",
        val end: String = "",
        val from: String = "",
        val until: String = "",
    )

    sealed interface Checked {
        data class Ok(val items: List<ItemData>) : Checked

        data class Refused(val why: Refusal) : Checked
    }

    fun check(draft: Draft): Checked = TODO("#117 PR4: $draft")

    /** The days from [from] to [until], both included, that fall on [weekdays], counted as the Hub counts them. */
    fun daysOf(weekdays: List<Int>, from: LocalDate, until: LocalDate): Long = TODO("#117 PR4: $weekdays $from $until")

    /** A new task's progress is planned (decision 7); an event has none. */
    private fun fieldsOf(kind: ItemKind, reminders: List<Instant>?) = when (kind) {
        ItemKind.TASK -> TaskFields(Progress.PLANNED, reminders = reminders).toJson()
        else -> EventFields(reminders = reminders).toJson()
    }

    private fun date(text: String): LocalDate? = runCatching { LocalDate.parse(text.trim()) }.getOrNull()

    private fun time(text: String): LocalTime? = runCatching { LocalTime.parse(text.trim(), HH_MM) }.getOrNull()

    private fun moment(day: LocalDate, text: String): Instant? = time(text)?.let { day.atTime(it).atZone(SEOUL).toInstant() }

    private fun holds(at: Instant): Boolean = at.atOffset(ZoneOffset.UTC).year in YEARS

    private val YEARS = 1..9999
    private val SEOUL: ZoneId = ZoneId.of(DISPLAY_ZONE)
    private val HH_MM: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
}
