package campuslife.owner

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The files of a commit and what the reference takes from them, in the form of packages/api-contracts/backup/fixtures/read and /refused. */
internal class ReadCase(val name: String, private val case: JsonObject) {
    /** What is answered otherwise than the case says; null when nothing is. */
    fun difference(): String? {
        val files = filesOf(case.getValue("files") as JsonObject)
        val refusal = refusalOf(stored(files))?.let { (why, path) -> "${why.name.lowercase()} $path" }
        val expected = case["reason"]?.let { "${it.text} ${case.getValue("path").text}" }
        if (refusal != expected) return "$name: $refusal and not $expected"
        if (expected != null) return null
        val (store, due) = canonical(restored(files)) to canonical(sorted(case.getValue("store") as JsonObject))
        if (store != due) return "$name gives\n  $store\nand not\n  $due"
        val repository = case["repository_id"]?.text?.toLong() ?: return null
        val isMade = readManifest(stored(files)[BackupShape.MANIFEST]).madeRepositoryId == repository
        return if (isMade == (case.getValue("made_by_app").text == "true")) null else "$name: made by the app: $isMade"
    }

    private fun sorted(store: JsonObject) = JsonObject(store.mapValues { (table, rows) -> if (table == "created_content") JsonArray((rows as JsonArray).sortedWith(BY_REF)) else rows })
}

private val BY_REF = compareBy<JsonElement>({ (it as JsonObject).getValue("entity").text }, { (it as JsonObject).getValue("id").text })

internal fun stored(files: Map<String, ByteArray>): Map<String, StoredFile> = files.mapValues { (_, text) -> StoredFile(text.size.toLong()) { text } }

internal fun refusalOf(files: Map<String, StoredFile>): Pair<Refusal, String>? = try {
    readBackup(files) {}
    null
} catch (refused: Refused) {
    refused.why to refused.path
}

/** The tables of an owner that [files] are restored into, as the reference says them. */
internal fun restored(files: Map<String, ByteArray>): JsonObject {
    val rows = mutableListOf<BackedRow>()
    val manifest = readBackup(stored(files)) { rows += it }
    fun BackedRow.said(vararg more: Pair<String, JsonElement>) = JsonObject(mapOf("entity" to JsonPrimitive(entity), "id" to JsonPrimitive(id)) + more)
    val (there, gone) = rows.sortedBy { it.rev }.partition { it.data != null }
    return JsonObject(
        mapOf(
            "change_seq" to JsonPrimitive(manifest.changeSeq),
            "entity_cache" to JsonArray(there.map { it.said("rev" to JsonPrimitive(it.rev), "data" to Json.parseToJsonElement(it.data!!)) }),
            "tombstone" to JsonArray(gone.map { row -> row.said("rev" to JsonPrimitive(row.rev), "purged_at" to (row.purgedAt?.let(::JsonPrimitive) ?: JsonNull)) }),
            "created_content" to JsonArray(rows.mapNotNull { row -> row.contentSha256?.let { row.said("content_sha256" to JsonPrimitive(it)) } }.sortedWith(BY_REF)),
        ),
    )
}
