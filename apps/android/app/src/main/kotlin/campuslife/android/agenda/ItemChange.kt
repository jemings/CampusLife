package campuslife.android.agenda

import campuslife.android.agenda.ItemCreate.Dates
import campuslife.android.agenda.ItemCreate.Draft
import campuslife.android.agenda.ItemCreate.Refusal
import campuslife.android.data.UserData
import campuslife.wire.DateValue
import campuslife.wire.LocalDay
import campuslife.wire.Reminders
import java.time.Instant
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * An Item changed on the form that makes one (D55), as values: [draftOf] is the form as the Item stands, and [check] the keys
 * typed otherwise, each with its new value. What the form does not ask, as the seconds of a time or the zone of a day, is as it
 * was. Of a kind the form does not make, the title and the body are changed.
 */
object ItemChange {
    sealed interface Checked {
        /** By key, a column or `fields.<name>`; JsonNull removes it. */
        data class Ok(val values: Map<String, JsonElement>) : Checked

        data class Refused(val why: Refusal) : Checked
    }

    fun draftOf(view: UserData.ItemView): Draft {
        val (starts, due, ends) = listOf(STARTS, ItemEdits.DUE, ENDS).map { ItemEdits.dateValue(ItemEdits.valueOf(view.row, it)) }
        val dates = when {
            due != null && (starts != null || Dates.of(view.kind) == Dates.SPAN) -> Dates.NONE
            starts != null && Dates.of(view.kind) != Dates.NONE -> Dates.SPAN
            else -> Dates.of(view.kind)
        }
        val (date, time) = ItemEdits.dueText(if (dates == Dates.SPAN) starts else due.takeIf { dates == Dates.DUE })
        val (endDate, endTime) = ItemEdits.dueText(ends.takeIf { dates == Dates.SPAN })
        return Draft(
            kind = view.kind,
            title = view.title,
            date = date,
            time = time,
            endDate = if (endDate == date && ends is DateValue.At) "" else endDate,
            endTime = endTime,
            reminders = if (takesReminders(view)) ItemEdits.held(fieldsOf(view)).orEmpty() else emptyList(),
            body = textOf(view.row["body"]).orEmpty(),
            courseId = textOf(fieldsOf(view)["course_id"]).takeIf { view.kind in ItemCreate.TAKES_COURSE },
            dates = dates,
        )
    }

    /** What was [typed] over an Item [drawn] before, over the same Item as it is [now]. */
    fun retyped(typed: Draft, drawn: Draft, now: Draft): Draft {
        val dates = if (typed.moments() == drawn.moments() || typed.dates != now.dates) now else typed
        return now.copy(
            title = if (typed.title == drawn.title) now.title else typed.title,
            body = if (typed.body == drawn.body) now.body else typed.body,
            courseId = if (typed.courseId == drawn.courseId) now.courseId else typed.courseId,
            reminders = (now.reminders - (drawn.reminders - typed.reminders.toSet()).toSet() + (typed.reminders - drawn.reminders.toSet())).distinct(),
            moveReminders = typed.moveReminders,
            date = dates.date,
            time = dates.time,
            endDate = dates.endDate,
            endTime = dates.endTime,
        )
    }

    /** Whether the form changes the reminders: those of an Item it asks the dates of, when this build reads them all. */
    fun takesReminders(view: UserData.ItemView): Boolean = Dates.of(view.kind) != Dates.NONE && ItemEdits.held(fieldsOf(view)) != null

    /**
     * What the time typed does to the reminders [view] has: its due time as on its own screen ([ItemEdits.dueMove]), and the start
     * of what begins in the same way. Null while none is typed for them to go to. One typed on the form stays where it was put.
     */
    fun dueMove(view: UserData.ItemView, typed: Draft): ItemEdits.DueMove? {
        val drawn = draftOf(view)
        if (typed.moments() == drawn.moments()) return null
        val dates = ItemCreate.datesOf(typed) as? ItemCreate.Dated.At ?: return null
        val to = dates.startsAt ?: dates.dueAt ?: return null
        val from = ItemEdits.dateValue(ItemEdits.valueOf(view.row, if (dates.startsAt != null) STARTS else ItemEdits.DUE))
        // The end alone was moved.
        if (ItemEdits.dueText(to) == ItemEdits.dueText(from)) return null
        val (held, added) = typed.reminders.partition { it in drawn.reminders }
        val move = ItemEdits.dueMove(held, from, to, typed.moveReminders)
        val ringing = if (takesReminders(view)) (move.reminders ?: held) + added else ItemEdits.readable(fieldsOf(view))
        return move.copy(late = Reminders.late(to, ringing.distinct()))
    }

    /** Whether [view] has a due time or a start the form asks, and reminders left on the form that may move with it. */
    fun movesReminders(view: UserData.ItemView, typed: Draft): Boolean =
        draftOf(view).run { date.isNotEmpty() && typed.reminders.any { it in reminders } }

    /** The reminders as they are once [typed] is saved. */
    private fun remindersOf(view: UserData.ItemView, typed: Draft): List<Instant> {
        val moved = dueMove(view, typed)?.reminders ?: return typed.reminders
        return (moved + (typed.reminders - draftOf(view).reminders.toSet())).distinct()
    }

    fun check(view: UserData.ItemView, typed: Draft): Checked {
        val drawn = draftOf(view)
        ItemCreate.refusalOfWords(typed)?.let { return Checked.Refused(it) }
        val values = LinkedHashMap<String, JsonElement>()
        if (typed.title.trim() != drawn.title.trim()) values["title"] = JsonPrimitive(typed.title.trim())
        if (typed.body != drawn.body) values["body"] = if (typed.body.isBlank()) JsonNull else JsonPrimitive(typed.body)
        if (typed.courseId != drawn.courseId) values[COURSE] = JsonPrimitive(typed.courseId)
        if (typed.moments() != drawn.moments()) {
            when (val dates = ItemCreate.datesOf(typed)) {
                is ItemCreate.Dated.Refused -> return Checked.Refused(dates.why)
                is ItemCreate.Dated.At -> values += datesWritten(view, dates) ?: return Checked.Refused(Refusal.ENDS_BEFORE_START)
            }
        }
        val reminded = remindersOf(view, typed)
        if (reminded != drawn.reminders && takesReminders(view)) {
            when (val reminders = ItemEdits.checked(reminded)) {
                is ItemEdits.Checked.Refused -> return Checked.Refused(ItemCreate.refusalOf(reminders.why))
                is ItemEdits.Checked.Ok -> values[ItemEdits.REMINDERS] = ItemEdits.json(reminders.reminders)
            }
        }
        return Checked.Ok(values)
    }

    /**
     * The date columns of [dates] that [view] has otherwise; null when its end, to the seconds the form does not show, is before
     * its start. A day is of the zone the day before it was of.
     */
    private fun datesWritten(view: UserData.ItemView, dates: ItemCreate.Dated.At): Map<String, JsonElement>? {
        fun now(key: String) = ItemEdits.valueOf(view.row, key)
        val typed = mapOf(STARTS to dates.startsAt, ItemEdits.DUE to dates.dueAt, ENDS to dates.endsAt)
        val before = typed.keys.associateWith { ItemEdits.dateValue(now(it)) }
        val zone = before.values.firstNotNullOfOrNull { (it as? DateValue.On)?.day?.tz }
        val after = typed.mapValues { (key, date) ->
            when {
                ItemEdits.dueText(date) == ItemEdits.dueText(before[key]) -> before[key]
                date is DateValue.On -> DateValue.On(LocalDay(date.day.date, zone ?: date.day.tz))
                else -> date
            }
        }
        val (starts, ends) = listOf(STARTS, ENDS).map { (after[it] as? DateValue.At)?.instant }
        if (starts != null && ends != null && ends < starts) return null
        val written = after.mapValues { (key, date) -> if (date == before[key]) now(key) else date?.let(ItemEdits::json) ?: JsonNull } +
            // Absent and false are one: the dates are moments.
            (ALL_DAY to if (dates.allDay) JsonPrimitive(true) else now(ALL_DAY).takeIf { it != JsonPrimitive(true) } ?: JsonNull)
        return written.filter { (key, value) -> now(key) != value }
    }

    private fun Draft.moments() = listOf(date, time, endDate, endTime).map(String::trim)

    private fun fieldsOf(view: UserData.ItemView): JsonObject = view.row["fields"]?.jsonObject ?: JsonObject(emptyMap())

    private fun textOf(json: JsonElement?): String? = (json as? JsonPrimitive)?.takeIf { it.isString }?.content

    private const val STARTS = "starts_at"
    private const val ENDS = "ends_at"
    private const val ALL_DAY = "all_day"
    private const val COURSE = "fields.course_id"
}
