package campuslife.android.data

import android.util.Log
import campuslife.wire.AnnotationLayer
import campuslife.wire.Artifact
import campuslife.wire.ArtifactType
import campuslife.wire.Attachment
import campuslife.wire.AttachmentRole
import campuslife.wire.Capture
import campuslife.wire.EntityName
import campuslife.wire.Material
import campuslife.wire.wireJson
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * The shelf of materials (#76 decision 2): the file Attachments and the texts other apps shared, newest Capture first, each with the [Material] it opens as
 * [Material.of] picks it from the Artifacts and the handwriting there are. Read from entity_cache alone, so it needs no table.
 */
class MaterialShelf(private val db: CampusLifeDatabase) {
    /** A file Attachment, when its Capture was made ([createdAt], null when that Capture has no row), and what it opens. */
    data class Entry(val attachment: Attachment, val createdAt: Instant?, val material: Material)

    /** What the cache knows of a Blob: the [name] of the file it is or was made from, and its [mediaType]; null if none. */
    data class Named(val name: String?, val mediaType: String?)

    /** The shelf, again each time the cache changes; it is computed on [Dispatchers.IO]. */
    fun observe(): Flow<List<Entry>> = db.cache().observeMaterialRows().map(::shelfOf).flowOn(Dispatchers.IO)

    /**
     * What the cache knows of the Blob [sha256] a citation names (#76 PR3): a file's own Blob as that Attachment names
     * and types it; an Artifact's content as its type says (a rendition is a PDF, a web snapshot is what was fetched),
     * named after the Attachment whose Blob it was made from, whether or not it is that one's current Artifact. It
     * reads the database, so it runs off the main thread.
     */
    fun named(sha256: String): Named {
        attachmentOf(sha256)?.let { return Named(it.shownName, it.detectedMime ?: it.declaredMime) }
        val artifact = db.cache().holding(EntityName.ARTIFACT.value, sha256)
            .mapNotNull { row -> parse(row)?.let(::artifactOf) }
            .firstOrNull { it.contentBlob == sha256 } ?: return Named(null, null)
        val type = when (artifact.artifactType) {
            ArtifactType.RENDITION -> Material.PDF
            ArtifactType.WEB_SNAPSHOT -> artifact.fetched?.mediaType
            else -> null
        }
        val from = artifact.subjectRef.takeIf { it.startsWith(BLOB) }?.removePrefix(BLOB)
        return Named(from?.let(::attachmentOf)?.shownName, type)
    }

    /** Whether a row here names the Blob [sha256] as a file or as what was made of one, as the cache changes. */
    fun observeNamed(sha256: String): Flow<Boolean> = db.cache().observeNamed(sha256)

    /** A cached Attachment of the Blob [sha256], one with a name first. */
    private fun attachmentOf(sha256: String): Attachment? {
        val of = db.cache().holding(EntityName.ATTACHMENT.value, sha256)
            .mapNotNull { read(it, Attachment.serializer()) }
            .filter { it.blobSha256 == sha256 }
        return of.firstOrNull { it.shownName != null } ?: of.firstOrNull()
    }

    private fun artifactOf(json: JsonObject): Artifact? = try {
        Artifact.read(json)
    } catch (unreadable: IllegalArgumentException) {
        null
    }

    /** The files among [rows], with the Captures, the Artifacts of them and the layers on those that are there too. */
    internal fun shelfOf(rows: List<CachedRow>): List<Entry> {
        val made = rows.filter { it.entity == EntityName.CAPTURE.value }
            .mapNotNull { row -> read(row, Capture.serializer())?.let { it.id to it.createdAt } }
            .toMap()
        val artifacts = rows.filter { it.entity == EntityName.ARTIFACT.value }
            .mapNotNull { row -> parse(row) }
        val layers = Handwriting.layersIn(rows)
        return rows.filter { it.entity == EntityName.ATTACHMENT.value }
            .mapNotNull { row -> read(row, Attachment.serializer()) }
            .filter { it.role == AttachmentRole.FILE || it.role == AttachmentRole.TEXT }
            .map { Entry(it, made[it.captureId], materialOf(it, artifacts, layers)) }
            .sortedWith(compareByDescending<Entry, Instant?>(nullsFirst<Instant>()) { it.createdAt }.thenBy { it.attachment.id })
    }

    /** A current rendition this build cannot read counts as none: what the Attachment's type gives without one. */
    private fun materialOf(attachment: Attachment, artifacts: List<JsonObject>, layers: List<AnnotationLayer>): Material = try {
        Material.of(attachment, artifacts, layers)
    } catch (unreadable: IllegalArgumentException) {
        Log.w(TAG, "the current rendition of attachment ${attachment.id} cannot be read", unreadable)
        Material.of(attachment, emptyList(), emptyList())
    }

    /** Null, and the row left out, when it does not decode. */
    private fun <T> read(row: CachedRow, serializer: KSerializer<T>): T? = try {
        wireJson.decodeFromString(serializer, row.data)
    } catch (unreadable: IllegalArgumentException) {
        Log.w(TAG, "a cached ${row.entity} ${row.id} cannot be read", unreadable)
        null
    }

    private fun parse(row: CachedRow): JsonObject? = try {
        wireJson.parseToJsonElement(row.data).jsonObject
    } catch (unreadable: IllegalArgumentException) {
        Log.w(TAG, "a cached ${row.entity} ${row.id} is not a JSON object", unreadable)
        null
    }

    private companion object {
        const val TAG = "MaterialShelf"

        /** A subject_ref that names a Blob begins with this. */
        const val BLOB = "blob:"
    }
}

/** What a file is called: as the user named it (D55), or else as it came; null when neither. Its type is read of the name it came with. */
internal val Attachment.shownName: String? get() = title ?: originalFilename
