package campuslife.android.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface OutboxDao {
    @Insert
    fun add(row: OutboxRow): Long

    @Query("SELECT * FROM mutation_outbox WHERE mutation_id = :mutationId")
    fun byMutationId(mutationId: String): OutboxRow?

    @Query("SELECT * FROM mutation_outbox WHERE state = 'pending' ORDER BY seq LIMIT :max")
    fun pending(max: Int): List<OutboxRow>

    @Query("UPDATE mutation_outbox SET state = :state WHERE seq = :seq")
    fun move(seq: Long, state: String)

    /** Ends the sending on an answer the Hub decided just now, after applying the Mutation: the retention starts again (D24). */
    @Query("UPDATE mutation_outbox SET state = :state, result = :result, answered_at_ms = :now WHERE seq = :seq")
    fun decided(seq: Long, state: String, result: String, now: Long)

    /** Ends the sending on a duplicate, a decision the Hub made before: the retention starts only if no answer came yet. */
    @Query(
        """
        UPDATE mutation_outbox SET state = :state, result = :result,
            answered_at_ms = COALESCE(answered_at_ms, :now)
        WHERE seq = :seq
        """,
    )
    fun remembered(seq: Long, state: String, result: String, now: Long)

    /** Ends the sending on a retry answer, which the Hub has not applied: no retention starts. */
    @Query("UPDATE mutation_outbox SET state = :state, result = :result WHERE seq = :seq")
    fun end(seq: Long, state: String, result: String)

    @Query("UPDATE mutation_outbox SET state = :state, retries = :retries WHERE seq = :seq")
    fun retried(seq: Long, state: String, retries: Int)

    /** Another Mutation in the row's place, as one never answered; that a Hub took the one before stays (answered_at_ms). */
    @Query(
        """
        UPDATE mutation_outbox SET mutation_id = :mutationId, body = :body, state = :state, result = NULL, retries = 0
        WHERE seq = :seq
        """,
    )
    fun replace(seq: Long, mutationId: String, body: String, state: String)

    @Query(
        """
        SELECT * FROM mutation_outbox WHERE state = 'held' AND NOT EXISTS (
            SELECT 1 FROM local_attachment a LEFT JOIN blob_transfer b ON b.sha256 = a.sha256
            WHERE a.capture_id = mutation_outbox.entity_id AND (b.state IS NULL OR b.state <> 'stored')
        ) ORDER BY seq
        """,
    )
    fun heldWithEveryBlobStored(): List<OutboxRow>

    @Query(
        """
        SELECT * FROM mutation_outbox WHERE state = 'held' AND EXISTS (
            SELECT 1 FROM local_attachment a
            WHERE a.capture_id = mutation_outbox.entity_id
                AND NOT EXISTS (SELECT 1 FROM blob_transfer b WHERE b.sha256 = a.sha256)
        ) ORDER BY seq
        """,
    )
    fun heldWithLostBlob(): List<OutboxRow>

    @Query("SELECT * FROM mutation_outbox WHERE state = :state ORDER BY seq")
    fun inState(state: String): List<OutboxRow>

    @Query("SELECT * FROM mutation_outbox WHERE state IN (:states) ORDER BY seq")
    fun inStates(states: List<String>): List<OutboxRow>

    @Query("SELECT COUNT(*) FROM mutation_outbox WHERE state IN (:states)")
    fun count(states: List<String>): Long

    /** Sends a Mutation again: its old answer and retry count go with the state it moves out of; its first answer stays. */
    @Query("UPDATE mutation_outbox SET state = :state, result = NULL, retries = 0 WHERE seq = :seq")
    fun requeue(seq: Long, state: String)

    @Query("DELETE FROM mutation_outbox WHERE seq = :seq")
    fun remove(seq: Long)

    /**
     * Forgets what the rows learned from the Hub's answers, when the first came and the retry answers in a row, but for
     * a capture.commit still to send that a Hub took it before (#218 decision 7).
     */
    @Query(
        """
        UPDATE mutation_outbox SET retries = 0, answered_at_ms =
            CASE WHEN op = 'capture.commit' AND state IN ('held', 'pending') THEN answered_at_ms END
        """,
    )
    fun forgetAnswers()

    /** Removes the Mutations in [states] but a capture.commit, which stays as long as its originals (D24). */
    @Query("DELETE FROM mutation_outbox WHERE state IN (:states) AND op <> 'capture.commit'")
    fun removeInExceptCommits(states: List<String>)

    /**
     * Removes each refused create whose row's last Mutation is a delete: the refusal has no end and the delete has, so it
     * would go to a Hub again once the delete is forgotten. A capture.commit is no create (D24). Of the deletes, those in
     * the states [deletes]: where an answer is written any, and at the last page of a pull, on a move to another Hub and
     * before the answered are forgotten only those answered, as a pending one is still to be sent.
     */
    @Query(
        """
        DELETE FROM mutation_outbox WHERE state = 'rejected' AND op = 'create' AND 'delete' = (
            SELECT CASE WHEN since.state IN (:deletes) THEN since.op END FROM mutation_outbox since
            WHERE since.entity = mutation_outbox.entity AND since.entity_id = mutation_outbox.entity_id
            ORDER BY since.seq DESC LIMIT 1
        )
        """,
    )
    fun removeRefusedCreatesOfDeleted(deletes: List<String> = TransferState.entries.map { it.column })

    /** Removes the capture.commit of a Capture whose originals are gone from this device (MULTI-DEVICE §3.3). */
    @Query("DELETE FROM mutation_outbox WHERE entity = 'capture' AND entity_id = :captureId")
    fun removeCommitsOf(captureId: String)

    /** Forgets settled Mutations first answered before [before]; a capture.commit stays as long as its originals (D24). */
    @Query("DELETE FROM mutation_outbox WHERE state = 'settled' AND op <> 'capture.commit' AND answered_at_ms < :before")
    fun forget(before: Long): Int

    @Query(
        """
        SELECT * FROM mutation_outbox WHERE entity = :entity AND entity_id = :entityId
            AND state IN ('held', 'pending', 'acked', 'pulling')
        ORDER BY seq
        """,
    )
    fun overlayOf(entity: String, entityId: String): List<OutboxRow>

    @Query(
        """
        SELECT id, data AS json, 0 AS seq, NULL AS state, NULL AS result FROM entity_cache WHERE entity = 'item'
        UNION ALL
        SELECT entity_id AS id, body AS json, seq, state, result FROM mutation_outbox
            WHERE entity = 'item' AND state IN ('held', 'pending', 'acked', 'pulling')
        UNION ALL
        SELECT entity_id AS id, mutation_id AS json, MAX(seq) AS seq, 'newest' AS state, NULL AS result FROM mutation_outbox
            WHERE entity = 'item' GROUP BY entity_id
        ORDER BY seq, id
        """,
    )
    fun observeItemLayers(): Flow<List<ItemLayer>>

    @Query(
        """
        SELECT id, data AS json, 0 AS seq, NULL AS state, NULL AS result FROM entity_cache WHERE entity = 'item'
        UNION ALL
        SELECT entity_id AS id, body AS json, seq, state, result FROM mutation_outbox
            WHERE entity = 'item' AND state IN ('held', 'pending', 'acked', 'pulling')
        UNION ALL
        SELECT entity_id AS id, mutation_id AS json, MAX(seq) AS seq, 'newest' AS state, NULL AS result FROM mutation_outbox
            WHERE entity = 'item' GROUP BY entity_id
        ORDER BY seq, id
        """,
    )
    fun itemLayers(): List<ItemLayer>

    /** The layers of the Item [id] alone, as they change. */
    @Query(ITEM_LAYERS_OF)
    fun observeItemLayersOf(id: String): Flow<List<ItemLayer>>

    @Query(ITEM_LAYERS_OF)
    fun itemLayersOf(id: String): List<ItemLayer>

    @Query(
        """
        SELECT * FROM mutation_outbox WHERE entity = :entity AND entity_id = :entityId ORDER BY seq DESC LIMIT 1
        """,
    )
    fun lastOf(entity: String, entityId: String): OutboxRow?

    /** The Mutations this device keeps of one row, whatever became of them, in the order queued. */
    @Query("SELECT * FROM mutation_outbox WHERE entity = :entity AND entity_id = :entityId ORDER BY seq")
    fun keptOf(entity: String, entityId: String): List<OutboxRow>

    /** The Mutation [mutationId] as it is sent and answered; null once this device forgot it. */
    @Query("SELECT * FROM mutation_outbox WHERE mutation_id = :mutationId")
    fun observeMutation(mutationId: String): Flow<OutboxRow?>

    /** The answers the Outbox keeps of the Mutations of [entity], whatever their state, in the order queued, as they change. */
    @Query("SELECT seq, entity_id AS id, body, result FROM mutation_outbox WHERE entity = :entity AND result IS NOT NULL ORDER BY seq")
    fun observeAnswersOf(entity: String): Flow<List<EntityAnswer>>

    /**
     * The recalls this device made and keeps (#66), whatever became of them. One settled is here beside its cached row, so
     * it is never missing from both while the one takes over from the other.
     */
    @Query("SELECT entity_id AS id, body AS json, seq, state, result FROM mutation_outbox WHERE entity = 'recall' ORDER BY seq")
    fun observeRecalls(): Flow<List<ItemLayer>>

    @Query(REVIEW_LAYERS)
    fun observeReviewLayers(): Flow<List<ReviewLayer>>

    @Query(REVIEW_LAYERS)
    fun reviewLayers(): List<ReviewLayer>

    /**
     * Whether a cached Relation, or one this device's unfinished create makes, has [anchor] at either end. A Relation's
     * id is from|type|to, and neither end holds | (relation/relation.json id), so its ends are read from the id.
     */
    @Query(
        """
        SELECT EXISTS (
            SELECT 1 FROM entity_cache WHERE entity = 'relation'
                AND (substr(id, 1, length(:anchor) + 1) = :anchor || '|' OR substr(id, -length(:anchor) - 1) = '|' || :anchor)
            UNION ALL
            SELECT 1 FROM mutation_outbox WHERE entity = 'relation' AND op = 'create'
                AND state IN ('held', 'pending', 'acked', 'pulling')
                AND (substr(entity_id, 1, length(:anchor) + 1) = :anchor || '|' OR substr(entity_id, -length(:anchor) - 1) = '|' || :anchor)
        )
        """,
    )
    fun reaches(anchor: String): Boolean
}

/** The state of the [ItemLayer] that is no layer: it tells how far this device had written as the Item was read. */
internal const val NEWEST_OF_ITEM = "newest"

private const val ITEM_LAYERS_OF = """
        SELECT id, data AS json, 0 AS seq, NULL AS state, NULL AS result FROM entity_cache WHERE entity = 'item' AND id = :id
        UNION ALL
        SELECT entity_id AS id, body AS json, seq, state, result FROM mutation_outbox
            WHERE entity = 'item' AND entity_id = :id AND state IN ('held', 'pending', 'acked', 'pulling')
        UNION ALL
        SELECT entity_id AS id, mutation_id AS json, MAX(seq) AS seq, 'newest' AS state, NULL AS result FROM mutation_outbox
            WHERE entity = 'item' AND entity_id = :id GROUP BY entity_id
        ORDER BY seq
        """

/**
 * What the Inbox is computed from (#64): the cached rows it reads and the web_snapshot Artifacts its cards show, then
 * every Mutation of a Suggestion this device keeps and the unfinished creates of Relations; the extraction Artifacts too,
 * whose current one by Blob is a snapshot's excerpt text (#76 PR3). Not sorted: a reader orders what it needs by seq.
 * A cached row is the JSON kotlinx wrote from the changes feed (SyncStore.applyPage), which escapes no letter nor _, so
 * a web_snapshot Artifact holds "web_snapshot" as is, and an extraction "extraction"; another row that holds either is
 * read and passed over by its artifact_type.
 */
private const val REVIEW_LAYERS = """
        SELECT entity, id, rev, data AS json, 0 AS seq, NULL AS state, NULL AS result FROM entity_cache
            WHERE entity IN ('suggestion', 'capture', 'attachment', 'relation')
                OR (entity = 'artifact' AND (instr(data, '"web_snapshot"') > 0 OR instr(data, '"extraction"') > 0))
        UNION ALL
        SELECT entity, entity_id AS id, 0 AS rev, body AS json, seq, state, result FROM mutation_outbox
            WHERE entity = 'suggestion' OR (entity = 'relation' AND state IN ('held', 'pending', 'acked', 'pulling'))
        """

/** A cached row (state null) or an outbox row of what the Inbox shows. */
data class ReviewLayer(
    val entity: String,
    val id: String,
    val rev: Long,
    val json: String,
    val seq: Long,
    val state: String?,
    val result: String?,
)

/** The answer the Hub gave to the Mutation [seq] of the row [id], whose [body] it is, as kept. */
data class EntityAnswer(val seq: Long, val id: String, val body: String, val result: String?)

/** A cached recall. */
data class RecallRow(val id: String, val json: String)

/**
 * A cached item row (state null) or one of the outbox rows laid over it, in the order they apply; or, its state
 * [NEWEST_OF_ITEM], the last Mutation this device keeps of the Item, whatever became of it, its id in [json].
 */
data class ItemLayer(val id: String, val json: String, val seq: Long, val state: String?, val result: String?)

@Dao
interface CacheDao {
    @Upsert
    fun put(row: CachedRow)

    @Query("DELETE FROM entity_cache WHERE entity = :entity AND id = :id")
    fun remove(entity: String, id: String)

    @Query("SELECT * FROM entity_cache WHERE entity = :entity AND id = :id")
    fun get(entity: String, id: String): CachedRow?

    @Query("SELECT * FROM entity_cache WHERE entity = :entity ORDER BY id")
    fun rowsOf(entity: String): List<CachedRow>

    @Query("SELECT * FROM entity_cache WHERE entity = :entity AND id IN (:ids)")
    fun rowsIn(entity: String, ids: List<String>): List<CachedRow>

    @Query("SELECT * FROM entity_cache WHERE entity IN (:entities)")
    fun rowsOfAny(entities: List<String>): List<CachedRow>

    /** The cached rows of [entity] whose JSON holds [text] somewhere: a narrowing a caller checks on the decoded rows. */
    @Query("SELECT * FROM entity_cache WHERE entity = :entity AND instr(data, :text) > 0")
    fun holding(entity: String, text: String): List<CachedRow>

    /**
     * What "Hub의 자료" lists (#76 decision 2): the cached Attachments and Captures, the handwriting that chooses among
     * renditions (#17 decision 14), and the Artifacts that may be renditions, again each time the cache changes. The JSON
     * kotlinx wrote escapes no letter nor _, so a rendition holds "rendition" as is; another Artifact that holds it is
     * passed over by its artifact_type.
     */
    @Query(
        """
        SELECT * FROM entity_cache
            WHERE entity IN ('attachment', 'capture', 'annotation_layer') OR (entity = 'artifact' AND instr(data, '"rendition"') > 0)
        """,
    )
    fun observeMaterialRows(): Flow<List<CachedRow>>

    /** The Hub's recalls (#66), again each time the cache changes and not with the Outbox. */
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

    /** The ids of the Hub's Relations with [end] at either end, read from the ids ([OutboxDao.reaches]), again each time the cache changes. */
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
     * the text kotlinx wrote, which has no space between a name and its value.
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

    @Query("DELETE FROM entity_cache")
    fun clear()

    @Query("SELECT COALESCE(SUM(LENGTH(CAST(data AS BLOB))), 0) FROM entity_cache")
    fun bytes(): Long
}

@Dao
interface BlobDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun addIfAbsent(row: BlobRow)

    @Query("SELECT * FROM blob_transfer WHERE sha256 = :sha256")
    fun get(sha256: String): BlobRow?

    @Query("UPDATE blob_transfer SET state = :state WHERE sha256 = :sha256")
    fun move(sha256: String, state: String)

    @Query("DELETE FROM blob_transfer WHERE sha256 = :sha256")
    fun remove(sha256: String)

    @Query("SELECT * FROM blob_transfer WHERE state <> 'stored' ORDER BY rowid")
    fun unstored(): List<BlobRow>

    /** The sha256 of every copy a row names: one to upload or uploaded, or an Attachment's. */
    @Query("SELECT sha256 FROM blob_transfer UNION SELECT sha256 FROM local_attachment")
    fun named(): List<String>

    @Query("SELECT COALESCE(SUM(size), 0) FROM blob_transfer")
    fun bytes(): Long
}

/** Each local Capture with what its transfer state is read from, in the order they were made. */
private const val SUMMARY = """
        SELECT c.id AS id, c.seal AS seal, c.draft AS draft,
            (SELECT o.state FROM mutation_outbox o WHERE o.entity = 'capture' AND o.entity_id = c.id
                ORDER BY o.seq DESC LIMIT 1) AS commitState,
            (SELECT COUNT(*) FROM local_attachment a JOIN blob_transfer b ON b.sha256 = a.sha256
                WHERE a.capture_id = c.id AND b.state = 'retry_wait') AS retrying,
            (SELECT COUNT(*) FROM local_attachment a JOIN blob_transfer b ON b.sha256 = a.sha256
                WHERE a.capture_id = c.id AND b.state = 'uploading') AS uploading,
            (SELECT COUNT(*) FROM local_attachment a WHERE a.capture_id = c.id) AS attachments
        FROM local_capture c
        """

private const val SUMMARIES = "$SUMMARY ORDER BY c.rowid"

/** A Capture is rejected as [CaptureDao.observeNeedingAttention] counts it. */
private const val RECENT = """$SUMMARY
        WHERE commitState IS 'rejected' OR c.rowid IN (SELECT rowid FROM local_capture ORDER BY rowid DESC LIMIT :limit)
        ORDER BY commitState IS 'rejected' DESC, c.rowid DESC
        """

/** A local Capture with what its transfer state is read from. */
data class CaptureSummary(
    val id: String,
    val seal: String,
    val draft: String,
    val commitState: String?,
    val retrying: Int,
    val uploading: Int,
    val attachments: Int,
)

/**
 * One Attachment of a local Capture, with what its cleanup is decided by (decision 8): the state of its Capture's
 * capture.commit, null while it has none; whether the Hub's feed row of the Capture is here; and that of the Attachment,
 * null before it came and once the Hub purged it.
 */
data class KeptAttachment(
    val sha256: String,
    val captureId: String,
    val commitState: String?,
    val captureCached: Boolean,
    val feedRow: String?,
)

@Dao
interface CaptureDao {
    @Insert
    fun add(capture: LocalCapture)

    @Query("SELECT * FROM local_capture WHERE id = :id")
    fun get(id: String): LocalCapture?

    @Query("SELECT * FROM local_capture WHERE seal = :seal ORDER BY rowid")
    fun withSeal(seal: String): List<LocalCapture>

    @Query("UPDATE local_capture SET seal = :seal WHERE id = :id")
    fun setSeal(id: String, seal: String)

    @Query("DELETE FROM local_capture WHERE id = :id")
    fun remove(id: String)

    @Insert
    fun addAttachment(attachment: LocalAttachment)

    @Query("SELECT * FROM local_attachment WHERE capture_id = :captureId ORDER BY position")
    fun attachments(captureId: String): List<LocalAttachment>

    @Query("DELETE FROM local_attachment WHERE capture_id = :captureId AND sha256 = :sha256")
    fun removeAttachments(captureId: String, sha256: String)

    @Query("SELECT COUNT(*) FROM local_attachment WHERE capture_id = :captureId")
    fun attachmentCount(captureId: String): Int

    /** Whether a Capture still open, or whose capture.commit is held or pending, has a Blob of [sha256]. */
    @Query(
        """
        SELECT EXISTS (
            SELECT 1 FROM local_attachment a JOIN local_capture c ON c.id = a.capture_id
            WHERE a.sha256 = :sha256 AND (c.seal = 'open' OR EXISTS (
                SELECT 1 FROM mutation_outbox o
                WHERE o.entity = 'capture' AND o.entity_id = c.id AND o.state IN ('held', 'pending')
            ))
        )
        """,
    )
    fun stillNeed(sha256: String): Boolean

    /** Captures the Hub has not acknowledged and still may: open, or whose capture.commit is held or pending. */
    @Query(
        """
        SELECT COUNT(*) FROM local_capture c WHERE c.seal = 'open' OR EXISTS (
            SELECT 1 FROM mutation_outbox o
            WHERE o.entity = 'capture' AND o.entity_id = c.id AND o.state IN ('held', 'pending')
        )
        """,
    )
    fun unacknowledged(): Long

    /** Sealed Captures the Hub has not acknowledged and still may: sealing one queues its one capture.commit. */
    @Query("SELECT COUNT(*) FROM mutation_outbox WHERE entity = 'capture' AND state IN ('held', 'pending')")
    fun observeToSend(): Flow<Int>

    /** Sealed Captures whose capture.commit goes no further by itself. */
    @Query("SELECT COUNT(*) FROM mutation_outbox WHERE entity = 'capture' AND state = 'rejected'")
    fun observeNeedingAttention(): Flow<Int>

    /** The drafts that hold [text] of the Captures the Hub was not sent yet: open, on their way, or refused. */
    @Query(
        """
        SELECT c.draft FROM local_capture c WHERE instr(c.draft, :text) > 0 AND (c.seal = 'open' OR EXISTS (
            SELECT 1 FROM mutation_outbox o
            WHERE o.entity = 'capture' AND o.entity_id = c.id AND o.state IN ('held', 'pending', 'rejected')
        ))
        """,
    )
    fun observeUnsentHolding(text: String): Flow<List<String>>

    @Query(SUMMARIES)
    fun observeSummaries(): Flow<List<CaptureSummary>>

    @Query(SUMMARIES)
    fun summaries(): List<CaptureSummary>

    @Query(RECENT)
    fun observeRecent(limit: Int): Flow<List<CaptureSummary>>

    @Query(RECENT)
    fun recent(limit: Int): List<CaptureSummary>

    @Query(
        """
        SELECT a.sha256 AS sha256, a.capture_id AS captureId,
            (SELECT o.state FROM mutation_outbox o WHERE o.entity = 'capture' AND o.entity_id = a.capture_id
                ORDER BY o.seq DESC LIMIT 1) AS commitState,
            EXISTS (SELECT 1 FROM entity_cache e WHERE e.entity = 'capture' AND e.id = a.capture_id) AS captureCached,
            (SELECT e.data FROM entity_cache e WHERE e.entity = 'attachment' AND e.id = a.id) AS feedRow
        FROM local_attachment a ORDER BY a.sha256
        """,
    )
    fun keptAttachments(): List<KeptAttachment>

    @Query("SELECT DISTINCT sha256 FROM local_attachment WHERE capture_id = :captureId")
    fun blobsOf(captureId: String): List<String>
}
