package campuslife.android.agenda

import campuslife.android.agenda.ItemCreate.Dates
import campuslife.android.agenda.ItemCreate.Draft
import campuslife.android.agenda.ItemCreate.Refusal
import campuslife.android.data.UserData
import campuslife.wire.DateValue
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * An Item changed on the form that makes one (D55), as values: [draftOf] is the form as the Item stands, and [check] the keys
 * typed otherwise, each with its new value. A date left as it is drawn is not written, so one with seconds keeps them. Of a
 * kind the form does not make, the title and the body are changed.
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
            reminders = if (typed.reminders == drawn.reminders) now.reminders else typed.reminders,
            date = dates.date,
            time = dates.time,
            endDate = dates.endDate,
            endTime = dates.endTime,
        )
    }

    /** Whether the form changes the reminders: those of an Item it asks the dates of, when this build reads them all. */
    fun takesReminders(view: UserData.ItemView): Boolean = Dates.of(view.kind) != Dates.NONE && ItemEdits.held(fieldsOf(view)) != null

    fun check(view: UserData.ItemView, typed: Draft): Checked {
        val drawn = draftOf(view)
        ItemCreate.refusalOfWords(typed)?.let { return Checked.Refused(it) }
        val values = LinkedHashMap<String, JsonElement>()
        if (typed.title.trim() != drawn.title) values["title"] = JsonPrimitive(typed.title.trim())
        if (typed.body != drawn.body) values["body"] = if (typed.body.isBlank()) JsonNull else JsonPrimitive(typed.body)
        if (typed.courseId != drawn.courseId) values[COURSE] = JsonPrimitive(typed.courseId)
        if (typed.moments() != drawn.moments()) {
            when (val dates = ItemCreate.datesOf(typed)) {
                is ItemCreate.Dated.Refused -> return Checked.Refused(dates.why)
                is ItemCreate.Dated.At -> values += datesWritten(view, dates, keepsStart = typed.beginning() == drawn.beginning())
            }
        }
        if (typed.reminders != drawn.reminders && takesReminders(view)) {
            when (val reminders = ItemEdits.checked(typed.reminders)) {
                is ItemEdits.Checked.Refused -> return Checked.Refused(ItemCreate.refusalOf(reminders.why))
                is ItemEdits.Checked.Ok -> values[ItemEdits.REMINDERS] = ItemEdits.json(reminders.reminders)
            }
        }
        return Checked.Ok(values)
    }

    /** The date columns of [dates] that [view] has otherwise. */
    private fun datesWritten(view: UserData.ItemView, dates: ItemCreate.Dated.At, keepsStart: Boolean): Map<String, JsonElement> {
        fun now(key: String) = ItemEdits.valueOf(view.row, key)
        val written = mapOf(
            STARTS to if (keepsStart) now(STARTS) else jsonOf(dates.startsAt),
            ItemEdits.DUE to if (keepsStart) now(ItemEdits.DUE) else jsonOf(dates.dueAt),
            ENDS to jsonOf(dates.endsAt),
            // Absent and false are one: the dates are moments.
            ALL_DAY to if (dates.allDay) JsonPrimitive(true) else now(ALL_DAY).takeIf { it != JsonPrimitive(true) } ?: JsonNull,
        )
        return written.filter { (key, value) -> now(key) != value }
    }

    private fun jsonOf(date: DateValue?): JsonElement = date?.let(ItemEdits::json) ?: JsonNull

    private fun Draft.beginning() = listOf(date, time).map(String::trim)

    private fun Draft.moments() = beginning() + listOf(endDate, endTime).map(String::trim)

    private fun fieldsOf(view: UserData.ItemView): JsonObject = view.row["fields"]?.jsonObject ?: JsonObject(emptyMap())

    private fun textOf(json: JsonElement?): String? = (json as? JsonPrimitive)?.takeIf { it.isString }?.content

    private const val STARTS = "starts_at"
    private const val ENDS = "ends_at"
    private const val ALL_DAY = "all_day"
    private const val COURSE = "fields.course_id"
}
