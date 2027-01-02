package campuslife.android.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface OutboxDao {
    @Insert
    fun add(row: OutboxRow): Long

    @Query("SELECT * FROM mutation_outbox WHERE mutation_id = :mutationId")
    fun byMutationId(mutationId: String): OutboxRow?

    /** Answers a Mutation that waited here for its answer; its place stays. */
    @Query(
        """
        UPDATE mutation_outbox SET op = :op, entity = :entity, entity_id = :entityId, body = :body, state = 'settled', result = :result,
            answered_at_ms = :now
        WHERE seq = :seq
        """,
    )
    fun answer(seq: Long, op: String, entity: String, entityId: String, body: String, result: String, now: Long)

    @Query("UPDATE mutation_outbox SET body = :body WHERE seq = :seq")
    fun setBody(seq: Long, body: String)

    @Query("SELECT * FROM mutation_outbox ORDER BY seq")
    fun all(): List<OutboxRow>

    /** Every answered Mutation whose body holds [text]: a narrowing its caller checks. */
    @Query("SELECT * FROM mutation_outbox WHERE result IS NOT NULL AND instr(body, :text) > 0 ORDER BY seq")
    fun answeredHolding(text: String): List<OutboxRow>

    /** The place of the last Mutation there is, 0 for none. */
    @Query("SELECT COALESCE(MAX(seq), 0) FROM mutation_outbox")
    fun lastSeq(): Long

    /** Forgets the answered Mutations up to the place [seq]. */
    @Query("DELETE FROM mutation_outbox WHERE result IS NOT NULL AND seq <= :seq")
    fun forget(seq: Long): Int

    /** The Mutations this phone made of one row and still keeps, in their order. */
    @Query("SELECT * FROM mutation_outbox WHERE entity = :entity AND entity_id = :entityId ORDER BY seq")
    fun keptOf(entity: String, entityId: String): List<OutboxRow>

    /** The Mutation [mutationId]; null once this phone forgot it. */
    @Query("SELECT * FROM mutation_outbox WHERE mutation_id = :mutationId")
    fun observeMutation(mutationId: String): Flow<OutboxRow?>

    /** The answers of the Mutations of [entity], in their order, as they change. */
    @Query("SELECT seq, entity_id AS id, body, result FROM mutation_outbox WHERE entity = :entity AND result IS NOT NULL ORDER BY seq")
    fun observeAnswersOf(entity: String): Flow<List<EntityAnswer>>
}

/** The answer the Mutation [seq] of the row [id], whose [body] it is, was given. */
data class EntityAnswer(val seq: Long, val id: String, val body: String, val result: String?)

/** A recall. */
data class RecallRow(val id: String, val json: String)

/** An Item, and the id of the last Mutation of it that is kept, null for none. */
data class ItemRow(val id: String, val json: String, val newest: String?)

private const val ITEMS = """
        SELECT c.id AS id, c.data AS json, (SELECT o.mutation_id FROM mutation_outbox o WHERE o.entity = 'item' AND o.entity_id = c.id
            ORDER BY o.seq DESC LIMIT 1) AS newest
        FROM entity_cache c WHERE c.entity = 'item'
        """

private const val ALL_ITEMS = "$ITEMS ORDER BY c.id"

private const val ONE_ITEM = "$ITEMS AND c.id = :id"

/**
 * What the Inbox is computed from (#64): the rows it reads, the web_snapshot Artifacts its cards show and the extraction
 * Artifacts, whose current one by Blob is a snapshot's excerpt text (#76 PR3). Canonical JSON escapes no letter nor _, so
 * a web_snapshot Artifact holds "web_snapshot" as is, and an extraction "extraction"; another row that holds either is
 * read and passed over by its artifact_type.
 */
private const val INBOX_ROWS = """
        SELECT * FROM entity_cache
            WHERE entity IN ('suggestion', 'capture', 'attachment', 'relation')
                OR (entity = 'artifact' AND (instr(data, '"web_snapshot"') > 0 OR instr(data, '"extraction"') > 0))
        """

@Dao
interface CacheDao {
    @Upsert
    fun put(row: CachedRow)

    @Query("DELETE FROM entity_cache WHERE entity = :entity AND id = :id")
    fun remove(entity: String, id: String)

    @Query("SELECT * FROM entity_cache WHERE entity = :entity AND id = :id")
    fun get(entity: String, id: String): CachedRow?

    @Query("SELECT * FROM entity_cache")
    fun rows(): List<CachedRow>

    @Query("SELECT * FROM entity_cache WHERE entity = :entity ORDER BY id")
    fun rowsOf(entity: String): List<CachedRow>

    @Query("SELECT * FROM entity_cache WHERE entity = :entity AND id IN (:ids)")
    fun rowsIn(entity: String, ids: List<String>): List<CachedRow>

    @Query("SELECT * FROM entity_cache WHERE entity IN (:entities)")
    fun rowsOfAny(entities: List<String>): List<CachedRow>

    /** Whether a row of [entities] holds [text] somewhere in its JSON. */
    @Query("SELECT EXISTS (SELECT 1 FROM entity_cache WHERE entity IN (:entities) AND instr(data, :text) > 0)")
    fun anyHolds(entities: List<String>, text: String): Boolean

    /** The cached rows of [entity] whose JSON holds [text] somewhere: a narrowing a caller checks on the decoded rows. */
    @Query("SELECT * FROM entity_cache WHERE entity = :entity AND instr(data, :text) > 0")
    fun holding(entity: String, text: String): List<CachedRow>

    /**
     * What the shelf of materials lists (#76 decision 2): the Attachments and Captures, the handwriting that chooses among
     * renditions (#17 decision 14), and the Artifacts that may be renditions, again each time the rows change. Canonical
     * JSON escapes no letter nor _, so a rendition holds "rendition" as is; another Artifact that holds it is passed over
     * by its artifact_type.
     */
    @Query(
        """
        SELECT * FROM entity_cache
            WHERE entity IN ('attachment', 'capture', 'annotation_layer') OR (entity = 'artifact' AND instr(data, '"rendition"') > 0)
        """,
    )
    fun observeMaterialRows(): Flow<List<CachedRow>>

    /** The rows the search reads, again each time the rows change. */
    @Query("SELECT * FROM entity_cache WHERE entity IN ('item', 'capture', 'attachment', 'relation')")
    fun observeSearchRows(): Flow<List<CachedRow>>

    /** The recalls (#66), again each time the rows change. */
    @Query("SELECT id, data AS json FROM entity_cache WHERE entity = 'recall' ORDER BY id")
    fun observeRecalls(): Flow<List<RecallRow>>

    /** Whether the cache has the row [id] of [entity], again each time the cache changes. */
    @Query("SELECT EXISTS (SELECT 1 FROM entity_cache WHERE entity = :entity AND id = :id)")
    fun observeHas(entity: String, id: String): Flow<Boolean>

    /**
     * Whether an Attachment or an Artifact has the Blob [sha256] as its bytes, again each time the cache changes; found as
     * [attachmentsOf] finds.
     */
    @Query(
        """
        SELECT EXISTS (SELECT 1 FROM entity_cache WHERE
            (entity = 'attachment' AND instr(data, '"blob_sha256":"' || :sha256 || '"') > 0)
            OR (entity = 'artifact' AND instr(data, '"content_blob":"' || :sha256 || '"') > 0))
        """,
    )
    fun observeNamed(sha256: String): Flow<Boolean>

    /** The ids of the Relations with [end] at either end, read from the ids as [reaches] does, again each time the rows change. */
    @Query(
        """
        SELECT id FROM entity_cache WHERE entity = 'relation'
            AND (substr(id, 1, length(:end) + 1) = :end || '|' OR substr(id, -length(:end) - 1) = '|' || :end)
        ORDER BY id
        """,
    )
    fun observeRelationsOf(end: String): Flow<List<String>>

    /**
     * The Attachments of [ids], those of the Captures [captures], and those of the Blobs [blobs]: found in one pass over
     * the text of the rows, which has no space between a name and its value.
     */
    @Query(
        """
        SELECT * FROM entity_cache WHERE entity = 'attachment' AND (
            id IN (:ids)
            OR substr(data, instr(data, '"capture_id":"') + 14, 36) IN (:captures)
            OR substr(data, instr(data, '"blob_sha256":"') + 15, 64) IN (:blobs)
        ) ORDER BY id
        """,
    )
    fun attachmentsOf(ids: Collection<String>, captures: Collection<String>, blobs: Collection<String>): List<CachedRow>

    /** The ids of the Relations that say what something is about: `from|about|to` (relation/relation.json id). */
    @Query("SELECT id FROM entity_cache WHERE entity = 'relation' AND instr(id, '|about|') > 0")
    fun abouts(): List<String>

    /** [attachmentsOf], again each time the cache changes. */
    @Query(
        """
        SELECT * FROM entity_cache WHERE entity = 'attachment' AND (
            id IN (:ids)
            OR substr(data, instr(data, '"capture_id":"') + 14, 36) IN (:captures)
            OR substr(data, instr(data, '"blob_sha256":"') + 15, 64) IN (:blobs)
        ) ORDER BY id
        """,
    )
    fun observeAttachmentsOf(ids: Collection<String>, captures: Collection<String>, blobs: Collection<String>): Flow<List<CachedRow>>

    /** The Artifacts about the Item [item] (item:<id>) or one of [blobs] (blob:<sha256>), found as [attachmentsOf] finds. */
    @Query(
        """
        SELECT * FROM entity_cache WHERE entity = 'artifact' AND (
            substr(data, instr(data, '"subject_ref":"') + 15, 41) = :item
            OR substr(data, instr(data, '"subject_ref":"') + 15, 69) IN (:blobs)
        )
        """,
    )
    fun artifactsOf(item: String, blobs: Collection<String>): List<CachedRow>

    /** [artifactsOf], again each time the cache changes. */
    @Query(
        """
        SELECT * FROM entity_cache WHERE entity = 'artifact' AND (
            substr(data, instr(data, '"subject_ref":"') + 15, 41) = :item
            OR substr(data, instr(data, '"subject_ref":"') + 15, 69) IN (:blobs)
        )
        """,
    )
    fun observeArtifactsOf(item: String, blobs: Collection<String>): Flow<List<CachedRow>>

    /** The layers written on one of the PDF Blobs [pdfs], found as [attachmentsOf] finds. */
    @Query(
        """
        SELECT * FROM entity_cache WHERE entity = 'annotation_layer'
            AND substr(data, instr(data, '"target_blob_sha256":"') + 22, 64) IN (:pdfs)
        """,
    )
    fun layersOn(pdfs: Collection<String>): List<CachedRow>

    /** The layers written on the PDF Blob [pdf], as [layersOn] finds them, again each time the cache changes. */
    @Query(
        """
        SELECT * FROM entity_cache WHERE entity = 'annotation_layer'
            AND substr(data, instr(data, '"target_blob_sha256":"') + 22, 64) = :pdf
        """,
    )
    fun observeLayersOn(pdf: String): Flow<List<CachedRow>>

    /**
     * Whether a Relation has [anchor] at either end. A Relation's id is from|type|to, and neither end holds |
     * (relation/relation.json id), so its ends are read from the id.
     */
    @Query(
        """
        SELECT EXISTS (
            SELECT 1 FROM entity_cache WHERE entity = 'relation'
                AND (substr(id, 1, length(:anchor) + 1) = :anchor || '|' OR substr(id, -length(:anchor) - 1) = '|' || :anchor)
        )
        """,
    )
    fun reaches(anchor: String): Boolean

    /** The ids of the Relations that begin at [end]. */
    @Query("SELECT id FROM entity_cache WHERE entity = 'relation' AND substr(id, 1, length(:end) + 1) = :end || '|' ORDER BY id")
    fun relationsFrom(end: String): List<String>

    /** The Items in the trash, and what a conflict of any row left to choose, again each time the rows change; a narrowing its caller checks. */
    @Query("SELECT * FROM entity_cache WHERE (entity = 'item' AND instr(data, '\"deleted_at\":\"') > 0) OR entity = 'conflict_record' ORDER BY id")
    fun observeTrash(): Flow<List<CachedRow>>

    /** The ids of the Relations that end at [end]. */
    @Query("SELECT id FROM entity_cache WHERE entity = 'relation' AND substr(id, -length(:end) - 1) = '|' || :end ORDER BY id")
    fun relationsTo(end: String): List<String>

    @Query(ALL_ITEMS)
    fun observeItems(): Flow<List<ItemRow>>

    @Query(ALL_ITEMS)
    fun items(): List<ItemRow>

    /** The Item [id] alone, as it changes. */
    @Query(ONE_ITEM)
    fun observeItem(id: String): Flow<ItemRow?>

    @Query(ONE_ITEM)
    fun item(id: String): ItemRow?

    @Query(INBOX_ROWS)
    fun observeInboxRows(): Flow<List<CachedRow>>

    @Query(INBOX_ROWS)
    fun inboxRows(): List<CachedRow>
}

/** A Capture: its row, or, while it is [open], its draft. */
data class CaptureRow(val id: String, val json: String, val open: Boolean)

@Dao
interface CaptureDao {
    @Insert
    fun add(capture: LocalCapture)

    @Query("SELECT * FROM local_capture WHERE id = :id")
    fun get(id: String): LocalCapture?

    @Query("SELECT * FROM local_capture ORDER BY rowid")
    fun all(): List<LocalCapture>

    /**
     * The open Captures and the last [limit] of the others by the time they were made, which their canonical JSON holds in one
     * form and length.
     */
    @Query(
        """
        SELECT id, draft AS json, 1 AS open FROM local_capture
        UNION ALL
        SELECT id, data AS json, 0 AS open FROM (
            SELECT id, data FROM entity_cache WHERE entity = 'capture'
                ORDER BY substr(data, instr(data, '"created_at":"') + 14, 24) DESC, id DESC LIMIT :limit
        )
        """,
    )
    fun observeRecent(limit: Int): Flow<List<CaptureRow>>

    /** The drafts that hold [text]. */
    @Query("SELECT draft FROM local_capture WHERE instr(draft, :text) > 0")
    fun observeHolding(text: String): Flow<List<String>>

    @Query("DELETE FROM local_capture WHERE id = :id")
    fun remove(id: String)

    @Insert
    fun addAttachment(attachment: LocalAttachment)

    @Query("SELECT * FROM local_attachment WHERE capture_id = :captureId ORDER BY position")
    fun attachments(captureId: String): List<LocalAttachment>

    /** The place after the last file of the Capture; a purge may have taken one before it. */
    @Query("SELECT COALESCE(MAX(position) + 1, 0) FROM local_attachment WHERE capture_id = :captureId")
    fun nextPosition(captureId: String): Int

    @Query("SELECT COUNT(*) FROM local_attachment WHERE capture_id = :captureId")
    fun attachmentCount(captureId: String): Int

    /** The sha256 of every file of an unfinished Capture. */
    @Query("SELECT sha256 FROM local_attachment")
    fun blobs(): List<String>

    /** Whether [sha256] is a file of an unfinished Capture. */
    @Query("SELECT EXISTS (SELECT 1 FROM local_attachment WHERE sha256 = :sha256)")
    fun hasBlob(sha256: String): Boolean

    @Query("DELETE FROM local_attachment WHERE sha256 = :sha256")
    fun forgetBlob(sha256: String)
}

/** The tables of owner/owner.sql. */
@Dao
interface OwnerDao {
    @Insert
    fun begin(row: OwnerRow)

    @Query("SELECT * FROM owner")
    fun get(): OwnerRow?

    @Query("SELECT hub_id FROM owner")
    fun observeHubId(): Flow<String?>

    @Query("UPDATE owner SET change_seq = change_seq + 1")
    fun countUp(): Int

    @Query("SELECT change_seq FROM owner")
    fun changeSeq(): Long

    /** Null before there is an owner. */
    @Query("SELECT change_seq FROM owner")
    fun observeChangeSeq(): Flow<Long?>

    /**
     * How many rows were written or deleted after the change [rev] of the [epoch], again each time one is: all of them, where the
     * owner's count is another or has not come so far.
     */
    @Query(
        "SELECT (SELECT count(*) FROM entity_cache WHERE rev > since) + (SELECT count(*) FROM tombstone WHERE rev > since) " +
            "FROM (SELECT CASE WHEN EXISTS (SELECT 1 FROM owner WHERE epoch = :epoch AND change_seq >= :rev) THEN :rev ELSE -1 END AS since)",
    )
    fun observeChangedSince(epoch: String?, rev: Long): Flow<Int>

    /** How many records there are, as a backup counts them: those deleted too. */
    @Query("SELECT (SELECT count(*) FROM entity_cache) + (SELECT count(*) FROM tombstone)")
    fun records(): Int

    @Upsert
    fun put(tombstone: TombstoneRow)

    @Query("SELECT * FROM tombstone WHERE entity = :entity AND id = :id")
    fun tombstone(entity: String, id: String): TombstoneRow?

    @Query("SELECT * FROM tombstone")
    fun tombstones(): List<TombstoneRow>

    /** Whether a row went for good since the -wal was last emptied, which may say then what the row said. */
    @Query("SELECT EXISTS (SELECT 1 FROM tombstone WHERE rev > COALESCE((SELECT change_seq FROM emptied_log), 0))")
    fun isLogToEmpty(): Boolean

    @Upsert
    fun put(emptied: EmptiedLog)

    @Query("DELETE FROM tombstone WHERE entity = :entity AND id = :id")
    fun removeTombstone(entity: String, id: String)

    @Insert
    fun remember(created: CreatedRow)

    @Query("SELECT content_sha256 FROM created_content WHERE entity = :entity AND id = :id")
    fun createdContent(entity: String, id: String): String?

    @Query("SELECT * FROM created_content")
    fun created(): List<CreatedRow>

    @Upsert
    fun put(look: LookRow)

    /** The looks there are, the last first. */
    @Query("SELECT * FROM owner_look ORDER BY steady_ms DESC")
    fun looks(): List<LookRow>

    @Query("DELETE FROM owner_look WHERE steady_ms = :steadyMs")
    fun removeLook(steadyMs: Long)

    @Upsert
    fun put(purged: PurgedBlob)

    /** Again as an original goes, one no row names too. */
    @Query("SELECT count(*) FROM purged_blob")
    fun observePurges(): Flow<Int>

    @Query("SELECT * FROM purged_blob")
    fun purgedBlobs(): List<PurgedBlob>

    @Query("DELETE FROM purged_blob WHERE sha256 = :sha256")
    fun removePurged(sha256: String)
}
