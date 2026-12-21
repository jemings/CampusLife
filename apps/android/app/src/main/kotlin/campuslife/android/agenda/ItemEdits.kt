package campuslife.android.agenda

import campuslife.wire.DateValue
import campuslife.wire.ItemKind
import campuslife.wire.Progress
import java.time.Instant
import kotlinx.serialization.json.JsonElement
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

    fun progressChoices(kind: ItemKind): List<Progress?> = TODO("#117 PR3")

    fun held(fields: JsonObject): List<Instant>? = TODO("#117 PR3")

    fun typedInstant(date: String, time: String): Instant? = TODO("#117 PR3")

    fun typedDue(allDay: Boolean, tz: String, date: String, time: String): DateValue? = TODO("#117 PR3")

    fun added(held: List<Instant>, at: Instant): Checked = TODO("#117 PR3")

    fun removed(held: List<Instant>, at: Instant): Checked = TODO("#117 PR3")

    fun checked(reminders: List<Instant>): Checked = TODO("#117 PR3")

    fun json(reminders: List<Instant>): JsonElement = TODO("#117 PR3")

    fun json(due: DateValue): JsonElement = TODO("#117 PR3")

    fun dueMove(held: List<Instant>, from: DateValue?, to: DateValue, move: Boolean): DueMove = TODO("#117 PR3")
}
