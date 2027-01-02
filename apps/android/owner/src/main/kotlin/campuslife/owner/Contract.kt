package campuslife.owner

import campuslife.wire.ECMA_SPACE
import java.text.Normalizer
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The instance breaks [code] at [path], a JSON Pointer: a keyword of JSON Schema, or a rule of the contract (an x- keyword's). */
internal data class Violation(val path: String, val code: String, val isRule: Boolean)

/** A schema at its place: a `$ref` in it is relative to [file]. */
internal class Schema(val node: JsonElement, val file: String) {
    val members: JsonObject? get() = node as? JsonObject

    operator fun get(keyword: String): JsonElement? = members?.get(keyword)

    /** The subschema that is the value of [keyword]. */
    fun sub(keyword: String): Schema? = get(keyword)?.let { Schema(it, file) }

    /** The schema of the member [name], null when properties does not name it. */
    fun property(name: String): Schema? = (get("properties") as? JsonObject)?.get(name)?.let { Schema(it, file) }

    fun all(keyword: String): List<Schema> = (get(keyword) as? JsonArray).orEmpty().map { Schema(it, file) }
}

/** What a rule writes its violations to: where the value it judges is, and what was found. */
internal class Findings(private val at: List<String>, private val found: MutableSet<Violation>) {
    fun keyword(name: String, vararg below: String) = add(name, false, below)

    fun rule(name: String, vararg below: String) = add(name, true, below)

    fun below(vararg names: String): Findings = Findings(at + names, found)

    private fun add(code: String, isRule: Boolean, below: Array<out String>) {
        found += Violation((at + below).joinToString("") { "/" + it.replace("~", "~0").replace("/", "~1") }, code, isRule)
    }
}

/**
 * The contract's validator, as the Hub runs it (`campuslife_contracts.validate`): it reads the schemas of
 * packages/api-contracts themselves, which the build puts beside this class, so a schema is not written here a second time.
 *
 * It knows the keywords the schemas of a Mutation use and refuses to guess at another: [judge] throws, and a test looks for one in every schema a Mutation reaches ([knows]).
 */
internal object Contract {
    private const val ROOT = "campuslife/contract/schemas/"

    private val files = ConcurrentHashMap<String, JsonObject>()
    private val patterns = ConcurrentHashMap<String, Regex>()

    /** The violations of [value] against schemas/<schemaId>.json, and of every name and text in it that is not NFC. */
    fun violations(schemaId: String, value: JsonElement): Set<Violation> {
        val found = linkedSetOf<Violation>()
        val findings = Findings(emptyList(), found)
        judge(file("$schemaId.json"), value, findings)
        checkNfc(value, findings)
        return found
    }

    fun file(path: String): Schema = Schema(
        files.getOrPut(path) {
            val stream = checkNotNull(Contract::class.java.classLoader?.getResourceAsStream(ROOT + path)) { "the contract has no schema $path" }
            checkNotNull(readJsonObject(stream.use { it.readBytes().toString(Charsets.UTF_8) })) { "the schema $path is a JSON object" }
        },
        path,
    )

    /** The schema a `$ref` in [from] names. */
    fun resolve(ref: String, from: String): Schema {
        val path = ref.substringBefore('#')
        val whole = file(if (path.isEmpty()) from else beside(from, path))
        val node = ref.substringAfter('#', "").split('/').filter { it.isNotEmpty() }.fold(whole.node) { node, name ->
            checkNotNull((node as? JsonObject)?.get(name.replace("~1", "/").replace("~0", "~"))) { "$ref in $from names nothing" }
        }
        return Schema(node, whole.file)
    }

    private fun beside(file: String, path: String): String {
        val names = file.split('/').dropLast(1).toMutableList()
        for (name in path.split('/')) if (name == "..") names.removeAt(names.lastIndex) else names += name
        return names.joinToString("/")
    }

    fun fits(schema: Schema, value: JsonElement): Boolean {
        val found = linkedSetOf<Violation>()
        judge(schema, value, Findings(emptyList(), found))
        return found.isEmpty()
    }

    fun matches(pattern: String, text: String): Boolean = patterns.getOrPut(pattern) { Regex(asJavaPattern(pattern)) }.containsMatchIn(text)

    /** The patterns are ECMA-262's, where \s is a set of its own and $ is the end alone, not the place before a last line end. */
    private fun asJavaPattern(pattern: String): String {
        val spaced = pattern.replace("\\s", ECMA_SPACE)
        return if (spaced.endsWith('$') && !spaced.endsWith("\\$")) spaced.dropLast(1) + "\\z" else spaced
    }

    fun judge(schema: Schema, value: JsonElement, findings: Findings) {
        val members = schema.members ?: return check((schema.node as JsonPrimitive).content == "true") { "a schema that is false stands only at items" }
        for ((keyword, argument) in members) {
            when (keyword) {
                "\$ref" -> judge(resolve(argument.text, schema.file), value, findings)
                "allOf" -> schema.all(keyword).forEach { judge(it, value, findings) }
                "anyOf" -> if (schema.all(keyword).none { fits(it, value) }) findings.keyword(keyword)
                "oneOf" -> checkOneOf(schema, value, findings)
                "not" -> if (fits(schema.sub(keyword)!!, value)) findings.keyword(keyword)
                "if" -> schema.sub(if (fits(schema.sub(keyword)!!, value)) "then" else "else")?.let { judge(it, value, findings) }
                "const" -> if (!sameValue(argument, value)) findings.keyword(keyword)
                "enum" -> if ((argument as JsonArray).none { sameValue(it, value) }) findings.keyword(keyword)
                "type" -> if (!isOfType(value, argument.text)) findings.keyword(keyword)
                in NOTHING_TO_CHECK -> Unit
                in ContractRules.BY_KEYWORD -> ContractRules.BY_KEYWORD.getValue(keyword).check(schema, value, findings)
                else -> when (value) {
                    is JsonObject -> checkObject(schema, keyword, argument, value, findings)
                    is JsonArray -> checkArray(schema, keyword, argument, value, findings)
                    is JsonPrimitive -> checkPrimitive(keyword, argument, value, findings)
                }
            }
        }
    }

    /**
     * A union with a discriminator is its branch for the value of that member, whose violations say more than that no branch
     * fits. Without such a value the keywords beside it say so. The vocabulary has the branches exclude each other.
     */
    private fun checkOneOf(schema: Schema, value: JsonElement, findings: Findings) {
        val discriminator = schema["discriminator"] as? JsonObject
        if (discriminator == null) {
            if (schema.all("oneOf").count { fits(it, value) } != 1) findings.keyword("oneOf")
            return
        }
        val chosen = ((value as? JsonObject)?.get(discriminator.getValue("propertyName").text)).textOrNull()
        val branch = chosen?.let { (discriminator.getValue("mapping") as JsonObject)[it] } ?: return
        judge(resolve(branch.text, schema.file), value, findings)
    }

    private fun checkObject(schema: Schema, keyword: String, argument: JsonElement, value: JsonObject, findings: Findings) {
        when (keyword) {
            "properties" -> for ((name, member) in value) schema.property(name)?.let { judge(it, member, findings.below(name)) }
            "required" -> (argument as JsonArray).map { it.text }.filter { it !in value }.forEach { findings.keyword(keyword, it) }
            "additionalProperties" -> {
                val others = value.keys.filter { schema.property(it) == null }
                when {
                    argument is JsonObject -> others.forEach { judge(Schema(argument, schema.file), value.getValue(it), findings.below(it)) }
                    argument.text == "false" -> others.forEach { findings.keyword(keyword, it) }
                }
            }
            "propertyNames" -> value.keys.forEach { judge(schema.sub(keyword)!!, JsonPrimitive(it), findings) }
            "minProperties" -> if (value.size < argument.count) findings.keyword(keyword)
            "dependentRequired" -> for ((name, needed) in argument as JsonObject) {
                if (name in value) (needed as JsonArray).map { it.text }.filter { it !in value }.forEach { findings.keyword(keyword, it) }
            }
            "dependentSchemas" -> for ((name, dependent) in argument as JsonObject) if (name in value) judge(Schema(dependent, schema.file), value, findings)
            else -> checkKnown(keyword)
        }
    }

    private fun checkArray(schema: Schema, keyword: String, argument: JsonElement, value: JsonArray, findings: Findings) {
        when (keyword) {
            "prefixItems" -> schema.all(keyword).zip(value).forEachIndexed { index, (each, element) -> judge(each, element, findings.below("$index")) }
            "items" -> {
                val before = schema.all("prefixItems").size
                val rest = value.withIndex().drop(before)
                if (argument is JsonObject) {
                    rest.forEach { (index, element) -> judge(Schema(argument, schema.file), element, findings.below("$index")) }
                } else if (argument.text == "false" && rest.isNotEmpty()) {
                    findings.keyword(keyword)
                }
            }
            "minItems" -> if (value.size < argument.count) findings.keyword(keyword)
            "maxItems" -> if (value.size > argument.count) findings.keyword(keyword)
            "uniqueItems" -> if (value.mapTo(HashSet(), ::canonical).size != value.size) findings.keyword(keyword)
            else -> checkKnown(keyword)
        }
    }

    private fun checkPrimitive(keyword: String, argument: JsonElement, value: JsonPrimitive, findings: Findings) {
        val text = value.textOrNull()
        when (keyword) {
            "pattern" -> if (text != null && !matches(argument.text, text)) findings.keyword(keyword)
            "minLength" -> if (text != null && text.codePointCount(0, text.length) < argument.count) findings.keyword(keyword)
            "maxLength" -> if (text != null && text.codePointCount(0, text.length) > argument.count) findings.keyword(keyword)
            "minimum" -> if (value.isNumber && value.number < (argument as JsonPrimitive).number) findings.keyword(keyword)
            "maximum" -> if (value.isNumber && value.number > (argument as JsonPrimitive).number) findings.keyword(keyword)
            else -> checkKnown(keyword)
        }
    }

    /** A keyword of another type of value has nothing to say of this one; one nobody wrote a check for must not pass as such. */
    private fun checkKnown(keyword: String) = check(keyword in OF_ONE_TYPE) { "no check is written for the keyword $keyword" }

    private fun isOfType(value: JsonElement, type: String): Boolean = when (type) {
        "object" -> value is JsonObject
        "array" -> value is JsonArray
        "string" -> value is JsonPrimitive && value.isString
        "boolean" -> value is JsonPrimitive && value.isBoolean
        "integer" -> value is JsonPrimitive && value.isWholeNumber
        "number" -> value is JsonPrimitive && value.isNumber
        "null" -> value is JsonNull
        else -> error("$type is no type of JSON Schema")
    }

    /** Every name and text is NFC (U2), but the text of a member whose name ends in _raw, which is what was received. */
    private fun checkNfc(value: JsonElement, findings: Findings) {
        when (value) {
            is JsonObject -> for ((name, member) in value) {
                val below = findings.below(name)
                if (!isNfc(name)) below.rule("nfc")
                if (!(name.endsWith("_raw") && member.textOrNull() != null)) checkNfc(member, below)
            }
            is JsonArray -> value.forEachIndexed { index, element -> checkNfc(element, findings.below("$index")) }
            is JsonPrimitive -> if (value.isString && !isNfc(value.content)) findings.rule("nfc")
        }
    }

    private fun isNfc(text: String): Boolean = Normalizer.isNormalized(text, Normalizer.Form.NFC)

    private val JsonElement.count: Int get() = (this as JsonPrimitive).content.toInt()

    /** Whether [judge] has an answer for the keyword. */
    fun knows(keyword: String): Boolean = keyword in NOTHING_TO_CHECK || keyword in OF_ANY_TYPE || keyword in OF_ONE_TYPE || keyword in ContractRules.BY_KEYWORD

    private val OF_ANY_TYPE = setOf("\$ref", "allOf", "anyOf", "oneOf", "not", "if", "const", "enum", "type")

    private val NOTHING_TO_CHECK = setOf(
        "\$schema", "\$id", "\$defs", "title", "description", "examples", "discriminator", "then", "else",
        "x-owner", "x-text", "x-open", "x-set-targets", "x-set-edits",
    )

    private val OF_ONE_TYPE = setOf(
        "properties", "required", "additionalProperties", "propertyNames", "minProperties", "dependentRequired", "dependentSchemas",
        "prefixItems", "items", "minItems", "maxItems", "uniqueItems", "pattern", "minLength", "maxLength", "minimum", "maximum",
    )
}

/** The text of a string, or of a literal, in a schema. */
internal val JsonElement.text: String get() = (this as JsonPrimitive).content
