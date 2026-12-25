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
    CATEGORY("fields.category", CellValue.Text::class),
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

/** What [AcceptForm.edits] judged: the edits to send, or the first cell whose value the contract refuses. */
sealed interface Edits {
    /** The edits of suggestion.accept; null when nothing differs from the proposal, as edits is then left out. */
    data class Ok(val edits: JsonObject?) : Edits

    data class Invalid(val cell: Cell, val rule: EditRule) : Edits
}

/** A contract rule the row an accept writes would break; each is named by where the contract states it. */
enum class EditRule {
    /** capture/capture.json#/properties/url, which a url field refers to: [URL_PATTERN]. */
    URL,

    /** common/open_name.json, which a category field refers to: [OPEN_NAME_PATTERN]. */
    OPEN_NAME,

    /** item/item.json dependentRequired: ends_at needs starts_at. */
    ENDS_NEED_START,

    /** item/item.json x-range-order: ends_at is not before starts_at; two local dates compare by their dates. */
    RANGE_ORDER,

    /** item/item.json dates_follow_all_day: every date of an all-day Item is a local date, and of another an instant. */
    DATES_FOLLOW_ALL_DAY,
}

/**
 * What the contract's \s matches, as a character class body: ECMA-262's WhiteSpace (U+0009, U+000B, U+000C, the Zs
 * spaces, U+FEFF) and LineTerminator (U+000A, U+000D, U+2028, U+2029). Written out, so the JDK and ART, whose \s
 * differ from it and from each other, read one set.
 */
const val ECMA_SPACE = "\\t\\n\\u000b\\f\\r \\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000\\ufeff"

/** The pattern of capture/capture.json#/properties/url, its \s written as [ECMA_SPACE]. */
const val URL_PATTERN = "^https?://[^" + ECMA_SPACE + "\\u0000-\\u001f\\u007f-\\u009f]+$"

/** The pattern of common/open_name.json, as the contract writes it. */
const val OPEN_NAME_PATTERN = "^[a-z][a-z_]*$"

private val urlRegex = Regex(URL_PATTERN)
private val openNameRegex = Regex(OPEN_NAME_PATTERN)

/**
 * The cells accepting a Suggestion lets the user change, each holding what was proposed, and the edits of
 * suggestion.accept that the cells changed make (#64 decision 2). A create_item offers the columns and the text and
 * choice fields its kind defines; a patch_item only the keys its set proposes, as the Hub takes no other; an
 * add_relation nothing. Times show in [zone]. While the Item is all-day every date goes out as a local date.
 *
 * [outside] holds the dates of the row the accept writes that no cell holds: none for a create, whose cells hold every
 * date; for a patch, those of the cached Item outside its set, or null when the Item is not cached, and then a patch is
 * judged within its set alone.
 */
class AcceptForm private constructor(
    val cells: List<Cell>,
    private val proposals: Map<Cell, JsonElement>,
    private val befores: Map<Cell, JsonElement>,
    private val outside: Map<Cell, JsonElement>?,
    private val zone: ZoneId,
) {
    /** Whether the proposal is all-day: its dates, as [proposed] gives them, are days without a time of day. */
    val allDay: Boolean =
        (proposals[Cell.ALL_DAY] as? JsonPrimitive)?.booleanOrNull ?: DATES.any { proposals[it] is JsonObject }

    /** The zone a create's local dates turn into instants in: that of the first of them, so its days stay in order. */
    private val dayZone: ZoneId =
        DATES.firstNotNullOfOrNull { (proposals[it]?.let(::dateOf) as? DateValue.On)?.day?.tz }?.let(ZoneId::of) ?: zone

    /** What [cell] holds before the user changes it. */
    fun proposed(cell: Cell): CellValue {
        require(cell in cells) { "${cell.key} is not a cell of this Suggestion" }
        if (cell == Cell.ALL_DAY) return CellValue.Flag(allDay)
        return proposals[cell]?.let { valueOf(cell, it) } ?: CellValue.Empty
    }

    /**
     * What [cell] goes out as when the user leaves it, while the Item is all-day or not as [allDay] says: the proposal,
     * a date of it in the form all-day takes, as [edits] sends it. A screen shows this, so what it shows is what goes out.
     */
    fun held(cell: Cell, allDay: Boolean): CellValue {
        require(cell in cells) { "${cell.key} is not a cell of this Suggestion" }
        if (cell == Cell.ALL_DAY) return CellValue.Flag(allDay)
        return kept(cell, allDay)?.let { valueOf(cell, it) } ?: CellValue.Empty
    }

    private fun valueOf(cell: Cell, json: JsonElement): CellValue = when (cell.takes) {
        CellValue.When::class -> when (val date = dateOf(json)) {
            is DateValue.At -> date.instant.atZone(zone).let { CellValue.When(it.toLocalDate(), it.toLocalTime()) }
            is DateValue.On -> CellValue.When(date.day.date, LocalTime.MIDNIGHT)
        }
        CellValue.OfProgress::class -> CellValue.OfProgress(wireJson.decodeFromJsonElement(Progress.serializer(), json))
        CellValue.OfPriority::class -> CellValue.OfPriority(wireJson.decodeFromJsonElement(Priority.serializer(), json))
        else -> CellValue.Text(json.jsonPrimitive.content)
    }

    /** The proposal of [cell] as it goes out unchanged while all-day is [allDay]; null when nothing is proposed. */
    private fun kept(cell: Cell, allDay: Boolean): JsonElement? =
        proposals[cell]?.let { normal(cell, it) }?.let { if (cell.takes == CellValue.When::class) moved(cell, dateOf(it), allDay) else it }

    /**
     * The edits that [changes] make, judged by the contract's rules on the row the accept would write: each cell
     * changed to a value other than the proposed one, a cell emptied or left blank keeping the proposal. Turning
     * all-day on or off sends the dates not changed too, in the form all-day takes. A patch is judged on the keys its
     * set names, the only ones of the Item known here. [cells] and the type of each value are the caller's to keep.
     */
    fun edits(changes: Map<Cell, CellValue>): Edits {
        for ((cell, value) in changes) {
            require(cell in cells) { "${cell.key} is not a cell of this Suggestion" }
            require(value == CellValue.Empty || cell.takes.isInstance(value)) { "${cell.key} does not take $value" }
        }
        val allDay = (changes[Cell.ALL_DAY] as? CellValue.Flag)?.on ?: allDay
        val row = mutableMapOf<Cell, JsonElement>()
        val edits = buildMap<String, JsonElement> {
            if (allDay != this@AcceptForm.allDay) put(Cell.ALL_DAY.key, JsonPrimitive(allDay))
            for (cell in cells.filter { it != Cell.ALL_DAY }) {
                val proposed = proposals[cell]?.let { normal(cell, it) }
                val value = changes[cell]?.let { written(cell, it, allDay) } ?: kept(cell, allDay) ?: continue
                if (value != proposed) {
                    broken(cell, value)?.let { return Edits.Invalid(cell, it) }
                    put(cell.key, value)
                }
                row[cell] = value
            }
        }
        unfollowed(allDay)?.let { return it }
        outside?.let(row::putAll)
        disordered(row, changes)?.let { return it }
        return Edits.Ok(JsonObject(edits).takeIf { it.isNotEmpty() })
    }

    private fun written(cell: Cell, value: CellValue, allDay: Boolean): JsonElement? = when (value) {
        CellValue.Empty -> null
        is CellValue.Text -> text(cell, if (cell == Cell.URL) value.text.trim() else value.text)
            .takeIf { it.isNotBlank() }?.let(::JsonPrimitive)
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

    /**
     * A proposed date in the form [allDay] takes. Turned on, an instant is its local date in the display zone.
     * Turned off, a patch's date whose set had an instant before keeps the proposed day at that instant's time of
     * day, both read in the proposal's zone, so a day not moved goes back to that instant. Any other local date
     * becomes the instant its day starts in [dayZone], and an end the instant that day ends, so a one-day span keeps
     * its length.
     */
    private fun moved(cell: Cell, date: DateValue, allDay: Boolean): JsonElement = encode(
        when {
            date is DateValue.At && allDay -> DateValue.On(LocalDay(date.instant.atZone(zone).toLocalDate(), zone.id))
            date is DateValue.On && !allDay -> when (val before = befores[cell]?.let(::dateOf)) {
                is DateValue.At -> {
                    val tz = ZoneId.of(date.day.tz)
                    DateValue.At(ZonedDateTime.of(date.day.date, before.instant.atZone(tz).toLocalTime(), tz).toInstant())
                }
                else -> DateValue.At(date.day.date.plusDays(if (cell == Cell.ENDS_AT) 1 else 0).atStartOfDay(dayZone).toInstant())
            }
            else -> date
        },
    )

    /** item/item.json dates_follow_all_day on the dates no cell holds, once a cell turned all-day on or off. */
    private fun unfollowed(allDay: Boolean): Edits.Invalid? =
        Edits.Invalid(Cell.ALL_DAY, EditRule.DATES_FOLLOW_ALL_DAY)
            .takeIf { Cell.ALL_DAY in cells && outside.orEmpty().values.any { (it is JsonObject) != allDay } }

    private fun broken(cell: Cell, value: JsonElement): EditRule? = when (cell) {
        Cell.URL -> EditRule.URL.takeUnless { urlRegex.matches(value.jsonPrimitive.content) }
        Cell.CATEGORY -> EditRule.OPEN_NAME.takeUnless { openNameRegex.matches(value.jsonPrimitive.content) }
        else -> null
    }

    /**
     * item/item.json dependentRequired and x-range-order on the dates of [row]. Of the pair, the end is blamed when it
     * is a cell that changed or the start did not; else the start. A pair neither of whose dates is a cell is the
     * Item's own and not judged here, nor a start a patch of an uncached Item leaves unknown.
     */
    private fun disordered(row: Map<Cell, JsonElement>, changes: Map<Cell, CellValue>): Edits.Invalid? {
        if (Cell.STARTS_AT !in cells && Cell.ENDS_AT !in cells) return null
        val end = row[Cell.ENDS_AT]?.let(::dateOf) ?: return null
        val blamed = if (Cell.ENDS_AT in cells && (Cell.ENDS_AT in changes || Cell.STARTS_AT !in changes)) Cell.ENDS_AT else Cell.STARTS_AT
        val start = row[Cell.STARTS_AT]?.let(::dateOf)
            ?: return Edits.Invalid(blamed, EditRule.ENDS_NEED_START).takeIf { Cell.STARTS_AT in cells || outside != null }
        val ordered = when {
            start is DateValue.At && end is DateValue.At -> !end.instant.isBefore(start.instant)
            start is DateValue.On && end is DateValue.On -> !end.day.date.isBefore(start.day.date)
            else -> true
        }
        return if (ordered) null else Edits.Invalid(blamed, EditRule.RANGE_ORDER)
    }

    private fun normal(cell: Cell, proposed: JsonElement): JsonElement = when (cell.takes) {
        CellValue.When::class -> encode(dateOf(proposed))
        CellValue.Text::class -> JsonPrimitive(text(cell, proposed.jsonPrimitive.content))
        else -> proposed
    }

    /** NFC, and an x-text column (item/item.json body) with LF line ends (E7). */
    private fun text(cell: Cell, text: String): String =
        nfc(text).let { if (cell.key in TEXT_CELLS) it.replace("\r\n", "\n").replace('\r', '\n') else it }

    private fun dateOf(json: JsonElement): DateValue = wireJson.decodeFromJsonElement(DateValueSerializer, json)

    private fun encode(date: DateValue): JsonElement = wireJson.encodeToJsonElement(DateValueSerializer, date)

    companion object {
        /**
         * The form of [suggestion], or null when it cannot be accepted and is only dismissed. [item] is the cached row
         * of the Item a patch_item changes, or null when it is not cached; other actions take none.
         */
        fun of(suggestion: Suggestion, zone: ZoneId, item: JsonObject? = null): AcceptForm? {
            if (!suggestion.acceptable()) return null
            val proposed = suggestion.proposed
            return when (val proposal = suggestion.proposal()) {
                is Proposal.NewItem -> {
                    val names = ItemFields.namesOf(proposal.item.kind)
                    val cells = Cell.entries.filter { it.field == null || it.field in names }
                    val fields = proposed["fields"] as? JsonObject
                    AcceptForm(cells, present(cells) { cell ->
                        cell.field.let { field -> if (field == null) proposed[cell.key] else fields?.get(field) }
                    }, emptyMap(), emptyMap(), zone)
                }
                is Proposal.ItemPatch -> {
                    val set = proposed.getValue("set").jsonObject
                    val cells = Cell.entries.filter { it.key in set }
                    val entry = { cell: Cell, side: String -> set.getValue(cell.key).jsonObject[side] }
                    require(item == null || item["id"] == proposed["id"]) { "the Item given is not the one the patch changes" }
                    val outside = item?.let { row -> present(DATES.filter { it !in cells }) { row[it.key] } }
                    AcceptForm(cells, present(cells) { entry(it, "to") }, present(cells) { entry(it, "from") }, outside, zone)
                }
                is Proposal.NewRelation, is Proposal.InkCarry -> AcceptForm(emptyList(), emptyMap(), emptyMap(), emptyMap(), zone)
                is Proposal.Unknown -> null
            }
        }

        private fun present(cells: List<Cell>, at: (Cell) -> JsonElement?): Map<Cell, JsonElement> =
            cells.mapNotNull { cell -> at(cell)?.takeIf { it != JsonNull }?.let { cell to it } }.toMap()

        private val DATES = listOf(Cell.STARTS_AT, Cell.DUE_AT, Cell.ENDS_AT)

        private val TEXT_CELLS = textColumns.getValue(MutableEntity.ITEM)

        private fun nfc(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFC)
    }
}

private const val FIELDS_PREFIX = "fields."
