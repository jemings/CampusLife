package campuslife.android.agenda

import campuslife.android.data.isTooLong
import campuslife.wire.DISPLAY_ZONE
import campuslife.wire.DateValue
import campuslife.wire.DateValueSerializer
import campuslife.wire.InstantSerializer
import campuslife.wire.ItemKind
import campuslife.wire.LocalDay
import campuslife.wire.Progress
import campuslife.wire.Reminders
import campuslife.wire.wireJson
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/**
 * The edits the Item screen makes (#117 decisions 6, 9), as values. A reminders array is checked here once before it
 * is stored, so no Mutation the owner would refuse is made: each moment once (uniqueItems), each an instant the contract
 * writes. Where the reminders go with the due time, and which ring after it, is Wire's ([Reminders]), as the Hub's
 * Item form reads it; the screen binds.
 */
object ItemEdits {
    const val PROGRESS = "fields.progress"
    const val REMINDERS = "fields.reminders"
    const val DUE = "due_at"

    /** The kinds with a due time and reminders (DOMAIN-MODEL). */
    val DATED: Set<ItemKind> =
        setOf(ItemKind.TASK, ItemKind.ASSIGNMENT, ItemKind.EXAM, ItemKind.EVENT, ItemKind.OPPORTUNITY, ItemKind.ANNOUNCEMENT)

    /** Why an edit is not queued. */
    enum class Refusal {
        /** The date or time typed does not read as yyyy-MM-dd and HH:mm. */
        NOT_A_TIME,

        /** What is typed for the date or the time is longer than any text the app takes ([isTooLong]). */
        TOO_LONG,

        /** The reminder is one the Item has (each moment once). */
        ALREADY_THERE,

        /** An instant outside the years 0001–9999 the contract writes. */
        OUT_OF_YEARS,

        /** The due time is being typed: the Item's dates change in one form at a time, as the Hub's Item form is one. */
        DUE_OPEN,
    }

    /** A reminders array that may be queued, or why it may not. */
    sealed interface Checked {
        data class Ok(val reminders: List<Instant>) : Checked

        data class Refused(val why: Refusal) : Checked
    }

    /** What a move of the due time writes, and what it warns of. */
    data class DueMove(
        val to: DateValue,
        /** The reminders moved with the due time; null when they stay as they are. */
        val reminders: List<Instant>?,
        /** The reminders that ring after the due time once it is saved ([Reminders.late]). */
        val late: List<Instant>,
        /** The move was asked for but has no length, or a reminder would leave the years: they stay. */
        val notMoved: Boolean,
        /** Two reminders the move put at the same moment were kept as one. */
        val merged: Boolean,
        /** It goes from a moment to a day or back, which is what has no length. */
        val reshaped: Boolean = false,
    )

    /** What saving the due time typed does. */
    sealed interface DueChange {
        /** The date and time read as they were drawn: nothing is written, as the Hub's Item form writes no key left as drawn. */
        data object Unchanged : DueChange

        data class Refused(val why: Refusal) : DueChange

        data class Saves(val move: DueMove) : DueChange
    }

    /** The value [row] holds at [key], a column or `fields.<name>`; JSON null when it holds none. */
    fun valueOf(row: JsonObject, key: String): JsonElement =
        (if (key.startsWith("fields.")) (row["fields"] as? JsonObject)?.get(key.removePrefix("fields.")) else row[key]) ?: JsonNull

    /** A due_at JSON as it reads; null for none or one this build cannot read. */
    fun dateValue(json: JsonElement): DateValue? =
        if (json is JsonNull) null else runCatching { wireJson.decodeFromJsonElement(DateValueSerializer, json) }.getOrNull()

    /** The progress values [kind] takes, null for none: a task always has one, an assignment and an opportunity may not. */
    fun progressChoices(kind: ItemKind): List<Progress?> = when (kind) {
        ItemKind.TASK -> Progress.entries
        ItemKind.ASSIGNMENT, ItemKind.OPPORTUNITY -> Progress.entries + null
        else -> emptyList()
    }

    /** The reminders [fields] holds, in their own order; null when they do not read. */
    fun held(fields: JsonObject): List<Instant>? {
        val listed = fields["reminders"]
        if (listed == null || listed is JsonNull) return emptyList()
        return runCatching { wireJson.decodeFromJsonElement(ListSerializer(InstantSerializer), listed) }.getOrNull()
    }

    /** [date] (yyyy-MM-dd) at [time] (HH:mm) on Seoul's clock (D11); null when either does not read. */
    fun typedInstant(date: String, time: String): Instant? = runCatching {
        LocalDateTime.of(requireNotNull(Typed.date(date)), requireNotNull(Typed.time(time))).atZone(SEOUL).toInstant()
    }.getOrNull()

    /** Why [date] and [time], which do not read, are none. */
    fun noTime(date: String, time: String): Refusal = if (isTooLong(date) || isTooLong(time)) Refusal.TOO_LONG else Refusal.NOT_A_TIME

    /** The due time typed in the Item's own shape (decision 6): an all-day date in [tz], or a time on Seoul's clock. */
    fun typedDue(allDay: Boolean, tz: String, date: String, time: String): DateValue? =
        if (allDay) {
            Typed.date(date)?.let { DateValue.On(LocalDay(it, tz)) }
        } else {
            typedInstant(date, time)?.let(DateValue::At)
        }

    /** The date and time [due] is drawn as for typing: a time on Seoul's clock to the minute, or an all-day date alone. */
    fun dueText(due: DateValue?): Pair<String, String> = when (due) {
        is DateValue.At -> DATE.format(due.instant) to TIME.format(due.instant)
        is DateValue.On -> due.day.date.toString() to ""
        null -> "" to ""
    }

    /**
     * Saving [date] and [time] typed over [drawn], the Item's due time, in its own shape: as drawn, nothing (a due time
     * with seconds stays as it is); what does not read, or falls outside the years the contract writes, is refused before
     * the Outbox; anything else moves the due time, and with [move] its reminders [held] by Wire's rule. Reminders this
     * build cannot read ([held] null) stay, and [readable] are the ones the late warning reads. The typing began at [began],
     * which is what its own text says, to the seconds.
     */
    fun dueChange(
        drawn: DateValue?,
        allDay: Boolean,
        held: List<Instant>?,
        readable: List<Instant>,
        date: String,
        time: String,
        move: Boolean,
        began: DateValue? = drawn,
    ): DueChange {
        fun says(due: DateValue?) = dueText(due).let { (day, at) -> date.trim() == day && (allDay || time.trim() == at) }
        if (says(drawn)) return DueChange.Unchanged
        val tz = (drawn as? DateValue.On)?.day?.tz ?: DISPLAY_ZONE
        val to = began?.takeIf(::says) ?: typedDue(allDay, tz, date, time) ?: return DueChange.Refused(noTime(date, time))
        val written = when (to) {
            is DateValue.At -> DateValue.At(to.instant.truncatedTo(ChronoUnit.MILLIS)).takeIf { it.instant.atOffset(ZoneOffset.UTC).year in YEARS }
            is DateValue.On -> to.takeIf { it.day.date.year in YEARS }
        } ?: return DueChange.Refused(Refusal.OUT_OF_YEARS)
        val planned = dueMove(held.orEmpty(), drawn, written, move && held != null)
        return DueChange.Saves(if (held == null) planned.copy(late = Reminders.late(written, readable)) else planned)
    }

    /** [held] with [at] after them, in their own order. */
    fun added(held: List<Instant>, at: Instant): Checked = checked(held + at)

    /** [held] without [at], in their own order. */
    fun removed(held: List<Instant>, at: Instant): Checked = checked(held.filter { it != at })

    /** The one check before the Outbox: each moment once, as the contract writes it to the millisecond, within its years. */
    fun checked(reminders: List<Instant>): Checked {
        val written = reminders.map { it.truncatedTo(ChronoUnit.MILLIS) }
        return when {
            !written.all { it.atOffset(ZoneOffset.UTC).year in YEARS } -> Checked.Refused(Refusal.OUT_OF_YEARS)
            written.toSet().size != written.size -> Checked.Refused(Refusal.ALREADY_THERE)
            else -> Checked.Ok(written)
        }
    }

    /** The reminders as a patch writes them: the array, or none when there are none left. */
    fun json(reminders: List<Instant>): JsonElement =
        if (reminders.isEmpty()) JsonNull else JsonArray(reminders.map { wireJson.encodeToJsonElement(InstantSerializer, it) })

    fun json(due: DateValue): JsonElement = wireJson.encodeToJsonElement(DateValueSerializer, due)

    /**
     * A move of the due time from [from] to [to], as the Hub's Item form makes it: when [move] asks and there are
     * reminders [held], they move with it ([Reminders.moved]); the reminders that then ring after [to] are warned of.
     */
    fun dueMove(held: List<Instant>, from: DateValue?, to: DateValue, move: Boolean): DueMove {
        val moving = move && from != null && held.isNotEmpty()
        val moved = if (moving && from != null) Reminders.moved(held, from, to) else null
        return DueMove(
            to,
            moved,
            Reminders.late(to, moved ?: held),
            notMoved = moving && moved == null,
            merged = moved != null && moved.size < held.size,
            reshaped = (from is DateValue.On) != (to is DateValue.On),
        )
    }

    /** The reminders [fields] holds that this build reads, in their own order, an unreadable one left out. */
    fun readable(fields: JsonObject): List<Instant> = (fields["reminders"] as? JsonArray).orEmpty()
        .mapNotNull { runCatching { wireJson.decodeFromJsonElement(InstantSerializer, it) }.getOrNull() }

    /** The years an instant or a date the contract writes holds. */
    private val YEARS = 1..9999
    private val SEOUL: ZoneId = ZoneId.of(DISPLAY_ZONE)
    private val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(SEOUL)
    private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm").withZone(SEOUL)
}
