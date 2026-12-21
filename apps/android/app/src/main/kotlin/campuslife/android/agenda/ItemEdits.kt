package campuslife.android.agenda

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
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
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
 * The edits the Item screen makes (#117 decisions 6, 9), as values. A reminders array is checked here once before the
 * Outbox, so no Mutation the Hub would refuse is queued: each moment once (uniqueItems), each an instant the contract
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

        /** The reminder is one the Item has (each moment once). */
        ALREADY_THERE,

        /** An instant outside the years 0001–9999 the contract writes. */
        OUT_OF_YEARS,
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
    )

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
        LocalDateTime.of(LocalDate.parse(date.trim()), LocalTime.parse(time.trim(), HH_MM)).atZone(SEOUL).toInstant()
    }.getOrNull()

    /** The due time typed in the Item's own shape (decision 6): an all-day date in [tz], or a time on Seoul's clock. */
    fun typedDue(allDay: Boolean, tz: String, date: String, time: String): DateValue? =
        if (allDay) {
            runCatching { DateValue.On(LocalDay(LocalDate.parse(date.trim()), tz)) }.getOrNull()
        } else {
            typedInstant(date, time)?.let(DateValue::At)
        }

    /** [held] with [at] after them, in their own order. */
    fun added(held: List<Instant>, at: Instant): Checked = checked(held + at)

    /** [held] without [at], in their own order. */
    fun removed(held: List<Instant>, at: Instant): Checked = checked(held.filter { it != at })

    /** The one check before the Outbox: each moment once, as the contract writes it to the millisecond, within its years. */
    fun checked(reminders: List<Instant>): Checked {
        val written = reminders.map { it.truncatedTo(ChronoUnit.MILLIS) }
        return when {
            !written.all { it.atOffset(ZoneOffset.UTC).year in 1..9999 } -> Checked.Refused(Refusal.OUT_OF_YEARS)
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
        return DueMove(to, moved, Reminders.late(to, moved ?: held), notMoved = moving && moved == null, merged = moved != null && moved.size < held.size)
    }

    private val SEOUL: ZoneId = ZoneId.of(DISPLAY_ZONE)
    private val HH_MM: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
}
