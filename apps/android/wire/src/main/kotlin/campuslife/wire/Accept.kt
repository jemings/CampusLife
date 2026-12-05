package campuslife.wire

import java.text.Normalizer
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.reflect.KClass
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * A cell the user may change before accepting a Suggestion (#64 decision 2), named by its set key. course_id,
 * organization_id and reminders are not among them.
 */
enum class Cell(val key: String, internal val takes: KClass<out CellValue>) {
    TITLE("title", CellValue.Text::class),
    BODY("body", CellValue.Text::class),
    STARTS_AT("starts_at", CellValue.When::class),
    DUE_AT("due_at", CellValue.When::class),
    ENDS_AT("ends_at", CellValue.When::class),
    ALL_DAY("all_day", CellValue.Flag::class),
    PLACE_TEXT("fields.place_text", CellValue.Text::class),
    URL("fields.url", CellValue.Text::class),
    DUE_TEXT("fields.due_text", CellValue.Text::class),
    ELIGIBILITY_TEXT("fields.eligibility_text", CellValue.Text::class),
    DOCUMENTS_TEXT("fields.documents_text", CellValue.Text::class),
    SCOPE_TEXT("fields.scope_text", CellValue.Text::class),
    SUBMISSION("fields.submission", CellValue.Text::class),
    PROGRESS("fields.progress", CellValue.OfProgress::class),
    PRIORITY("fields.priority", CellValue.OfPriority::class),
    ;

    /** The field name of a fields.<name> key; null for a column. */
    internal val field: String? get() = key.removePrefix(FIELDS_PREFIX).takeIf { it != key }
}

/** What a cell holds. */
sealed interface CellValue {
    /** Nothing: an emptied cell keeps what was proposed, as accepting never clears a column (D28). */
    data object Empty : CellValue

    data class Text(val text: String) : CellValue

    /** A day and a wall-clock time in the display zone; the time is not sent for an all-day Item (D11). */
    data class When(val date: LocalDate, val time: LocalTime) : CellValue

    data class Flag(val on: Boolean) : CellValue

    data class OfProgress(val progress: Progress) : CellValue

    data class OfPriority(val priority: Priority) : CellValue
}

/**
 * The cells accepting a Suggestion lets the user change, each holding what was proposed, and the edits of
 * suggestion.accept that the cells changed make (#64 decision 2). A create_item offers the columns and the text and
 * choice fields its kind defines; a patch_item only the keys its set proposes, as the Hub takes no other; an
 * add_relation nothing. Times show in [zone], and while the Item is all-day every date goes out as a local date there.
 */
class AcceptForm private constructor(
    val cells: List<Cell>,
    private val proposals: Map<Cell, JsonElement>,
    private val zone: ZoneId,
) {
    private val allDay: Boolean =
        (proposals[Cell.ALL_DAY] as? JsonPrimitive)?.booleanOrNull ?: DATES.any { proposals[it] is JsonObject }

    /** What [cell] holds before the user changes it. */
    fun proposed(cell: Cell): CellValue {
        require(cell in cells) { "${cell.key} is not a cell of this Suggestion" }
        if (cell == Cell.ALL_DAY) return CellValue.Flag(allDay)
        val proposed = proposals[cell] ?: return CellValue.Empty
        return when (cell.takes) {
            CellValue.When::class -> when (val date = dateOf(proposed)) {
                is DateValue.At -> date.instant.atZone(zone).let { CellValue.When(it.toLocalDate(), it.toLocalTime()) }
                is DateValue.On -> CellValue.When(date.day.date, LocalTime.MIDNIGHT)
            }
            CellValue.OfProgress::class -> CellValue.OfProgress(wireJson.decodeFromJsonElement(Progress.serializer(), proposed))
            CellValue.OfPriority::class -> CellValue.OfPriority(wireJson.decodeFromJsonElement(Priority.serializer(), proposed))
            else -> CellValue.Text(proposed.jsonPrimitive.content)
        }
    }

    /**
     * The edits that [changes] make: each cell changed to a value other than the proposed one, an emptied cell left
     * out; null when that leaves none, as edits is then left out of the accept. Turning all-day on or off sends the
     * dates not changed too, in the form all-day takes.
     */
    fun edits(changes: Map<Cell, CellValue>): JsonObject? {
        for ((cell, value) in changes) {
            require(cell in cells) { "${cell.key} is not a cell of this Suggestion" }
            require(value == CellValue.Empty || cell.takes.isInstance(value)) { "${cell.key} does not take $value" }
        }
        val allDay = (changes[Cell.ALL_DAY] as? CellValue.Flag)?.on ?: allDay
        val edits = buildMap<String, JsonElement> {
            if (allDay != this@AcceptForm.allDay) put(Cell.ALL_DAY.key, JsonPrimitive(allDay))
            for (cell in cells.filter { it != Cell.ALL_DAY }) {
                val proposed = proposals[cell]?.let { normal(cell, it) }
                val value = when (val changed = changes[cell]) {
                    null -> proposed?.let { if (cell.takes == CellValue.When::class) moved(dateOf(it), allDay) else it }
                    else -> written(cell, changed, allDay)
                }
                if (value != null && value != proposed) put(cell.key, value)
            }
        }
        return JsonObject(edits).takeIf { it.isNotEmpty() }
    }

    private fun written(cell: Cell, value: CellValue, allDay: Boolean): JsonElement? = when (value) {
        CellValue.Empty -> null
        is CellValue.Text -> nfc(value.text).takeIf { it.isNotBlank() }?.let(::JsonPrimitive)
        is CellValue.When -> encode(
            if (allDay) {
                val tz = (proposals[cell]?.let(::dateOf) as? DateValue.On)?.day?.tz ?: zone.id
                DateValue.On(LocalDay(value.date, tz))
            } else {
                DateValue.At(ZonedDateTime.of(value.date, value.time, zone).toInstant())
            },
        )
        is CellValue.Flag -> JsonPrimitive(value.on)
        is CellValue.OfProgress -> wireJson.encodeToJsonElement(Progress.serializer(), value.progress)
        is CellValue.OfPriority -> wireJson.encodeToJsonElement(Priority.serializer(), value.priority)
    }

    /** A proposed date in the form [allDay] takes: a local date in the display zone, or the instant a day starts. */
    private fun moved(date: DateValue, allDay: Boolean): JsonElement = encode(
        when {
            date is DateValue.At && allDay -> DateValue.On(LocalDay(date.instant.atZone(zone).toLocalDate(), zone.id))
            date is DateValue.On && !allDay -> DateValue.At(date.day.date.atStartOfDay(ZoneId.of(date.day.tz)).toInstant())
            else -> date
        },
    )

    private fun normal(cell: Cell, proposed: JsonElement): JsonElement = when (cell.takes) {
        CellValue.When::class -> encode(dateOf(proposed))
        CellValue.Text::class -> JsonPrimitive(nfc(proposed.jsonPrimitive.content))
        else -> proposed
    }

    private fun dateOf(json: JsonElement): DateValue = wireJson.decodeFromJsonElement(DateValueSerializer, json)

    private fun encode(date: DateValue): JsonElement = wireJson.encodeToJsonElement(DateValueSerializer, date)

    companion object {
        /** The form of [suggestion], or null when it cannot be accepted and is only dismissed. */
        fun of(suggestion: Suggestion, zone: ZoneId): AcceptForm? {
            if (!suggestion.acceptable()) return null
            val proposed = suggestion.proposed
            return when (val proposal = suggestion.proposal()) {
                is Proposal.NewItem -> {
                    val names = ItemFields.namesOf(proposal.item.kind)
                    val cells = Cell.entries.filter { it.field == null || it.field in names }
                    val fields = proposed["fields"] as? JsonObject
                    AcceptForm(cells, present(cells) { cell ->
                        cell.field.let { field -> if (field == null) proposed[cell.key] else fields?.get(field) }
                    }, zone)
                }
                is Proposal.ItemPatch -> {
                    val set = proposed.getValue("set").jsonObject
                    val cells = Cell.entries.filter { it.key in set }
                    AcceptForm(cells, present(cells) { cell -> set.getValue(cell.key).jsonObject["to"] }, zone)
                }
                is Proposal.NewRelation -> AcceptForm(emptyList(), emptyMap(), zone)
                is Proposal.Unknown -> null
            }
        }

        private fun present(cells: List<Cell>, at: (Cell) -> JsonElement?): Map<Cell, JsonElement> =
            cells.mapNotNull { cell -> at(cell)?.takeIf { it != JsonNull }?.let { cell to it } }.toMap()

        private val DATES = setOf(Cell.STARTS_AT, Cell.DUE_AT, Cell.ENDS_AT)

        private fun nfc(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFC)
    }
}

private const val FIELDS_PREFIX = "fields."
