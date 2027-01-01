package campuslife.android.agenda

import campuslife.android.data.isTooLong
import campuslife.wire.AssignmentFields
import campuslife.wire.DISPLAY_ZONE
import campuslife.wire.DateValue
import campuslife.wire.EventFields
import campuslife.wire.ExamFields
import campuslife.wire.FlashcardFields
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
import kotlinx.serialization.json.JsonObject

/**
 * The Items the "할 일" tab makes (#117 decision 7, D55), as values: what has a time, one, or of a task or an event one for
 * each day of a weekly repeat as the Hub's repeat form makes them (times only, a rule on Seoul's clock, an until, at most
 * [REPEAT_LIMIT], no reminders and no link between them). [check] is the one check before the owner: what it lets through is
 * what the owner takes. [ItemChange] changes an Item on the same form.
 */
object ItemCreate {
    /** The kinds the form of "할 일" makes. */
    val KINDS: List<ItemKind> = listOf(ItemKind.TASK, ItemKind.ASSIGNMENT, ItemKind.EXAM, ItemKind.EVENT)

    /** Those of a course, which the contract has them name. */
    val OF_COURSE: Set<ItemKind> = setOf(ItemKind.ASSIGNMENT, ItemKind.EXAM)

    /** Those that may be of a course. */
    val TAKES_COURSE: Set<ItemKind> = OF_COURSE + ItemKind.FLASHCARD

    /** Those a repeat makes. */
    val REPEATED: Set<ItemKind> = setOf(ItemKind.TASK, ItemKind.EVENT)

    /** The most Items one repeat makes: the Hub's REPEAT_LIMIT, one batch of Mutations (batch_request maxItems). */
    const val REPEAT_LIMIT = 200

    enum class Refusal {
        NO_TITLE,
        TOO_LONG,

        /** An assignment or an exam with no course chosen. */
        NO_COURSE,
        NOT_A_KIND,

        /** A date or a time that does not read as yyyy-MM-dd or HH:mm. */
        NOT_A_TIME,

        /** An event or an exam starts at a date, with a time or all day. */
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

    /** A lecture a card is made for: it is about it. */
    data class OfLecture(val id: String, val title: String)

    /** A card not typed yet. */
    val CARD = Draft(kind = ItemKind.FLASHCARD)

    /** The dates a form asks for. */
    enum class Dates {
        /** The moment or the day it is due. */
        DUE,

        /** A start, and an end that may be left out. */
        SPAN,
        NONE,
        ;

        companion object {
            fun of(kind: ItemKind): Dates = when (kind) {
                ItemKind.TASK, ItemKind.ASSIGNMENT -> DUE
                ItemKind.EXAM, ItemKind.EVENT -> SPAN
                else -> NONE
            }
        }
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
        val body: String = "",
        /** The course of what may be of one ([TAKES_COURSE]), by its id. */
        val courseId: String? = null,
        val lecture: OfLecture? = null,
        /** What an Item being changed has; null for a new one, whose kind tells. */
        val dates: Dates? = null,
        /** Whether the reminders an Item being changed has move with its due time. */
        val moveReminders: Boolean = true,
    ) {
        val asks: Dates get() = dates ?: Dates.of(kind)

        /** All that is typed or pasted into it. */
        val texts: List<String> get() = listOf(title, body, date, time, endDate, endTime, start, end, from, until)

        /** Whether it makes an Item a day: of a kind that does, as the choice is hidden for another. */
        val repeats: Boolean get() = repeat && dates == null && kind in REPEATED
    }

    sealed interface Checked {
        data class Ok(val items: List<ItemData>) : Checked

        data class Refused(val why: Refusal) : Checked
    }

    fun check(draft: Draft): Checked {
        if (draft.kind !in KINDS && draft.kind != ItemKind.FLASHCARD) return Checked.Refused(Refusal.NOT_A_KIND)
        refusalOfWords(draft)?.let { return Checked.Refused(it) }
        val shown = shown(draft)
        return if (shown.repeat) repeat(shown) else single(shown)
    }

    /** Why no Item has the title, the body or the course typed, or a field says more than any text; null when one may. */
    fun refusalOfWords(draft: Draft): Refusal? = when {
        draft.title.isBlank() -> Refusal.NO_TITLE
        shown(draft.copy(title = draft.title.trim())).texts.any(::isTooLong) -> Refusal.TOO_LONG
        draft.kind in OF_COURSE && draft.courseId == null -> Refusal.NO_COURSE
        else -> null
    }

    /**
     * [draft] as the form shows it: what the chosen kind and repeat hide is kept for when they are chosen back, but it
     * neither goes out nor decides the save. What is due has no end, a repeat no single date, time or reminders, and a single
     * Item no weekdays or rule times.
     */
    fun shown(draft: Draft): Draft {
        val used = if (draft.repeats) {
            draft.copy(date = "", time = "", endDate = "", endTime = "", reminders = emptyList())
        } else {
            draft.copy(repeat = false, weekdays = emptySet(), start = "", end = "", from = "", until = "")
        }
        return when (used.asks) {
            Dates.SPAN -> used
            Dates.DUE -> used.copy(endDate = "", endTime = "")
            Dates.NONE -> used.copy(date = "", time = "", endDate = "", endTime = "", reminders = emptyList())
        }
    }

    private fun single(draft: Draft): Checked {
        val reminders = when (val checked = ItemEdits.checked(draft.reminders)) {
            is ItemEdits.Checked.Ok -> checked.reminders
            is ItemEdits.Checked.Refused -> return Checked.Refused(refusalOf(checked.why))
        }
        return when (val dates = datesOf(draft)) {
            is Dated.Refused -> Checked.Refused(dates.why)
            is Dated.At -> Checked.Ok(
                listOf(
                    itemOf(draft, reminders)
                        .copy(startsAt = dates.startsAt, dueAt = dates.dueAt, endsAt = dates.endsAt, allDay = if (dates.allDay) true else null),
                ),
            )
        }
    }

    /** What a form says of the reminders [ItemEdits] refuses. */
    fun refusalOf(why: ItemEdits.Refusal): Refusal = when (why) {
        ItemEdits.Refusal.NOT_A_TIME -> Refusal.NOT_A_TIME
        ItemEdits.Refusal.TOO_LONG -> Refusal.TOO_LONG
        ItemEdits.Refusal.ALREADY_THERE -> Refusal.REMINDER_TWICE
        ItemEdits.Refusal.OUT_OF_YEARS -> Refusal.OUT_OF_YEARS
        ItemEdits.Refusal.DUE_OPEN -> error("a form has no due time open beside it")
    }

    /** The dates of one Item, or why what is typed is none. */
    sealed interface Dated {
        data class At(val startsAt: DateValue? = null, val dueAt: DateValue? = null, val endsAt: DateValue? = null, val allDay: Boolean = false) : Dated

        data class Refused(val why: Refusal) : Dated
    }

    /** The dates typed in [draft], as [shown] leaves it: an event or an exam has a day, and what is due may have none. */
    fun datesOf(draft: Draft): Dated {
        if (draft.asks == Dates.NONE) return Dated.At()
        val isDue = draft.asks == Dates.DUE
        if (draft.date.isBlank()) {
            if (!isDue) return Dated.Refused(Refusal.NO_START)
            return if (draft.time.isBlank()) Dated.At() else Dated.Refused(Refusal.NOT_A_TIME)
        }
        val day = date(draft.date) ?: return Dated.Refused(Refusal.NOT_A_TIME)
        if (day.year !in YEARS) return Dated.Refused(Refusal.OUT_OF_YEARS)
        val lastDay = if (draft.endDate.isBlank()) null else date(draft.endDate) ?: return Dated.Refused(Refusal.NOT_A_TIME)
        if (lastDay != null && lastDay.year !in YEARS) return Dated.Refused(Refusal.OUT_OF_YEARS)
        if (draft.time.isBlank()) {
            if (draft.endTime.isNotBlank()) return Dated.Refused(Refusal.NOT_A_TIME)
            val allDay = DateValue.On(LocalDay(day, DISPLAY_ZONE))
            if (isDue) return Dated.At(dueAt = allDay, allDay = true)
            // Whole days, the last one included; it may be the first (item.json x-range-order is not strict).
            if (lastDay != null && lastDay.isBefore(day)) return Dated.Refused(Refusal.ENDS_BEFORE_START)
            return Dated.At(startsAt = allDay, endsAt = lastDay?.let { DateValue.On(LocalDay(it, DISPLAY_ZONE)) }, allDay = true)
        }
        val at = moment(day, draft.time) ?: return Dated.Refused(Refusal.NOT_A_TIME)
        if (!holds(at)) return Dated.Refused(Refusal.OUT_OF_YEARS)
        if (isDue) return Dated.At(dueAt = DateValue.At(at))
        // The end is a moment of its own, as the Hub form's ends_at: on its own day, or the start's when none is typed.
        if (draft.endTime.isBlank() && lastDay != null) return Dated.Refused(Refusal.NOT_A_TIME)
        val ends = if (draft.endTime.isBlank()) null else moment(lastDay ?: day, draft.endTime) ?: return Dated.Refused(Refusal.NOT_A_TIME)
        if (ends != null && !holds(ends)) return Dated.Refused(Refusal.OUT_OF_YEARS)
        // An end at the start is taken, one before it is not (item.json x-range-order, not strict).
        if (ends != null && ends.isBefore(at)) return Dated.Refused(Refusal.ENDS_BEFORE_START)
        return Dated.At(startsAt = DateValue.At(at), endsAt = ends?.let(DateValue::At))
    }

    /** One Item for each day of the rule, as the Hub's repeat form: the days counted first, so a long rule is not walked. */
    private fun repeat(draft: Draft): Checked {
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
        val item = itemOf(draft, reminders = emptyList())
        return Checked.Ok(found.map { item.copy(startsAt = DateValue.At(it.start), endsAt = DateValue.At(it.end)) })
    }

    /** The days from [from] to [until], both included, that fall on [weekdays], counted as the Hub counts them. */
    fun daysOf(weekdays: List<Int>, from: LocalDate, until: LocalDate): Long {
        val length = until.toEpochDay() - from.toEpochDay() + 1
        val weeks = length / 7
        val rest = (0 until length % 7).count { from.plusDays(it).dayOfWeek.value in weekdays }
        return weeks * weekdays.toSet().size + rest
    }

    private fun itemOf(draft: Draft, reminders: List<Instant>): ItemData =
        ItemData(draft.kind, draft.title.trim(), draft.body.ifBlank { null }, fields = fieldsOf(draft, reminders.ifEmpty { null }))

    /** A new task's progress is planned (decision 7); an assignment has none until the user tracks it, and the others take none. */
    private fun fieldsOf(draft: Draft, reminders: List<Instant>?): JsonObject = when (draft.kind) {
        ItemKind.TASK -> TaskFields(Progress.PLANNED, reminders = reminders).toJson()
        ItemKind.ASSIGNMENT -> AssignmentFields(checkNotNull(draft.courseId), reminders = reminders).toJson()
        ItemKind.EXAM -> ExamFields(checkNotNull(draft.courseId), reminders = reminders).toJson()
        ItemKind.FLASHCARD -> FlashcardFields(draft.courseId).toJson()
        else -> EventFields(reminders = reminders).toJson()
    }

    private fun date(text: String): LocalDate? = Typed.date(text)

    private fun time(text: String): LocalTime? = Typed.time(text)

    private fun moment(day: LocalDate, text: String): Instant? = time(text)?.let { day.atTime(it).atZone(SEOUL).toInstant() }

    private fun holds(at: Instant): Boolean = at.atOffset(ZoneOffset.UTC).year in YEARS

    private val YEARS = 1..9999
    private val SEOUL: ZoneId = ZoneId.of(DISPLAY_ZONE)
}
