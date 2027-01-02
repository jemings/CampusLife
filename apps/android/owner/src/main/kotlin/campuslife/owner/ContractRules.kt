package campuslife.owner

import campuslife.wire.compareDates
import java.math.BigDecimal
import java.math.BigInteger
import java.text.Normalizer
import java.time.DateTimeException
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A rule JSON Schema cannot say, bound to its place in a schema by an x- keyword. */
internal fun interface ContractRule {
    fun check(schema: Schema, value: JsonElement, findings: Findings)
}

/**
 * The x- keywords the schemas of a Mutation and of a backup's row use (packages/api-contracts, rules.py). A rule judges only a value that
 * fits its own schema, so one defect is one violation.
 */
internal object ContractRules {
    val BY_KEYWORD: Map<String, ContractRule> = mapOf(
        "x-calendar-date" to ofText("calendar") { !isDate(it.take(DATE_LENGTH)) },
        "x-tz-exists" to ofText("tz_exists") { it !in ZoneId.getAvailableZoneIds() },
        "x-a1-order" to ofText("a1_order") { ':' in it && !goesDownAndRight(it) },
        "x-range-order" to ContractRule(::rangeOrder),
        "x-box-extent" to ContractRule(::boxExtent),
        "x-raw-form" to ContractRule(::rawForm),
        "x-relation-id" to ContractRule(::relationId),
        "x-relation-not-self" to ContractRule(::relationNotSelf),
        "x-locator-anchor" to ContractRule(::locatorAnchor),
        "x-conflict-not-self" to ContractRule(::conflictNotSelf),
        "x-choice-index" to ContractRule(::choiceIndex),
        "x-set-owner" to ContractRule(SetRules::owner),
        "x-set-type" to ContractRule(SetRules::type),
    )

    private const val DATE_LENGTH = 10

    private fun ofText(rule: String, isBroken: (String) -> Boolean) = ContractRule { schema, value, findings ->
        val text = value.textOrNull()
        if (text != null && schema["pattern"]?.let { Contract.matches(it.text, text) } != false && isBroken(text)) findings.rule(rule)
    }

    private fun isDate(text: String): Boolean = try {
        LocalDate.parse(text)
        true
    } catch (_: DateTimeException) {
        false
    }

    /** The members named are there and fit the schemas properties has for them. */
    private fun fit(schema: Schema, value: JsonObject, vararg names: String): Boolean =
        names.all { name -> value[name]?.let { member -> schema.property(name)?.let { Contract.fits(it, member) } != false } ?: false }

    private fun rangeOrder(schema: Schema, value: JsonElement, findings: Findings) {
        if (value !is JsonObject) return
        for (pair in schema["x-range-order"] as JsonArray) {
            val startName = (pair as JsonObject).getValue("start").text
            val endName = pair.getValue("end").text
            val start = value[startName] ?: continue
            val end = value[endName] ?: continue
            val order = if (start.isNumber() && end.isNumber()) start.number().compareTo(end.number()) else compareDates(start, end) ?: continue
            val isBroken = if (pair["strict"]?.text == "true") order >= 0 else order > 0
            if (isBroken && fit(schema, value, startName, endName)) findings.rule("range_order", endName)
        }
    }

    private fun boxExtent(schema: Schema, value: JsonElement, findings: Findings) {
        if (value !is JsonArray || value.size != 4 || !value.all { it.isNumber() }) return
        val (x, y, width, height) = value.map { it.text.toDouble() }
        if (x + width > 1 || y + height > 1) findings.rule("box_extent")
    }

    private fun rawForm(schema: Schema, value: JsonElement, findings: Findings) {
        if (value !is JsonObject) return
        for (pair in schema["x-raw-form"] as JsonArray) {
            val rawName = (pair as JsonObject).getValue("raw").text
            val textName = pair.getValue("text").text
            val raw = value[rawName].textOrNull() ?: continue
            val text = value[textName].textOrNull() ?: continue
            if (fit(schema, value, rawName, textName) && (raw == text || Normalizer.normalize(raw, Normalizer.Form.NFC) != text)) {
                findings.rule("raw_form", rawName)
            }
        }
    }

    /** x-relation-id is true when from, type and to stand beside id, else the name of the member that has them. */
    private fun relationId(schema: Schema, value: JsonElement, findings: Findings) {
        if (value !is JsonObject) return
        val holder = schema["x-relation-id"]!!.takeIf { it.textOrNull() != null }?.text
        val parts = if (holder == null) value else value[holder] as? JsonObject ?: return
        val id = value["id"].textOrNull() ?: return
        val named = PARTS.map { parts[it].textOrNull() ?: return }
        val fits = if (holder == null) fit(schema, value, "id", *PARTS) else fit(schema, value, "id", holder)
        if (fits && id != named.joinToString("|")) findings.rule("relation_id", "id")
    }

    private val PARTS = arrayOf("from", "type", "to")

    private fun relationNotSelf(schema: Schema, value: JsonElement, findings: Findings) {
        if (value !is JsonObject) return
        val from = value["from"].textOrNull() ?: return
        if (from == value["to"].textOrNull() && fit(schema, value, "from", "to")) findings.rule("relation_self", "to")
    }

    /**
     * The Locators of an evidence Relation sit in its to, and a Relation of another known type has none. Those of a type the schema does
     * not list are a newer app's, and so is a Locator with neither of [ANCHORS].
     */
    private fun locatorAnchor(schema: Schema, value: JsonElement, findings: Findings) {
        if (value !is JsonObject) return
        val locators = value["locators"] as? JsonArray ?: return
        if (!fit(schema, value, *arrayOf("type", "to", "locators").filter { it in value }.toTypedArray())) return
        val type = value["type"].textOrNull()
        if (type != "evidence") {
            val known = schema.property("type")?.get("examples") as? JsonArray
            if (known.orEmpty().any { it.textOrNull() == type }) findings.rule("locator_anchor", "locators")
            return
        }
        val to = value["to"].textOrNull() ?: return
        locators.forEachIndexed { index, locator ->
            val anchor = ANCHORS.firstOrNull { (locator as JsonObject)[it].textOrNull() != null } ?: return@forEachIndexed
            if ("$anchor:${(locator as JsonObject)[anchor].textOrNull()}" != to) findings.rule("locator_anchor", "locators", "$index", anchor)
        }
    }

    private val ANCHORS = listOf("blob", "capture")

    private fun conflictNotSelf(schema: Schema, value: JsonElement, findings: Findings) {
        if (value !is JsonObject) return
        val others = value["conflicts_with"] as? JsonArray ?: return
        if (!fit(schema, value, *arrayOf("id", "conflicts_with").filter { it in value }.toTypedArray())) return
        others.forEachIndexed { index, other -> if (sameValue(other, value["id"])) findings.rule("conflict_self", "conflicts_with", "$index") }
    }

    private fun choiceIndex(schema: Schema, value: JsonElement, findings: Findings) {
        if (value !is JsonObject || !fit(schema, value, "choices", "answer")) return
        val choices = value["choices"] as? JsonArray ?: return
        val answer = value["answer"] as? JsonPrimitive ?: return
        if (answer.isWholeNumber && answer.number >= BigDecimal(choices.size)) findings.rule("choice_index", "answer")
    }

    private val CELL = Regex("([A-Z]+)([0-9]+)")

    private fun goesDownAndRight(range: String): Boolean {
        val (first, last) = range.split(':').map { cell -> CELL.matchEntire(cell)!!.destructured }
        return column(first.component1()) <= column(last.component1()) && BigInteger(first.component2()) <= BigInteger(last.component2())
    }

    private fun column(letters: String): Int = letters.fold(0) { number, letter -> number * 26 + (letter - 'A') + 1 }

    private fun JsonElement.isNumber(): Boolean = this is JsonPrimitive && this.isNumber

    private fun JsonElement.number(): BigDecimal = (this as JsonPrimitive).number
}
