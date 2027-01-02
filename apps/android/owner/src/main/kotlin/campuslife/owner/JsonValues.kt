package campuslife.owner

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.security.MessageDigest
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private val WHOLE_NUMBER = Regex("-?(0|[1-9][0-9]*)")
private val NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")

/**
 * The JSON of [text], null when it is none: also a number past a double, and a surrogate without its other half. A name that is
 * twice in an object is not noticed, as the parser keeps the last; the Hub refuses such a request before its applier.
 */
internal fun readJson(text: String): JsonElement? = readJson(text, Int.MAX_VALUE)

private fun readJson(text: String, mostDigits: Int): JsonElement? = try {
    Json.parseToJsonElement(text).takeIf { isJson(it, mostDigits) }
} catch (_: SerializationException) {
    null
}

internal fun readJsonObject(text: String): JsonObject? = readJson(text) as? JsonObject

/**
 * As [readJson], for JSON that anybody may have written: a name that is twice in an object, a control character within a text,
 * more than [DEEPEST] values within each other and a whole number of more than [LONGEST] digits are refused too.
 */
internal fun readStrictly(text: String): JsonElement? = if (isSaidOnce(text)) readJson(text, LONGEST) else null

/** Judges only what the parser does not notice: what is no JSON at all may pass. */
private fun isSaidOnce(text: String): Boolean {
    val names = ArrayList<HashSet<String>>()
    var at = 0
    while (at < text.length) {
        when (text[at]) {
            '{', '[' -> if (names.size == DEEPEST) return false else names += HashSet<String>()
            '}', ']' -> if (names.isEmpty()) return false else names.removeAt(names.lastIndex)
            '"' -> {
                val end = endOfText(text, at) ?: return false
                val next = (end + 1 until text.length).firstOrNull { text[it] !in " \t\n\r" }
                val isName = next != null && text[next] == ':'
                if (isName && names.lastOrNull()?.add(readJson(text.substring(at, end + 1)).textOrNull() ?: return false) != true) return false
                at = end
            }
        }
        at++
    }
    return true
}

/** Where the text that begins at [start] has its closing quote; null when it has none, or a control character before it. */
private fun endOfText(text: String, start: Int): Int? {
    var at = start + 1
    while (at < text.length && text[at] != '"') {
        if (text[at] < ' ') return null
        at += if (text[at] == '\\') 2 else 1
    }
    return at.takeIf { it < text.length }
}

private const val DEEPEST = 200

/** As many as the reference reads. */
private const val LONGEST = 4_300

/** A row this module wrote, or was seeded with. */
internal fun rowJson(data: String): JsonObject = checkNotNull(readJsonObject(data)) { "a row's data is a JSON object" }

/** The parser takes any bare word for a literal; JSON has three beside its numbers. */
private fun isJson(value: JsonElement, mostDigits: Int): Boolean = when (value) {
    is JsonObject -> value.all { (name, member) -> isUnicode(name) && isJson(member, mostDigits) }
    is JsonArray -> value.all { isJson(it, mostDigits) }
    is JsonNull -> true
    is JsonPrimitive -> when {
        value.isString -> isUnicode(value.content)
        value.isBoolean -> true
        value.isWholeNumber -> value.content.length - (if (value.content.startsWith('-')) 1 else 0) <= mostDigits
        else -> NUMBER.matches(value.content) && value.content.toDouble().let { !it.isInfinite() && !it.isNaN() }
    }
}

private fun isUnicode(text: String): Boolean {
    var at = 0
    while (at < text.length) {
        val letter = text[at]
        if (letter.isHighSurrogate() && at + 1 < text.length && text[at + 1].isLowSurrogate()) at++ else if (letter.isSurrogate()) return false
        at++
    }
    return true
}

internal val JsonPrimitive.isBoolean: Boolean get() = !isString && (content == "true" || content == "false")

/** Written without a fraction and an exponent: the only form the contract's integer takes, so 1.0 is none. */
internal val JsonPrimitive.isWholeNumber: Boolean get() = !isString && WHOLE_NUMBER.matches(content)

internal val JsonPrimitive.isNumber: Boolean get() = !isString && this !is JsonNull && !isBoolean

internal fun JsonElement?.textOrNull(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

/** The exact value: a whole number has all its digits, any other the value of its double. */
internal val JsonPrimitive.number: BigDecimal get() = if (isWholeNumber) BigDecimal(content) else BigDecimal(content.toDouble())

/** Equal as JSON values: numbers by value, objects whatever the order of their members. An absent value is null's. */
internal fun sameValue(one: JsonElement?, other: JsonElement?): Boolean = when {
    one == null || one is JsonNull -> other == null || other is JsonNull
    one is JsonObject -> other is JsonObject && one.keys == other.keys && one.all { (name, value) -> sameValue(value, other.getValue(name)) }
    one is JsonArray -> other is JsonArray && one.size == other.size && one.indices.all { sameValue(one[it], other[it]) }
    one !is JsonPrimitive || other !is JsonPrimitive || other is JsonNull -> false
    one.isNumber && other.isNumber -> one.number.compareTo(other.number) == 0
    else -> one.isString == other.isString && one.content == other.content
}

/**
 * The one form of a JSON value (HARNESS.md "주인 기기 vector", canonical_json): members by code point, no space, and a
 * number by its value, a double in the fewest digits that read back as it.
 *
 * @throws IllegalArgumentException when [json] is not JSON
 */
fun canonicalJson(json: String): String = canonical(requireNotNull(readJson(json)) { "not JSON" })

internal fun canonical(value: JsonElement): String = StringBuilder().also { it.writeCanonical(value) }.toString()

/** sha256, lowercase hex, of the UTF-8 bytes of [text]. */
fun sha256Hex(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).hex()

internal fun ByteArray.hex(): String {
    val text = CharArray(size * 2)
    for (at in indices) {
        text[at * 2] = HEX[(this[at].toInt() shr 4) and 0xf]
        text[at * 2 + 1] = HEX[this[at].toInt() and 0xf]
    }
    return String(text)
}

private const val HEX = "0123456789abcdef"

/** What created_content holds of the JSON an id was created from. */
internal fun contentSha256(content: JsonObject): String = sha256Hex(canonical(content))

private fun StringBuilder.writeCanonical(value: JsonElement) {
    when (value) {
        is JsonObject -> {
            append('{')
            value.entries.sortedWith(compareBy(BY_CODE_POINT) { it.key }).forEachIndexed { index, (name, member) ->
                if (index > 0) append(',')
                writeQuoted(name)
                append(':')
                writeCanonical(member)
            }
            append('}')
        }
        is JsonArray -> {
            append('[')
            value.forEachIndexed { index, element ->
                if (index > 0) append(',')
                writeCanonical(element)
            }
            append(']')
        }
        is JsonNull -> append("null")
        is JsonPrimitive -> if (value.isString) writeQuoted(value.content) else append(if (value.isBoolean) value.content else canonicalNumber(value))
    }
}

/** String.compareTo goes by UTF-16 unit, which puts a letter beyond U+FFFF before U+E000. */
internal val BY_CODE_POINT: Comparator<String> = Comparator { one, other ->
    val at = one.indices.firstOrNull { it >= other.length || one[it] != other[it] }
    when {
        at == null -> one.length.compareTo(other.length)
        at == other.length -> 1
        one[at].isSurrogate() != other[at].isSurrogate() -> if (one[at].isSurrogate()) 1 else -1
        else -> one[at].compareTo(other[at])
    }
}

internal fun StringBuilder.writeQuoted(text: String) {
    append('"')
    for (letter in text) {
        when (letter) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            '\b' -> append("\\b")
            '\u000c' -> append("\\f")
            else -> if (letter < ' ') append("\\u%04x".format(letter.code)) else append(letter)
        }
    }
    append('"')
}

private const val PLAIN_EXPONENT_LIMIT = 20

private fun canonicalNumber(value: JsonPrimitive): String {
    val exact = if (value.isWholeNumber) BigDecimal(value.content) else fewestDigits(value.content.toDouble())
    if (exact.signum() == 0) return "0"
    val digits = exact.unscaledValue().abs().toString().trimEnd('0')
    val exponent = exact.precision() - exact.scale() - digits.length
    val magnitude = digits.length - 1 + exponent
    val point = digits.length + exponent
    val text = when {
        magnitude > PLAIN_EXPONENT_LIMIT || magnitude < -PLAIN_EXPONENT_LIMIT ->
            digits.take(1) + (if (digits.length > 1) "." + digits.drop(1) else "") + (if (magnitude > 0) "e+" else "e") + magnitude
        exponent >= 0 -> digits + "0".repeat(exponent)
        point > 0 -> digits.take(point) + "." + digits.drop(point)
        else -> "0." + "0".repeat(-point) + digits
    }
    return if (exact.signum() < 0) "-$text" else text
}

/**
 * The decimal of the fewest digits that reads back as [double], the nearest of them. Double.toString gives more digits
 * than needed before JDK 19 and on Android. At a power of two the nearest decimal of so many digits may
 * read back as the neighbour while the one on the other side does not, so both sides are tried.
 */
private fun fewestDigits(double: Double): BigDecimal {
    val exact = BigDecimal(double)
    for (digits in 1..MOST_DIGITS) {
        for (rounding in listOf(RoundingMode.HALF_EVEN, RoundingMode.DOWN, RoundingMode.UP)) {
            val rounded = exact.round(MathContext(digits, rounding))
            if (rounded.toString().toDouble() == double) return rounded
        }
    }
    return exact
}

/** Every double reads back from its nearest decimal of 17 digits. */
private const val MOST_DIGITS = 17
