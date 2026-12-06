package campuslife.android.data

import android.util.Log
import campuslife.wire.Attachment
import campuslife.wire.AttachmentRole
import campuslife.wire.Capture
import campuslife.wire.EntityName
import campuslife.wire.Material
import campuslife.wire.wireJson
import java.time.DateTimeException
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * "Hub의 자료" (#76 decision 2): the file Attachments the Hub sent, newest Capture first, each with the [Material] it
 * opens as [Material.of] picks it from the cached Artifacts. Read from entity_cache alone, so it needs no table.
 */
class MaterialShelf(private val db: CampusLifeDatabase) {
    /** A file Attachment, when its Capture was made ([createdAt], null when that Capture is not cached), and what it opens. */
    data class Entry(val attachment: Attachment, val createdAt: Instant?, val material: Material)

    /** The shelf, again each time the cache changes; it is computed on [Dispatchers.IO]. */
    fun observe(): Flow<List<Entry>> = db.cache().observeMaterialRows().map(::shelfOf).flowOn(Dispatchers.IO)

    private fun shelfOf(rows: List<CachedRow>): List<Entry> {
        val made = rows.filter { it.entity == EntityName.CAPTURE.value }
            .mapNotNull { row -> read(row, Capture.serializer())?.let { it.id to it.createdAt } }
            .toMap()
        val artifacts = rows.filter { it.entity == EntityName.ARTIFACT.value }
            .mapNotNull { row -> parse(row) }
        return rows.filter { it.entity == EntityName.ATTACHMENT.value }
            .mapNotNull { row -> read(row, Attachment.serializer()) }
            .filter { it.role == AttachmentRole.FILE }
            .map { Entry(it, made[it.captureId], materialOf(it, artifacts)) }
            .sortedWith(compareByDescending<Entry, Instant?>(nullsFirst<Instant>()) { it.createdAt }.thenBy { it.attachment.id })
    }

    /** A current rendition this build cannot read counts as none: what the Attachment's type gives without one. */
    private fun materialOf(attachment: Attachment, artifacts: List<JsonObject>): Material = try {
        Material.of(attachment, artifacts)
    } catch (unreadable: IllegalArgumentException) {
        Log.w(TAG, "the current rendition of attachment ${attachment.id} cannot be read", unreadable)
        Material.of(attachment, emptyList())
    } catch (unreadable: DateTimeException) {
        Log.w(TAG, "the current rendition of attachment ${attachment.id} holds a time that cannot be read", unreadable)
        Material.of(attachment, emptyList())
    }

    /** Null, and the row left out, when it does not decode: a malformed time is a DateTimeException, not a serialization one. */
    private fun <T> read(row: CachedRow, serializer: KSerializer<T>): T? = try {
        wireJson.decodeFromString(serializer, row.data)
    } catch (unreadable: IllegalArgumentException) {
        Log.w(TAG, "a cached ${row.entity} ${row.id} cannot be read", unreadable)
        null
    } catch (unreadable: DateTimeException) {
        Log.w(TAG, "a cached ${row.entity} ${row.id} holds a time that cannot be read", unreadable)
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
    }
}
