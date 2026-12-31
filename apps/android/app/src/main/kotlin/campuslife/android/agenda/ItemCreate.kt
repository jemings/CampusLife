package campuslife.android.agenda

import campuslife.android.data.isTooLong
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

/**
 * The Items the "할 일" tab makes (#117 decision 7), as values: a task or an event, one, or one for each day of a weekly
 * repeat as the Hub's repeat form makes them (times only, a rule on Seoul's clock, an until, at most [REPEAT_LIMIT],
 * no reminders and no link between them). [check] is the one check before the owner: what it lets through is what the
 * owner takes.
 */
object ItemCreate {
    /** The kinds made here: an assignment or an exam takes a course, which this screen does not choose. */
    val KINDS: List<ItemKind> = listOf(ItemKind.TASK, ItemKind.EVENT)

    /** The most Items one repeat makes: the Hub's REPEAT_LIMIT, one batch of Mutations (batch_request maxItems). */
    const val REPEAT_LIMIT = 200

    enum class Refusal {
        NO_TITLE,
        TITLE_TOO_LONG,
        NOT_A_KIND,

        /** A date or a time that does not read as yyyy-MM-dd or HH:mm. */
        NOT_A_TIME,

        /** An event starts at a date, with a time or all day. */
        NO_START,
        ENDS_BEFORE_START,

        /** A moment or a date outside the years 0001–9999 the contract writes. */
        OUT_OF_YEARS,
        REMINDER_TWICE,

        /** A reminder added while the form repeats: a repeat makes Items with no reminders, as on the Hub ([shown]). */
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
        /** An event's last day; blank for the day it starts. */
        val endDate: String = "",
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

    fun check(draft: Draft): Checked {
        if (draft.kind !in KINDS) return Checked.Refused(Refusal.NOT_A_KIND)
        val title = draft.title.trim()
        if (title.isEmpty()) return Checked.Refused(Refusal.NO_TITLE)
        if (isTooLong(title)) return Checked.Refused(Refusal.TITLE_TOO_LONG)
        val shown = shown(draft)
        return if (shown.repeat) repeat(shown, title) else single(shown, title)
    }

    /**
     * [draft] as the form shows it: what the chosen kind and repeat hide is kept for when they are chosen back, but it
     * neither goes out nor decides the save. A task has no end, a repeat no single date, time or reminders, a single
     * Item no weekdays or rule times.
     */
    fun shown(draft: Draft): Draft {
        val used = if (draft.repeat) {
            draft.copy(date = "", time = "", endDate = "", endTime = "", reminders = emptyList())
        } else {
            draft.copy(weekdays = emptySet(), start = "", end = "", from = "", until = "")
        }
        return if (used.kind == ItemKind.TASK) used.copy(endDate = "", endTime = "") else used
    }

    private fun single(draft: Draft, title: String): Checked {
        val reminders = when (val checked = ItemEdits.checked(draft.reminders)) {
            is ItemEdits.Checked.Ok -> checked.reminders
            is ItemEdits.Checked.Refused -> return Checked.Refused(
                if (checked.why == ItemEdits.Refusal.ALREADY_THERE) Refusal.REMINDER_TWICE else Refusal.OUT_OF_YEARS,
            )
        }.takeIf { it.isNotEmpty() }
        val fields = fieldsOf(draft.kind, reminders)
        if (draft.date.isBlank()) {
            // A task may have no date; it shows under "날짜 없음".
            if (draft.kind == ItemKind.EVENT) return Checked.Refused(Refusal.NO_START)
            if (draft.time.isNotBlank() || draft.endTime.isNotBlank()) return Checked.Refused(Refusal.NOT_A_TIME)
            return Checked.Ok(listOf(ItemData(kind = draft.kind, title = title, fields = fields)))
        }
        val day = date(draft.date) ?: return Checked.Refused(Refusal.NOT_A_TIME)
        if (day.year !in YEARS) return Checked.Refused(Refusal.OUT_OF_YEARS)
        val lastDay = if (draft.endDate.isBlank()) null else date(draft.endDate) ?: return Checked.Refused(Refusal.NOT_A_TIME)
        if (lastDay != null && lastDay.year !in YEARS) return Checked.Refused(Refusal.OUT_OF_YEARS)
        if (draft.time.isBlank()) {
            if (draft.endTime.isNotBlank()) return Checked.Refused(Refusal.NOT_A_TIME)
            val allDay = DateValue.On(LocalDay(day, DISPLAY_ZONE))
            if (draft.kind == ItemKind.TASK) {
                return Checked.Ok(listOf(ItemData(kind = draft.kind, title = title, dueAt = allDay, allDay = true, fields = fields)))
            }
            // Whole days, the last one included; it may be the first (item.json x-range-order is not strict).
            if (lastDay != null && lastDay.isBefore(day)) return Checked.Refused(Refusal.ENDS_BEFORE_START)
            val ends = lastDay?.let { DateValue.On(LocalDay(it, DISPLAY_ZONE)) }
            return Checked.Ok(listOf(ItemData(kind = draft.kind, title = title, startsAt = allDay, endsAt = ends, allDay = true, fields = fields)))
        }
        val at = moment(day, draft.time) ?: return Checked.Refused(Refusal.NOT_A_TIME)
        if (!holds(at)) return Checked.Refused(Refusal.OUT_OF_YEARS)
        if (draft.kind == ItemKind.TASK) {
            if (draft.endTime.isNotBlank()) return Checked.Refused(Refusal.NOT_A_TIME)
            return Checked.Ok(listOf(ItemData(kind = draft.kind, title = title, dueAt = DateValue.At(at), fields = fields)))
        }
        // The end is a moment of its own, as the Hub form's ends_at: on its own day, or the start's when none is typed.
        if (draft.endTime.isBlank() && lastDay != null) return Checked.Refused(Refusal.NOT_A_TIME)
        val ends = if (draft.endTime.isBlank()) null else moment(lastDay ?: day, draft.endTime) ?: return Checked.Refused(Refusal.NOT_A_TIME)
        if (ends != null && !holds(ends)) return Checked.Refused(Refusal.OUT_OF_YEARS)
        // An end at the start is taken, one before it is not (item.json x-range-order, not strict).
        if (ends != null && ends.isBefore(at)) return Checked.Refused(Refusal.ENDS_BEFORE_START)
        return Checked.Ok(listOf(ItemData(kind = draft.kind, title = title, startsAt = DateValue.At(at), endsAt = ends?.let(DateValue::At), fields = fields)))
    }

    /** One Item for each day of the rule, as the Hub's repeat form: the days counted first, so a long rule is not walked. */
    private fun repeat(draft: Draft, title: String): Checked {
        if (draft.weekdays.isEmpty() || !draft.weekdays.all { it in 1..7 }) return Checked.Refused(Refusal.NO_WEEKDAY)
        val start = time(draft.start) ?: return Checked.Refused(Refusal.NOT_A_TIME)
        val end = time(draft.end) ?: return Checked.Refused(Refusal.NOT_A_TIME)
        if (!end.isAfter(start)) return Checked.Refused(Refusal.ENDS_BEFORE_START)
        val from = date(draft.from) ?: return Checked.Refused(Refusal.NOT_A_TIME)
        if (draft.until.isBlank()) return Checked.Refused(Refusal.NO_UNTIL)
        val until = date(draft.until) ?: return Checked.Refused(Refusal.NOT_A_TIME)
        if (from.year !in YEARS || until.year !in YEARS) return Checked.Refused(Refusal.OUT_OF_YEARS)
        if (until.isBefore(from)) return Checked.Refused(Refusal.UNTIL_BEFORE_FROM)
        val weekdays = draft.weekdays.sorted()
        if (daysOf(weekdays, from, until) > REPEAT_LIMIT) return Checked.Refused(Refusal.TOO_MANY)
        val rule = LocalTimeRule(weekdays, start, end, DISPLAY_ZONE, from, until)
        val found = rule.occurrences()
        if (found.isEmpty()) return Checked.Refused(Refusal.NO_DAY)
        val fields = fieldsOf(draft.kind, null)
        return Checked.Ok(
            found.map { ItemData(kind = draft.kind, title = title, startsAt = DateValue.At(it.start), endsAt = DateValue.At(it.end), fields = fields) },
        )
    }

    /** The days from [from] to [until], both included, that fall on [weekdays], counted as the Hub counts them. */
    fun daysOf(weekdays: List<Int>, from: LocalDate, until: LocalDate): Long {
        val length = until.toEpochDay() - from.toEpochDay() + 1
        val weeks = length / 7
        val rest = (0 until length % 7).count { from.plusDays(it).dayOfWeek.value in weekdays }
        return weeks * weekdays.toSet().size + rest
    }

    /** A new task's progress is planned (decision 7); an event has none. */
    private fun fieldsOf(kind: ItemKind, reminders: List<Instant>?) = when (kind) {
        ItemKind.TASK -> TaskFields(Progress.PLANNED, reminders = reminders).toJson()
        else -> EventFields(reminders = reminders).toJson()
    }

    private fun date(text: String): LocalDate? = Typed.date(text)

    private fun time(text: String): LocalTime? = Typed.time(text)

    private fun moment(day: LocalDate, text: String): Instant? = time(text)?.let { day.atTime(it).atZone(SEOUL).toInstant() }

    private fun holds(at: Instant): Boolean = at.atOffset(ZoneOffset.UTC).year in YEARS

    private val YEARS = 1..9999
    private val SEOUL: ZoneId = ZoneId.of(DISPLAY_ZONE)
}
