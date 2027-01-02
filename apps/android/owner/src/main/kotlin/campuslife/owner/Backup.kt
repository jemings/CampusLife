package campuslife.owner

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A row of the owner as a backup holds it: of entity_cache, or of tombstone where [data] is null. [data] is canonical JSON, and
 * [contentSha256] what created_content has of it.
 */
class BackedRow(val entity: String, val id: String, val rev: Long, val data: String?, val purgedAt: String?, val contentSha256: String?)

/** All of the owner's tables that goes into a backup, read at one moment. */
class Moment(val hubId: String, val epoch: String, val changeSeq: Long, val rows: List<BackedRow>)

/** What the manifest says that the owner's tables do not: [backedUpAt] is when they were read, [madeRepositoryId] the repository's number if the app made it. */
class Said(val deviceName: String, val backedUpAt: String, val madeRepositoryId: Long?)

/** The rows were not read whole or the database is not sound: a backup of them would be refused as it is restored. */
class Unsound(what: String) : Exception(what)

/**
 * The files of a backup (packages/api-contracts/backup/README.md) and the git objects they are.
 *
 * @throws Unsound when a reader would refuse them
 */
class BackupFiles(moment: Moment, said: Said) {
    val manifest: ByteArray = manifestOf(moment, said).let { manifest ->
        Contract.violations("backup/manifest", manifest).firstOrNull()?.let { throw Unsound("the manifest: $it") }
        canonical(manifest).encodeToByteArray()
    }

    /** The text of each row by its path. */
    private val rows: Map<String, ByteArray> = HashMap<String, ByteArray>(moment.rows.size * 2).also { files ->
        for (row in moment.rows) files[pathOf(row.entity, row.id)] = fileOf(row)
        checkWhole(moment, files.size)
    }
    private val folders = foldersOf(rows + (BackupShape.MANIFEST to manifest))

    /** How many rows there are. */
    val count: Int get() = rows.size

    /** What the app's own folder holds of a backup. */
    val top: Map<String, GitEntry> get() = folders.getValue(BackupShape.FOLDER)

    /** The sha of the folder of the rows; null where there is no row, and so no folder. */
    val rowsTree: String? get() = top[BackupShape.ROWS]?.sha

    internal fun folder(path: String): Map<String, GitEntry> = folders[path].orEmpty()

    internal fun textOf(path: String): ByteArray = if (path == BackupShape.MANIFEST) manifest else rows.getValue(path)

    private fun checkWhole(moment: Moment, files: Int) {
        val rows = moment.rows
        if (files != rows.size) throw Unsound("${rows.size} rows are of $files ids")
        if (rows.mapTo(HashSet()) { it.rev }.size != rows.size) throw Unsound("two rows have one rev")
        val last = rows.maxOfOrNull { it.rev } ?: 0
        if (last != moment.changeSeq) throw Unsound("the last rev is $last, and change_seq ${moment.changeSeq}")
        rows.firstOrNull { it.contentSha256 == null && it.entity in CREATED }?.let { throw Unsound("created_content has no ${it.entity} ${it.id}") }
    }

    private fun fileOf(row: BackedRow): ByteArray {
        val text = StringBuilder((row.data?.length ?: 0) + 300).append('{')
        row.contentSha256?.let { text.append("\"content_sha256\":\"").append(it).append("\",") }
        row.data?.let { text.append("\"data\":").append(it).append(',') }
        text.append("\"deleted\":").append(row.data == null).append(",\"entity\":\"").append(row.entity).append("\",\"id\":")
        text.writeQuoted(row.id)
        row.purgedAt?.let { text.append(",\"purged_at\":\"").append(it).append('"') }
        val bytes = text.append(",\"rev\":").append(row.rev).append('}').toString().encodeToByteArray()
        if (bytes.size > BackupShape.ROW_BYTES) throw Unsound("${row.entity} ${row.id} has ${bytes.size} bytes")
        return bytes
    }

    private fun manifestOf(moment: Moment, said: Said): JsonObject = buildJsonObject {
        put("format", BackupShape.FORMAT)
        put("hub_id", moment.hubId)
        put("epoch", moment.epoch)
        put("change_seq", moment.changeSeq)
        put("rows", moment.rows.size)
        put("backed_up_at", said.backedUpAt)
        put("device_name", said.deviceName)
        said.madeRepositoryId?.let { put("made_repository_id", it) }
    }

    private companion object {
        /** The entities whose created_content schemas/backup/row.json requires, deleted or not. */
        val CREATED = setOf("capture", "item", "tag", "recall")
    }
}

/** Where a backup is in a repository, and its limits (limits.json). */
object BackupShape {
    const val FORMAT = 1L

    /** The app's own folder. Nothing outside it is written. */
    const val FOLDER = "campuslife"
    const val MANIFEST_NAME = "backup.json"
    const val MANIFEST = "$FOLDER/$MANIFEST_NAME"

    /** The name of the folder of the rows within [FOLDER]. */
    const val ROWS = "rows"
    const val MANIFEST_BYTES = 10_000
    const val ROW_BYTES = 2_002_000
    const val TREE_ENTRIES = 500
    const val TREE_BYTES = 1_000_000
}

/** Where the file of a row is: named by the sha256 of its id, whatever the entity. */
internal fun pathOf(entity: String, id: String): String =
    sha256Hex(id).let { name -> "${BackupShape.FOLDER}/${BackupShape.ROWS}/$entity/${name.take(2)}/$name.json" }

/** What a manifest says, as it was read from a repository. */
class Manifest internal constructor(private val said: JsonObject) {
    val epoch: String get() = said.getValue("epoch").text
    val changeSeq: Long get() = said.getValue("change_seq").text.toLong()
    val rows: Long get() = said.getValue("rows").text.toLong()
    val backedUpAt: String get() = said.getValue("backed_up_at").text
    val madeRepositoryId: Long? get() = said["made_repository_id"]?.text?.toLong()

    /** Whether it says all that [ours] does, whatever it says of when and by which phone. */
    internal fun saysAllOf(ours: JsonObject): Boolean = ours.all { (name, value) -> name in OF_THE_MOMENT || sameValue(value, said[name]) }

    private companion object {
        val OF_THE_MOMENT = setOf("backed_up_at", "device_name")
    }
}

/** A commit that a backup is to follow: what the app's folder holds in it, [top], and the [manifest] there. */
class Head(val top: Map<String, GitEntry>, private val manifest: ManifestFile?, internal val listing: GitListing) {
    class ManifestFile(val size: Long, val read: () -> ByteArray)

    internal val hasRows: Boolean get() = top[BackupShape.ROWS]?.isFolder == true

    /** There is nothing of a backup in this commit, whoever's. */
    val isNew: Boolean get() = backup == Backup.None && !hasRows

    /** What is known of a backup in this commit. */
    sealed interface Backup {
        data object None : Backup

        class Said(val manifest: Manifest) : Backup

        /** A newer app made it, or its manifest is longer than any may be. */
        data object Newer : Backup

        data object Unreadable : Backup
    }

    val backup: Backup by lazy {
        when {
            manifest == null -> Backup.None
            manifest.size > BackupShape.MANIFEST_BYTES -> Backup.Newer
            else -> manifest.read().let { bytes -> if (bytes.size > BackupShape.MANIFEST_BYTES) Backup.Newer else read(bytes) }
        }
    }

    private fun read(bytes: ByteArray): Backup {
        val said = try {
            readStrictly(bytes.decodeToString(throwOnInvalidSequence = true)) as? JsonObject
        } catch (_: CharacterCodingException) {
            null
        } ?: return Backup.Unreadable
        val format = (said["format"] as? JsonPrimitive)?.takeIf { it.isWholeNumber }
        return when {
            format != null && format.number > BackupShape.FORMAT.toBigDecimal() -> Backup.Newer
            Contract.violations("backup/manifest", said).isNotEmpty() -> Backup.Unreadable
            else -> Backup.Said(Manifest(said))
        }
    }
}

/** Why the user is asked before a commit is written over. */
enum class Question {
    /** Another phone wrote the backup. */
    ANOTHER_PHONE,

    /** The backup has rows that this phone has not. */
    BEHIND,

    /** There is a backup, and nothing can be read of whose it is. */
    UNREADABLE_HEAD,
}

/** What the next commit is. */
sealed interface Next {
    /** The head holds these very rows. */
    data object Nothing : Next

    /** The text of each file that is written by its path, null for one that goes. Those come first, as one may stand where a folder is to be. */
    class Commit(val changes: Map<String, ByteArray?>) : Next

    data class Ask(val question: Question) : Next

    /** A newer app has to go on with this backup. */
    data object NewerFormat : Next
}

/**
 * What makes the rows of [head] those of [files]. [chosen] is that this phone may write over this very commit whatever is in it:
 * the user was asked about it, or the phone was restored from it.
 */
fun nextBackup(head: Head, files: BackupFiles, chosen: Boolean): Next {
    val backup = head.backup
    val there = (backup as? Head.Backup.Said)?.manifest
    val ours = rowJson(files.manifest.decodeToString())
    if (backup == Head.Backup.Newer) return Next.NewerFormat
    if (!chosen) {
        when {
            there != null && there.epoch != ours.getValue("epoch").text -> return Next.Ask(Question.ANOTHER_PHONE)
            there != null && there.changeSeq > ours.getValue("change_seq").text.toLong() -> return Next.Ask(Question.BEHIND)
            there == null && (backup == Head.Backup.Unreadable || head.hasRows) -> return Next.Ask(Question.UNREADABLE_HEAD)
        }
    }
    val changes = changes(head.top, head.listing, files)
    if (there != null && !chosen && changes.any { (path, text) -> text == null && ROW_PATH.matches(path) }) return Next.Ask(Question.BEHIND)
    if (changes.isEmpty() && there != null && there.saysAllOf(ours)) return Next.Nothing
    return Next.Commit(withManifest(changes, files))
}

/** [changes] of the rows, and the manifest, which goes with every commit. */
fun withManifest(changes: Map<String, ByteArray?>, files: BackupFiles): Map<String, ByteArray?> = changes + (BackupShape.MANIFEST to files.manifest)

/**
 * What makes the rows in the app's folder, which holds [top], those of [files]: what differs goes in, and what is no file of
 * theirs goes out, and that first. A folder of the same sha is not asked for.
 */
fun changes(top: Map<String, GitEntry>, listing: GitListing, files: BackupFiles): Map<String, ByteArray?> {
    val gone = LinkedHashMap<String, ByteArray?>()
    val come = LinkedHashMap<String, ByteArray?>()
    fun compare(path: String, there: GitEntry?, here: GitEntry?) {
        if (there == here) return
        val held = if (there?.isFolder == true) listing.of(path, there.sha) else emptyMap()
        val holds = if (here?.isFolder == true) files.folder(path) else emptyMap()
        for (name in (held.keys + holds.keys).sortedWith(BY_CODE_POINT)) compare("$path/$name", held[name], holds[name])
        if (here?.isFolder == false) come[path] = files.textOf(path) else if (there?.isFolder == false) gone[path] = null
    }
    compare("${BackupShape.FOLDER}/${BackupShape.ROWS}", top[BackupShape.ROWS], files.top[BackupShape.ROWS])
    return gone + come
}

/** The path of a row, whoever has it. */
private val ROW_PATH = Regex("""campuslife/rows/[a-z][a-z_]{0,63}/([0-9a-f]{2})/\1[0-9a-f]{62}\.json""")
