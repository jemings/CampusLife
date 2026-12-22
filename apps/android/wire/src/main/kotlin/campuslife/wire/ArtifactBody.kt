package campuslife.wire

import java.io.InputStream
import java.nio.charset.CharacterCodingException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * artifact/body, the envelope of a lecture_note, a transcript and an extraction (D13, D37): the whole body read at once,
 * its blocks with their Locators and its warnings, which the Hub writes after the blocks. The open values (block type,
 * warning code, Locator kind) come as their names; members this build does not know are left behind. A body past
 * [MAX_BYTES] is not read: one cut short would lose its warnings.
 */
data class ArtifactBody(val blocks: List<Block>, val warnings: List<Warning>) {
    data class Block(
        val id: String,
        /** The block_type as the Hub named it, known or not. */
        val type: String,
        val text: String?,
        val payload: JsonObject?,
        /** Where the block rests; empty for a block with no evidence. */
        val refs: List<Locator>,
    ) {
        /** What a quiz block asks beside its [text]; null for a block of another type. */
        val quiz: Quiz? get() = if (type == "quiz") quiz(payload ?: JsonObject(emptyMap())) else null
    }

    /** A quiz as its payload gives it: [answer] is the index of the right one, null when it names none of [choices]. */
    data class Quiz(val choices: List<String>, val answer: Int?, val explanation: String?)

    data class Warning(
        /** The code as the Hub named it, known or not. */
        val code: String,
        /** The count its payload gives, when it gives an integer one. */
        val count: Long?,
    )

    companion object {
        const val MAX_BYTES = 1 shl 20

        /**
         * The body [input] holds, of which at most one byte past [MAX_BYTES] is read. Throws an IllegalArgumentException
         * for one past MAX_BYTES or one that is not an artifact/body, and passes on the IOException of [input].
         */
        fun read(input: InputStream): ArtifactBody {
            val bytes = input.readAtMost(MAX_BYTES + 1)
            if (bytes.size > MAX_BYTES) notABody("more than $MAX_BYTES bytes")
            val body = parsed(bytes) as? JsonObject ?: notABody("no object")
            val blocks = body["blocks"] as? JsonArray ?: notABody("no array of blocks")
            val warnings = body.optional("warnings") { it as? JsonArray }.orEmpty()
            return ArtifactBody(blocks.map(::block), warnings.map(::warning))
        }
    }
}

/** The arrays and objects a body may nest, as many as Foundation's reader allows: the JSON reader calls itself for each. */
private const val MAX_DEPTH = 512

private fun notABody(why: String): Nothing = throw SerializationException("not an artifact/body: $why")

private fun InputStream.readAtMost(limit: Int): ByteArray {
    val bytes = ByteArray(limit)
    var filled = 0
    while (filled < limit) {
        val count = read(bytes, filled, limit - filled)
        if (count < 0) break
        filled += count
    }
    return bytes.copyOf(filled)
}

private fun parsed(bytes: ByteArray): JsonElement {
    val text = try {
        bytes.decodeToString(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        notABody("its bytes are not UTF-8")
    }
    if (nestsPast(MAX_DEPTH, text)) notABody("nested past $MAX_DEPTH")
    return wireJson.parseToJsonElement(text)
}

private fun nestsPast(limit: Int, json: String): Boolean {
    var depth = 0
    var inString = false
    var escaped = false
    for (char in json) {
        when {
            escaped -> escaped = false
            inString -> when (char) {
                '\\' -> escaped = true
                '"' -> inString = false
            }
            char == '"' -> inString = true
            char == '[' || char == '{' -> if (++depth > limit) return true
            char == ']' || char == '}' -> depth--
        }
    }
    return false
}

private fun block(json: JsonElement): ArtifactBody.Block {
    val block = json as? JsonObject ?: notABody("a block that is not an object")
    val refs = block["refs"] as? JsonArray ?: notABody("a block without its refs")
    return ArtifactBody.Block(
        id = block.text("id") ?: notABody("a block without its id"),
        type = block.text("block_type") ?: notABody("a block without its block_type"),
        text = block.optional("text") { (it as? JsonPrimitive)?.takeIf { text -> text.isString }?.content },
        payload = block.optional("payload") { it as? JsonObject },
        refs = refs.map(::ref),
    )
}

private fun ref(json: JsonElement): Locator {
    val ref = json as? JsonObject ?: notABody("a ref that is not an object")
    if (ref.text("kind") == null) notABody("a ref without its kind")
    return Locator.read(ref)
}

private fun warning(json: JsonElement): ArtifactBody.Warning {
    val warning = json as? JsonObject ?: notABody("a warning that is not an object")
    return ArtifactBody.Warning(
        code = warning.text("code") ?: notABody("a warning without its code"),
        count = (warning["payload"] as? JsonObject)?.integer("count"),
    )
}

/** By the Hub's display rules (lecture_admin): only the choices that are text, and an answer only among them. */
private fun quiz(payload: JsonObject): ArtifactBody.Quiz {
    val choices = (payload["choices"] as? JsonArray).orEmpty()
        .filterIsInstance<JsonPrimitive>()
        .filter { it.isString }
        .map { it.content }
    return ArtifactBody.Quiz(
        choices = choices,
        answer = payload.integer("answer")?.takeIf { it in 0L until choices.size.toLong() }?.toInt(),
        explanation = payload.text("explanation"),
    )
}

/** The member [name] as [read] gives it, null when it is absent; one there that [read] cannot give is no body's. */
private fun <T : Any> JsonObject.optional(name: String, read: (JsonElement) -> T?): T? =
    get(name)?.let { read(it) ?: notABody("its $name is of another type") }

/** The member [name] when it is a JSON integer of 64 bits: not text, a fraction or an exponent. */
private fun JsonObject.integer(name: String): Long? =
    (get(name) as? JsonPrimitive)?.takeIf { !it.isString && JSON_INTEGER.matches(it.content) }?.content?.toLongOrNull()
