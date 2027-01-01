package campuslife.owner

import java.io.File
import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/**
 * One question the Hub answered (packages/api-contracts, HARNESS.md "주인 기기 vector"), to be answered here from what it
 * holds alone: a file of owner/vectors, or a line the generator wrote.
 */
class OwnerVector(val name: String, val operation: String, private val vector: JsonObject) {
    val about: String get() = text("about")

    /** What the Hub said, in a word: the type of a file, null when it is refused, or whether a purge was. */
    val answer: String? get() = textOrNull(if (operation in PURGES) "result" else "detected_mime")

    /** What this module answers otherwise than the Hub, a line for each difference; none when it answers the same. */
    fun differences(newStore: () -> SeededStore): List<String> = when (operation) {
        "apply" -> applied(newStore())
        in PURGES -> purged(newStore())
        "expire" -> expired(newStore())
        "media_type" -> compare("detected_mime", mediaType(FileOf(bytes), textOrNull("original_filename"), textOrNull("declared_mime")).asJson())
        "canonical_json" -> canonicalJson(text("json")).let { compare("canonical", it.asJson()) + compare("sha256", sha256Hex(it).asJson()) }
        else -> listOf("no operation $operation")
    }

    private fun applied(store: SeededStore): List<String> {
        val answered = vector.getValue("answered").jsonArray.map(::answeredBefore)
        store.load(stateOf(vector.getValue("before").jsonObject, answered))
        val results = compare("results", results(store))
        val after = vector.getValue("after").jsonObject
        return results + compareRows(after, store.state()) + compareAnswers(after, store.state()) +
            contentOfWhatIsGone(store.state())
    }

    /** A case of the generator applies a batch first, so that the purge finds an Outbox. A vector of the contract has none. */
    private fun purged(store: SeededStore): List<String> {
        store.load(stateOf(vector.getValue("before").jsonObject, emptyList()))
        val batch = vector["batch"]?.let { compare("results", results(store)) }
        val purge = if (operation == "purge_capture") owner(store).purgeCapture(text("capture_id")) else purgedBlob(store)
        val removed = (purge as? Purge.Purged)?.removedBlobs.orEmpty()
        val after = vector.getValue("after").jsonObject
        return batch.orEmpty() + compare("result", JsonPrimitive(if (purge is Purge.Purged) "purged" else "refused")) +
            compare("removed_blobs", JsonArray(removed.map(::JsonPrimitive))) + compareRows(after, store.state()) +
            (if (batch == null) emptyList() else compare("why", (purge as? Purge.Refused)?.why?.name?.lowercase().asJson()) + compareAnswers(after, store.state())) +
            contentOfWhatIsGone(store.state())
    }

    private fun purgedBlob(store: SeededStore): Purge {
        val asked = vector.getValue("purge").jsonObject
        val items = asked.getValue("item_ids").jsonArray.map { it.jsonPrimitive.content }.toSet()
        return owner(store).purge(asked.getValue("blob_sha256").jsonPrimitive.content, items)
    }

    /** As a purge, a case of the generator has a batch, which came at an earlier time. */
    private fun expired(store: SeededStore): List<String> {
        store.load(stateOf(vector.getValue("before").jsonObject, emptyList()))
        val batch = vector["batch"]?.let { compare("results", results(store, now = "applied_at")) }
        val chosen = vector["item_ids"]?.jsonArray?.map { it.jsonPrimitive.content }?.toSet()
        val items = if (chosen == null) owner(store).expireTrash(writtenUpTo = Long.MAX_VALUE) else owner(store).letGo(chosen)
        val after = vector.getValue("after").jsonObject
        return batch.orEmpty() + compare("expired", JsonArray(items.map(::JsonPrimitive))) + compareRows(after, store.state()) +
            (if (batch == null) emptyList() else compareAnswers(after, store.state())) + contentOfWhatIsGone(store.state())
    }

    private fun results(store: SeededStore, now: String = "now"): JsonElement =
        JsonArray(owner(store, now).apply(vector.getValue("batch").jsonArray.map(JsonElement::toString), text("device_id")).map(Json::parseToJsonElement))

    private fun compareAnswers(after: JsonObject, actual: OwnerState): List<String> =
        compareSets("answered", after.getValue("answered").jsonArray.toList(), actual.answered.map { Json.parseToJsonElement(it.result) })

    private fun owner(store: OwnerStore, now: String = "now"): Owner {
        val stored = vector["stored_blobs"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content }.toSet()
        return Owner(store, { Instant.parse(text(now)) }, stored::contains)
    }

    /** A vector has the answer alone; what was sent for it is not known, and a duplicate does not ask. */
    private fun answeredBefore(result: JsonElement) =
        AnsweredMutation(result.jsonObject.getValue("mutation_id").jsonPrimitive.content, "", "", "", "{}", result.toString())

    private fun stateOf(rows: JsonObject, answered: List<AnsweredMutation>) = OwnerState(
        rows.getValue("change_seq").jsonPrimitive.long,
        rows.table("entity_cache") { Row(refOf(it), it.getValue("rev").jsonPrimitive.long, canonicalJson(it.getValue("data").toString())) },
        rows.table("tombstone") { Tombstone(refOf(it), it.getValue("rev").jsonPrimitive.long, it.getValue("purged_at").jsonPrimitive.contentOrNull) },
        rows.table("created_content") { CreatedContent(refOf(it), it.getValue("content_sha256").jsonPrimitive.content) },
        answered,
    )

    private fun <T> JsonObject.table(name: String, read: (JsonObject) -> T): List<T> = getValue(name).jsonArray.map { read(it.jsonObject) }

    private fun refOf(row: JsonObject): Ref {
        val entity = row.getValue("entity").jsonPrimitive.content
        return Ref(checkNotNull(Entity.ofWire(entity)) { "no entity $entity" }, row.getValue("id").jsonPrimitive.content)
    }

    private fun compareRows(expected: JsonObject, actual: OwnerState): List<String> {
        val said = stateOf(expected, emptyList())
        return listOfNotNull("change_seq: ${actual.changeSeq}, and the Hub has ${said.changeSeq}".takeIf { actual.changeSeq != said.changeSeq }) +
            compareSets("entity_cache", said.rows, actual.rows) + compareSets("tombstone", said.tombstones, actual.tombstones) +
            compareSets("created_content", said.created, actual.created)
    }

    private fun compare(member: String, actual: JsonElement): List<String> {
        val expected = vector.getValue(member)
        return if (canonicalJson(expected.toString()) == canonicalJson(actual.toString())) emptyList() else listOf("$member: $actual, and the Hub says $expected")
    }

    /** In no order; each row's data is canonical JSON on both sides, so equal text is equal JSON. */
    private fun compareSets(table: String, expected: List<Any>, actual: List<Any>): List<String> {
        fun counted(rows: List<Any>) = rows.map { if (it is JsonElement) canonicalJson(it.toString()) else it }.groupingBy { it }.eachCount()
        val (said, had) = counted(expected) to counted(actual)
        return said.filter { had[it.key] != it.value }.keys.map { "$table misses $it" } + had.filter { said[it.key] != it.value }.keys.map { "$table has $it" }
    }

    /** The file of a media_type vector. */
    val bytes: ByteArray get() = vector.getValue("bytes").jsonArray.map { it.jsonObject }.fold(ByteArray(0)) { bytes, part ->
        val once = part["text"]?.jsonPrimitive?.content?.toByteArray() ?: part.getValue("hex").jsonPrimitive.content.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val all = ByteArray(once.size * (part["times"]?.jsonPrimitive?.long?.toInt() ?: 1)) { once[it % once.size] }
        bytes + all
    }

    private class FileOf(private val bytes: ByteArray) : FileBytes {
        override val size: Long get() = bytes.size.toLong()

        override fun read(at: Long, count: Int): ByteArray {
            require(at >= 0 && count > 0 && at + count <= size) { "$count bytes at $at of a file of $size" }
            return bytes.copyOfRange(at.toInt(), at.toInt() + count)
        }
    }

    private fun text(member: String): String = vector.getValue(member).jsonPrimitive.content

    private fun textOrNull(member: String): String? = vector.getValue(member).jsonPrimitive.contentOrNull

    private fun String?.asJson(): JsonElement = this?.let(::JsonPrimitive) ?: JsonNull

    override fun toString(): String = "$operation/$name: $vector"

    companion object {
        private val PURGES = setOf("purge", "purge_capture")

        /** Every file of owner/vectors. */
        fun files(root: File): List<OwnerVector> = root.walk().filter { it.isFile }.sorted().map { file ->
            val (operation, name) = file.relativeTo(root).invariantSeparatorsPath.removeSuffix(".json").split('/', limit = 2)
            OwnerVector(name, operation, Json.parseToJsonElement(file.readText()).jsonObject)
        }.toList()

        /** Every line of the generator's files, `<operation>.jsonl`, one after another as they are too many to hold. */
        fun lines(directory: File): Sequence<OwnerVector> = directory.listFiles().orEmpty().sorted().asSequence().flatMap { file ->
            file.bufferedReader().lineSequence().map { line ->
                val vector = Json.parseToJsonElement(line).jsonObject
                OwnerVector(vector.getValue("about").jsonPrimitive.content, file.nameWithoutExtension, vector)
            }
        }
    }
}
