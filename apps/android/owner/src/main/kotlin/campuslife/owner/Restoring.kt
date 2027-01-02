package campuslife.owner

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Why a backup is not restored (packages/api-contracts/backup/README.md, "읽기"). */
enum class Refusal { NO_BACKUP, NEWER_FORMAT, BROKEN_MANIFEST, BROKEN_ROW, TOO_LARGE, WRONG_PATH, NEWER_ROW, NOT_WHOLE }

/** The backup is not whole at the file [path]: nothing of it is restored. */
class Refused(val why: Refusal, val path: String) : Exception("the backup is refused: $why")

/** A file of a commit: how long it is said to be, and its bytes once they are asked for. */
class StoredFile(val size: Long, val read: () -> ByteArray)

/**
 * What the manifest [file] says; null is that the commit has none.
 *
 * @throws Refused
 */
fun readManifest(file: StoredFile?): Manifest {
    fun refused(why: Refusal): Nothing = throw Refused(why, BackupShape.MANIFEST)
    if (file == null) refused(Refusal.NO_BACKUP)
    val said = jsonOf(file, BackupShape.MANIFEST_BYTES, BackupShape.MANIFEST, Refusal.BROKEN_MANIFEST)
    val format = ((said as? JsonObject)?.get("format") as? JsonPrimitive)?.takeIf { it.isWholeNumber }
    if (format != null && format.number > BackupShape.FORMAT.toBigDecimal()) refused(Refusal.NEWER_FORMAT)
    if (Contract.violations("backup/manifest", said).isNotEmpty()) refused(Refusal.BROKEN_MANIFEST)
    return Manifest(said as JsonObject)
}

/**
 * **The one place where what a repository holds becomes rows.** Reads the backup in [files], the files of one commit by their path, and
 * gives each of its rows to [take] once that is checked. Only its return says that they are all there are: after a [Refused] nothing of what
 * was given may be used.
 *
 * @throws Refused
 */
fun readBackup(files: Map<String, StoredFile>, take: (BackedRow) -> Unit): Manifest {
    val manifest = readManifest(files[BackupShape.MANIFEST])
    val revs = HashSet<Long>()
    for (path in files.keys.filter(::isOfRow).sortedWith(BY_CODE_POINT)) take(readRow(path, files.getValue(path), manifest.changeSeq).also { revs += it.rev })
    val count = files.keys.count(::isOfRow)
    val isWhole = count.toLong() == manifest.rows && revs.size == count && (revs.maxOrNull() ?: 0) == manifest.changeSeq
    if (!isWhole) throw Refused(Refusal.NOT_WHOLE, BackupShape.MANIFEST)
    return manifest
}

/**
 * Whether this app can change what [row] says. An Item that a newer app gave a field this one does not know is shown and deleted here,
 * and every change of it is refused.
 */
fun canBeChanged(row: BackedRow): Boolean {
    val data = row.data?.takeIf { row.entity == Entity.ITEM.wire } ?: return true
    return couldBeCreated(rowJson(data), row.id)
}

/** Whether a row has to be at [path]. Everything else in a commit is passed over. */
fun isOfRow(path: String): Boolean = path.startsWith("${BackupShape.FOLDER}/${BackupShape.ROWS}/") && path.endsWith(".json")

private fun readRow(path: String, file: StoredFile, changeSeq: Long): BackedRow {
    fun refused(why: Refusal): Nothing = throw Refused(why, path)
    val row = jsonOf(file, BackupShape.ROW_BYTES, path, Refusal.BROKEN_ROW)
    if (Contract.violations("backup/row", row).isNotEmpty()) refused(Refusal.BROKEN_ROW)
    row as JsonObject
    val isDeleted = row.getValue("deleted").text == "true"
    val held = row["data"]
    val data = held?.let(::canonical)
    if (data != null && data.encodeToByteArray().size > BackupShape.DATA_BYTES) refused(Refusal.TOO_LARGE)
    if (!isDeleted) {
        held as JsonObject
        if (!sameValue(held["id"], row["id"]) || "rev" in held && !sameValue(held["rev"], row["rev"])) refused(Refusal.BROKEN_ROW)
    }
    val entity = row.getValue("entity").text
    val id = row.getValue("id").text
    if (path != pathOf(entity, id)) refused(Refusal.WRONG_PATH)
    val rev = row.getValue("rev").text.toLong()
    if (rev > changeSeq) refused(Refusal.NEWER_ROW)
    return BackedRow(entity, id, rev, data.takeUnless { isDeleted }, row["purged_at"]?.text, row["content_sha256"]?.text)
}

/** The JSON of [file], which is refused as [broken] when it is none. */
private fun jsonOf(file: StoredFile, limit: Int, path: String, broken: Refusal): JsonElement {
    if (file.size > limit) throw Refused(Refusal.TOO_LARGE, path)
    val bytes = file.read()
    if (bytes.size > limit) throw Refused(Refusal.TOO_LARGE, path)
    val text = try {
        bytes.decodeToString(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        null
    }
    return text?.let(::readStrictly) ?: throw Refused(broken, path)
}
