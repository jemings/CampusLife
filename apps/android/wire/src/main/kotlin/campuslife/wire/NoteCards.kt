package campuslife.wire

import java.text.Normalizer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * What a block of an AI note makes a card of, and which blocks have their card (#236 decisions 2 and 4; HARNESS "cards
 * vector"): the Hub's rule, so that a card made on one device is known on every other. The blocks and the cards are the
 * JSON the Hub sent.
 */
object NoteCards {
    /**
     * The data of the create of a card of [block] of the note [artifactId], null for a block that makes none. A
     * question's card claims no answer: the note gives none.
     */
    fun dataOf(block: JsonObject, artifactId: String, courseId: String?): ItemData? {
        val id = block.text("id") ?: return null
        val front = kept(block.text("text"))
        val quiz = (block["payload"] as? JsonObject)?.takeIf { block.text("block_type") == "quiz" }
        val mcq = quiz?.let(::mcqOf)
        if (front.isEmpty() || (mcq == null && block.text("block_type") != "question")) return null
        val refs = (block["refs"] as? JsonArray).orEmpty()
        val fields = buildMap<String, JsonElement> {
            put("forked_from_artifact", JsonPrimitive(artifactId))
            put("forked_from_block", JsonPrimitive(id))
            if (courseId != null) put("course_id", JsonPrimitive(courseId))
            if (refs.isNotEmpty()) {
                put("refs", JsonArray(listOf(JsonObject(mapOf("key" to JsonPrimitive("1"), "locators" to JsonArray(refs))))))
            }
            if (mcq != null) put("mcq", mcq)
        }
        val explanation = kept(quiz?.takeIf { mcq != null }?.text("explanation"))
        return ItemData(ItemKind.FLASHCARD, front, body = explanation.ifEmpty { null }, fields = JsonObject(fields))
    }

    /**
     * The ids of [blocks] that have a card in [cards], in their order: one out of the trash, of the note [artifactId],
     * made of a block of the same question, whatever it was edited into since. A card that names no block, as one made
     * before cards did, is judged by the question it holds now.
     */
    fun madeOf(blocks: List<JsonObject>, artifactId: String, cards: List<JsonObject>): Set<String> {
        val questions = LinkedHashMap<String, Question>()
        for (block in blocks) {
            val data = dataOf(block, artifactId, courseId = null) ?: continue
            questions[block.text("id") ?: continue] = questionOf(data.title, data.fields)
        }
        val asked = HashSet<Question>()
        for (card in cards) {
            val fields = card["fields"] as? JsonObject ?: continue
            if (card.text("kind") != ItemKind.FLASHCARD.value || fields.text("forked_from_artifact") != artifactId) continue
            if ((card["deleted_at"] ?: JsonNull) != JsonNull) continue
            val block = fields.text("forked_from_block")
            val question = if (block == null) questionOf(card.text("title").orEmpty(), fields) else questions[block]
            if (question != null) asked += question
        }
        return questions.filterValues { it in asked }.keys
    }
}

/** What makes two cards of one note the same: the question, with its choices and its answer. */
private data class Question(val front: String, val choices: List<String>?, val answer: Long?)

private fun questionOf(front: String, fields: JsonObject): Question {
    val mcq = fields["mcq"] as? JsonObject ?: return Question(front, null, null)
    return Question(front, (mcq["choices"] as? JsonArray).orEmpty().map { (it as? JsonPrimitive)?.content.orEmpty() }, mcq.integer("answer"))
}

/** The mcq of a quiz's payload, null when it has no two choices that are text, or no answer among them. */
private fun mcqOf(payload: JsonObject): JsonObject? {
    val choices = (payload["choices"] as? JsonArray ?: return null).map { choice -> kept((choice as? JsonPrimitive)?.takeIf { it.isString }?.content) }
    val answer = payload.integer("answer") ?: return null
    if (choices.size < 2 || choices.any { it.isEmpty() } || answer !in 0L until choices.size.toLong()) return null
    return JsonObject(mapOf("choices" to JsonArray(choices.map { JsonPrimitive(it) }), "answer" to JsonPrimitive(answer)))
}

/** A model's [text] as a card keeps it: without the footnote marks the model wrote, NFC with LF line ends, and no white space at its ends. */
private fun kept(text: String?): String {
    val unmarked = text.orEmpty().replace(FOOTNOTE, "").replace("[^", "[ ^")
    return Normalizer.normalize(unmarked.replace("\r\n", "\n").replace('\r', '\n'), Normalizer.Form.NFC).trim { it in WHITE_SPACE }
}

private val FOOTNOTE = Regex("""\[\^[^\]\[]*\]""")

/** What Python's str.strip takes off, which neither trim() nor Char.isWhitespace() does alike (HARNESS). */
private const val WHITE_SPACE =
    "\t\n\u000B\u000C\r\u001C\u001D\u001E\u001F \u0085\u00A0\u1680\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2007\u2008\u2009\u200A\u2028\u2029\u202F\u205F\u3000"
