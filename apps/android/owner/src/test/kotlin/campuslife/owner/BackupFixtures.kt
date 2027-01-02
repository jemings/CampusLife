package campuslife.owner

import java.io.File
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** What the next commit is asked of, in the form of packages/api-contracts/backup/fixtures/next. */
internal class NextCase(val name: String, private val case: JsonObject) {
    private val store = case.getValue("store") as JsonObject
    private val manifest = case.getValue("manifest") as JsonObject
    private val head = filesOf(case.getValue("head") as JsonObject)

    /** What is answered otherwise than the case says; null when nothing is. */
    fun difference(): String? {
        val files = BackupFiles(momentOf(store, manifest), saidOf(manifest))
        val folders = foldersOf(head)
        val top = folders["campuslife"].orEmpty()
        val file = head[BackupShape.MANIFEST]?.let { text -> Head.ManifestFile(text.size.toLong()) { text } }
        val next = nextBackup(Head(top, file) { path, _ -> folders.getValue(path) }, files, chosen = case["commit"] == case["over"] && case["over"] !is JsonNull)
        val reason = when (next) {
            is Next.Ask -> next.question.name.lowercase()
            Next.NewerFormat -> "newer_format"
            is Next.Commit, Next.Nothing -> null
        }
        val expected = case["reason"]?.text
        if (reason != expected) return "$name: $reason and not $expected"
        if (expected != null) return null
        val sent = (next as? Next.Commit)?.changes?.map { (path, text) -> path to text?.decodeToString() }
        val due = (case.getValue("sent") as? JsonObject)?.map { (path, text) -> path to text.textOrNull() }
        if (sent != due) return "$name sends\n  ${sent?.joinToString("\n  ")}\nand not\n  ${due?.joinToString("\n  ")}"
        val bundles = Bundles((next as? Next.Commit)?.changes.orEmpty()).let { all -> generateSequence { all.next()?.size?.also { all.went() } }.toList() }
        (case["bundles"] as? JsonArray)?.map { it.text.toInt() }?.let { if (it != bundles) return "$name is sent in $bundles and not $it" }
        val tree = case.getValue("rows_tree").textOrNull()
        return if (files.rowsTree == tree) null else "$name: the rows are ${files.rowsTree} and not $tree"
    }
}

internal fun backupFixtures(kind: String): List<Pair<String, JsonObject>> {
    val root = File(checkNotNull(System.getProperty("campuslife.backup.fixtures")) { "the build sets campuslife.backup.fixtures" }, kind)
    return root.listFiles().orEmpty().sorted().map { it.nameWithoutExtension to rowJson(it.readText()) }
}

/** The files of a tree: each a text, or pieces of one that are there so many times. */
internal fun filesOf(said: JsonObject): Map<String, ByteArray> = said.mapValues { (_, file) ->
    val text = if (file is JsonArray) file.joinToString("") { piece -> (piece as JsonObject).let { it.getValue("text").text.repeat(it["times"]?.text?.toInt() ?: 1) } } else file.text
    text.encodeToByteArray()
}

internal fun momentOf(store: JsonObject, manifest: JsonObject): Moment {
    fun rows(table: String) = (store.getValue(table) as JsonArray).map { it as JsonObject }
    val created = rows("created_content").associate { it.ref to it.getValue("content_sha256").text }
    return Moment(
        manifest.getValue("hub_id").text,
        manifest.getValue("epoch").text,
        store.getValue("change_seq").text.toLong(),
        rows("entity_cache").map { it.row(created, canonical(it.getValue("data"))) } + rows("tombstone").map { it.row(created, null) },
    )
}

internal fun saidOf(manifest: JsonObject) =
    Said(manifest.getValue("device_name").text, manifest.getValue("backed_up_at").text, manifest["made_repository_id"]?.text?.toLong())

private val JsonObject.ref get() = getValue("entity").text to getValue("id").text

private fun JsonObject.row(created: Map<Pair<String, String>, String>, data: String?) =
    BackedRow(ref.first, ref.second, (getValue("rev") as JsonPrimitive).content.toLong(), data, this["purged_at"].textOrNull(), created[ref])
