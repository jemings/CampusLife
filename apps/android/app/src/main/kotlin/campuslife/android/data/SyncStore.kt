package campuslife.android.data

import android.util.Log
import campuslife.wire.Artifact
import campuslife.wire.Attachment
import campuslife.wire.ChangesPage
import campuslife.wire.EntityName
import campuslife.wire.MutationOutcome
import campuslife.wire.MutationResult
import campuslife.wire.MutationSerializer
import campuslife.wire.RejectReason
import campuslife.wire.SENT_RETENTION_DAYS
import campuslife.wire.wireJson
import java.io.File
import java.time.Clock
import java.time.Duration
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.KSerializer

/**
 * The side of the Room store the sync engine drives: what to upload and send next, and what the Hub answered. The
 * [copies] fetched from the Hub follow the feed it pulls.
 */
class SyncStore(
    private val db: CampusLifeDatabase,
    private val files: BlobFiles,
    private val clock: Clock,
    private val copies: HubCopies,
) {
    data class Upload(val sha256: String, val size: Long, val state: TransferState, val file: File)

    data class Outgoing(val mutationId: String, val body: String)

    /** What the heartbeat reports of this device (device/status). */
    data class Backlog(
        val pendingCaptures: Long,
        val pendingMutations: Long,
        val rejectedMutations: Long,
        val cacheBytes: Long,
        val blobBytes: Long,
    )

    private val reading = MutableStateFlow(FeedRead.UNKNOWN)

    /** How much of the feed the cache holds, for the screens that tell of what is gone from the Hub. */
    val feed: StateFlow<FeedRead> = reading.asStateFlow()

    private val moved = MutableStateFlow(0)

    /** How many times this process moved to another Hub: what a screen has open of the one before is not the new one's. */
    val moves: StateFlow<Int> = moved.asStateFlow()

    /** The Hub this store syncs with, its base epoch and the feed cursor; null before the first GET /v1/hub. */
    fun standing(): SyncMeta? = db.syncMeta().get()

    /** Takes the epoch of the first GET /v1/hub as the base epoch; only [epochChanged] changes it later (D24). */
    fun knowHub(hubId: String, epoch: String): Unit = db.inTransaction {
        if (db.syncMeta().get() == null) db.syncMeta().put(SyncMeta(hubId = hubId, epoch = epoch, cursor = 0))
    }

    /**
     * The Hub answered 409 epoch_changed, as after a restore (D24): the cache goes, the feed is read from 0 under
     * [epoch], and every Mutation kept as sent goes to the Hub again ahead of the unsent ones, each group in its
     * first order. The restored Hub then tells which it still has (duplicate) from those it lost. An unsent
     * capture.commit counts its retry answers afresh, as the restored Hub gave none of them. The rejected list stays as
     * it is: what it holds for a missing target goes again once the feed has it ([applyPage]), and whether to send any
     * other again is the user's to decide (MULTI-DEVICE §3.2).
     */
    fun epochChanged(epoch: String) {
        reading.value = FeedRead.AGAIN
        db.inTransaction { startOver(epoch) }
    }

    private fun startOver(epoch: String) {
        check(db.syncMeta().restart(epoch) == 1) { "the epoch changed before the Hub is known" }
        db.cache().clear()
        val unsent = db.outbox().inStates(UNSENT)
        for (row in db.outbox().inStates(KEPT_AS_SENT)) {
            db.outbox().requeue(row.seq, TransferState.of(row.state).after(OutboxEvent.EPOCH_CHANGED).column)
        }
        for (row in unsent) {
            db.outbox().remove(row.seq)
            db.outbox().add(row.copy(seq = 0, retries = 0))
        }
    }

    /**
     * The user confirmed pairing with a Hub other than the one this store synced with (decision B): the meta and the
     * cache go, and so do the Mutations the previous Hub answered; those it refused go to the new Hub with the unsent.
     * A capture.commit the previous Hub answered stays apart as previous_hub as long as its originals do, so the user
     * can still free them (#3 PR8 decision Q1); it goes to no Hub again. What the previous Hub's answers started, a
     * retention or retry answers in a row, means nothing to the new one; that a Hub took a commit still to send does
     * (#218 decision 7). The next pass takes the new Hub's epoch as the base epoch. The copies fetched from the previous
     * Hub go too.
     */
    fun changeHub() {
        reading.value = FeedRead.AGAIN
        db.inTransaction(::forgetHub)
        moved.update { it + 1 }
        copies.clear()
    }

    private fun forgetHub() {
        // While the delete that tells of it is here still.
        db.outbox().removeRefusedCreatesOfDeleted(ANSWERED)
        db.syncMeta().clear()
        db.cache().clear()
        db.outbox().forgetAnswers()
        db.outbox().removeInExceptCommits(KEPT_AS_SENT)
        for (row in db.outbox().inStates(KEPT_AS_SENT)) {
            db.outbox().move(row.seq, TransferState.of(row.state).after(OutboxEvent.HUB_CHANGED).column)
        }
        for (row in db.outbox().inState(TransferState.REJECTED.column)) {
            db.outbox().requeue(row.seq, TransferState.REJECTED.after(OutboxEvent.HUB_CHANGED).column)
        }
    }

    /**
     * Keeps why the sync stopped until the user acts; passes answer with it and ask the Hub nothing until [resume].
     * Before the first GET /v1/hub there is no standing to keep it with, so nothing is kept.
     */
    fun stop(reason: String) {
        db.syncMeta().setStopped(reason)
    }

    /** The user acted on a stop, as by pairing again, or the stop no longer holds: the next pass asks the Hub again. */
    fun resume() {
        db.syncMeta().setStopped(null)
    }

    /** Sets a Mutation aside that makes the Hub refuse any batch it is in; the user sees it with the rejected. */
    fun refuse(mutationId: String): Unit = db.inTransaction {
        val row = db.outbox().byMutationId(mutationId) ?: return@inTransaction
        val to = TransferState.of(row.state).after(OutboxEvent.UNSENDABLE)
        if (to.column != row.state) db.outbox().move(row.seq, to.column)
        db.outbox().removeRefusedCreatesOfDeleted()
    }

    /**
     * Forgets settled Mutations answered more than SENT_RETENTION_DAYS ago (D24). An answer the Hub decided starts the
     * retention again, a duplicate only when no answer came before. Either comes no earlier than the Hub applied the
     * Mutation, so a restore from a backup younger than SENT_RETENTION_DAYS loses nothing kept here; and within 30 days
     * of that unless every answer was lost meanwhile, so the Hub, which keeps a result 90 days, still remembers it.
     */
    fun forgetSent(): Int {
        // While the delete that tells of it is here still.
        db.outbox().removeRefusedCreatesOfDeleted(ANSWERED)
        return db.outbox().forget(clock.millis() - Duration.ofDays(SENT_RETENTION_DAYS).toMillis())
    }

    fun backlog(): Backlog = Backlog(
        pendingCaptures = db.captures().unacknowledged(),
        pendingMutations = db.outbox().count(UNSENT),
        rejectedMutations = db.outbox().count(listOf(TransferState.REJECTED.column)),
        cacheBytes = db.cache().bytes(),
        blobBytes = db.blobs().bytes(),
    )

    /** Blobs the Hub does not have yet, oldest first. */
    fun uploads(): List<Upload> =
        db.blobs().unstored().map { Upload(it.sha256, it.size, TransferState.of(it.state), files.file(it.sha256)) }

    fun onUpload(sha256: String, event: BlobEvent) {
        if (event == BlobEvent.COPY_LOST) return lose(sha256)
        db.inTransaction { moveBlob(sha256, event) }
    }

    /** The next batch of POST /v1/mutations: pending Mutations in the order they were made. */
    fun nextBatch(max: Int = MAX_BATCH): List<Outgoing> =
        db.outbox().pending(max).map { Outgoing(it.mutationId, it.body) }

    /** The Mutation the next batch starts with. */
    fun firstPending(): String? = db.outbox().pending(1).firstOrNull()?.mutationId

    /** A create refused and its row's delete may be answered in either order, so what the two leave is looked at after each batch. */
    fun onResults(results: List<MutationResult>) = db.inTransaction {
        results.forEach(::answer)
        db.outbox().removeRefusedCreatesOfDeleted()
    }

    /** Marks the start of a pull: Mutations applied before it leave the overlay when it finishes (decision 5). */
    fun beginPull() {
        if (standing()?.cursor == 0L) reading.value = FeedRead.AGAIN
        db.inTransaction { moveAll(TransferState.ACKED, OutboxEvent.PULL_BEGUN) }
    }

    /**
     * Writes one changes page over entity_cache and moves the cursor; the last page finishes the pull.
     * Rows of every entity are kept, so a later version reads the ones this version does not without a since=0.
     * Once the cache holds the whole feed again, the copies of Blobs no row opens go: that is how a purge reaches them.
     * Before that, as after an epoch change, the cache does not tell. What was refused for a missing target goes again
     * with the last page, once the cache has the target (#253).
     */
    fun applyPage(page: ChangesPage) {
        db.inTransaction { cache(page) }
        if (page.hasMore) return
        reading.value = FeedRead.WHOLE
        copies.prune(::opened)
    }

    /**
     * The Blobs a screen may open: each cached Attachment's, and each cached Artifact's body. A row this build cannot
     * read names every sha256 its text holds, so their copies stay.
     */
    private fun opened(): Set<String> =
        db.cache().rowsOfAny(listOf(EntityName.ATTACHMENT.value, EntityName.ARTIFACT.value)).flatMapTo(HashSet()) { row ->
            if (row.entity == EntityName.ATTACHMENT.value) {
                row.names(Attachment.serializer(), Attachment::blobSha256)
            } else {
                row.names(Artifact.serializer(), Artifact::contentBlob)
            }
        }

    private fun <T> CachedRow.names(serializer: KSerializer<T>, member: (T) -> String): List<String> = try {
        listOf(member(wireJson.decodeFromString(serializer, data)))
    } catch (unreadable: IllegalArgumentException) {
        SHA256_TEXT.findAll(data).map { it.value }.toList()
    }

    private fun cache(page: ChangesPage) {
        check(db.syncMeta().setCursor(page.nextSince) == 1) { "a changes page arrived before the Hub is known" }
        for (change in page.changes) {
            val data = change.data
            if (change.deleted || data == null) {
                db.cache().remove(change.entity.value, change.id)
            } else {
                db.cache().put(CachedRow(change.entity.value, change.id, change.rev, data.toString()))
            }
        }
        if (page.hasMore) return
        moveAll(TransferState.PULLING, OutboxEvent.PULL_DONE)
        // No answer comes any more to a create and its delete that the build before #261 left here answered.
        db.outbox().removeRefusedCreatesOfDeleted(ANSWERED)
        sendAgainWhatFoundItsTargets()
    }

    /**
     * Sends each capture.commit and Relation again that the Hub refused with link_target_missing and whose every target
     * the cache now holds: after a restore a target comes back with the device that made it, or later from this one
     * (#253). The Hub judges it anew. A target in the trash is there for the Hub too, and a purged one leaves no row, so
     * what can never be taken is not asked for again. One whose row the user deleted since stays, whatever its targets.
     */
    private fun sendAgainWhatFoundItsTargets() {
        for (row in db.outbox().inState(TransferState.REJECTED.column)) {
            if (row.missesTargets().let { it.isEmpty() || !it.all(::isCached) }) continue
            if (db.outbox().lastOf(row.entity, row.entityId)?.op == "delete") continue
            db.sendAgain(row, TransferState.REJECTED.after(OutboxEvent.TARGETS_BACK))
        }
    }

    /**
     * The targets of a Mutation refused with link_target_missing, empty for one refused otherwise. A result or a body
     * this build cannot read gives none: thrown here, it would stop every pull.
     */
    private fun OutboxRow.missesTargets(): List<String> = try {
        val refusal = result?.let { wireJson.decodeFromString(MutationResult.serializer(), it).decided() }
        if (refusal?.reason != RejectReason.LINK_TARGET_MISSING) {
            emptyList()
        } else {
            wireJson.decodeFromString(MutationSerializer, body).targets
        }
    } catch (unreadable: IllegalArgumentException) {
        emptyList()
    }

    /** Whether the cache holds the row [ref], "entity:id", names. */
    private fun isCached(ref: String): Boolean = db.cache().get(ref.substringBefore(':'), ref.substringAfter(':')) != null

    private fun answer(result: MutationResult) {
        val row = db.outbox().byMutationId(result.mutationId) ?: return
        val decided = result.decided()
        val event = when (decided.result) {
            MutationOutcome.APPLIED -> OutboxEvent.APPLIED
            MutationOutcome.CONFLICT ->
                if (decided.appliedFields.isNullOrEmpty()) OutboxEvent.CONFLICTED else OutboxEvent.PARTLY_APPLIED
            MutationOutcome.REJECTED -> when {
                takenBefore(row, decided.reason) -> OutboxEvent.APPLIED
                decided.conflictRecordIds.isNullOrEmpty() -> OutboxEvent.REFUSED
                else -> OutboxEvent.RECORDED
            }
            MutationOutcome.RETRY -> missingBlobsEvent(row, result.missingBlobs.orEmpty())
            else -> null
        } ?: return
        val from = TransferState.of(row.state)
        val to = from.after(event)
        if (to == from) return
        val missing = result.missingBlobs.orEmpty()
        when (event) {
            OutboxEvent.BLOBS_MISSING -> {
                db.outbox().retried(row.seq, to.column, row.retries + 1)
                for (sha256 in missing) {
                    db.blobs().addIfAbsent(BlobRow(sha256, files.file(sha256).length(), TransferState.STORED.column))
                    moveBlob(sha256, BlobEvent.HUB_LOST_BLOB)
                }
            }
            OutboxEvent.BLOBS_GONE -> {
                db.outbox().end(row.seq, to.column, encode(result))
                hubLost(missing)
            }
            OutboxEvent.BLOBS_PARTLY_GONE -> {
                val (left, gone) = copies(row.entityId)
                db.replaceCommit(row, gone.toSet(), to)
                for (sha256 in left) {
                    db.blobs().addIfAbsent(BlobRow(sha256, files.file(sha256).length(), TransferState.STORED.column))
                }
                hubLost(missing)
                db.settleHeldCommits()
            }
            OutboxEvent.RETRIES_SPENT -> db.outbox().end(row.seq, to.column, encode(result))
            else -> {
                val kept = if (event == OutboxEvent.REFUSED) row.refusal(result) else encode(result)
                if (result.result == MutationOutcome.DUPLICATE) {
                    db.outbox().remembered(row.seq, to.column, kept, clock.millis())
                } else {
                    db.outbox().decided(row.seq, to.column, kept, clock.millis())
                }
            }
        }
    }

    /**
     * Whether an id_reuse says that the Hub has the Capture. Only this device makes its id, and a new commit names only
     * files the one before did ([replaceCommit]), so once a Hub took one, other content under the id is that Capture
     * with at least the files of [row], but those purged there (#218).
     */
    private fun takenBefore(row: OutboxRow, reason: RejectReason?): Boolean =
        row.op == "capture.commit" && row.answeredAtMs != null && reason == RejectReason.ID_REUSE

    /**
     * Blobs the Hub does not have, some of them gone here: each goes up again, or its row goes once no Capture on its
     * way needs it.
     */
    private fun hubLost(missing: List<String>) {
        for (sha256 in missing) {
            if (files.has(sha256) || db.captures().stillNeed(sha256)) {
                moveBlob(sha256, BlobEvent.HUB_LOST_BLOB)
            } else {
                db.blobs().remove(sha256)
            }
        }
    }

    /** The Blobs of a Capture whose copy is on this device, and those whose copy is gone. */
    private fun copies(captureId: String): Pair<List<String>, List<String>> = db.captures().blobsOf(captureId).partition(files::has)

    /** Whether some copies of a Capture are gone from this device and others are not. */
    private fun partlyGone(captureId: String): Boolean = copies(captureId).let { (left, gone) -> left.isNotEmpty() && gone.isNotEmpty() }

    /**
     * A capture.commit the Hub answers retry missing_blobs uploads them and goes again, unless a copy is gone or this
     * is its COMMIT_RETRIES-th retry answer in a row (MULTI-DEVICE §3.3). An upload that fails meanwhile is no answer
     * and keeps the commit held, so it does not count. A Hub took one that has answered_at_ms, whose gone copies a purge
     * or "free up space" took: it goes on with those left (#218 decision 7).
     */
    private fun missingBlobsEvent(row: OutboxRow, missing: List<String>): OutboxEvent? = when {
        row.entity != EntityName.CAPTURE.value || missing.isEmpty() -> null
        row.answeredAtMs != null && partlyGone(row.entityId) -> OutboxEvent.BLOBS_PARTLY_GONE
        !missing.all(files::has) -> OutboxEvent.BLOBS_GONE
        row.retries + 1 >= COMMIT_RETRIES -> OutboxEvent.RETRIES_SPENT
        else -> OutboxEvent.BLOBS_MISSING
    }

    private fun moveBlob(sha256: String, event: BlobEvent) {
        val row = db.blobs().get(sha256) ?: return
        val to = TransferState.of(row.state).after(event)
        if (to.column == row.state) return
        db.blobs().move(sha256, to.column)
        if (to == TransferState.STORED) db.settleHeldCommits()
    }

    /**
     * The uploader found the copy of a Blob the Hub does not have yet gone, or the Hub found the bytes it got
     * different. Hashed again here, a copy that still holds its bytes is uploaded again; otherwise its row and then
     * the file go, with no capture putting the same bytes back between (#136).
     */
    private fun lose(sha256: String) {
        if (db.blobs().get(sha256)?.state.let { it == null || it == TransferState.STORED.column }) return
        if (files.verify(sha256)) return db.inTransaction { moveBlob(sha256, BlobEvent.SESSION_LOST) }
        val forgotten = files.forget {
            if (files.verify(sha256)) {
                db.inTransaction { moveBlob(sha256, BlobEvent.SESSION_LOST) }
                return@forget emptySet()
            }
            db.inTransaction {
                if (db.blobs().get(sha256)?.state == TransferState.STORED.column) return@inTransaction emptySet()
                db.blobs().remove(sha256)
                db.settleHeldCommits()
                setOf(sha256)
            }
        }
        for ((copy, failure) in forgotten.left) Log.w(TAG, "the lost copy $copy was not deleted", failure)
    }

    private fun moveAll(state: TransferState, event: OutboxEvent) {
        val to = state.after(event)
        for (row in db.outbox().inState(state.column)) db.outbox().move(row.seq, to.column)
    }

    private fun encode(result: MutationResult): String = wireJson.encodeToString(MutationResult.serializer(), result)

    companion object {
        const val MAX_BATCH = 200
        private const val TAG = "SyncStore"
        private val SHA256_TEXT = Regex("[0-9a-f]{64}")

        /** How many retry answers in a row a capture.commit gets, its Blobs uploaded, before it goes to the rejected list. */
        const val COMMIT_RETRIES = 3

        private val UNSENT = listOf(TransferState.HELD.column, TransferState.PENDING.column)

        /** Mutations the Hub applied or kept in a ConflictRecord: what a restored Hub may have lost (D24). */
        private val KEPT_AS_SENT = listOf(
            TransferState.ACKED.column,
            TransferState.PULLING.column,
            TransferState.SETTLED.column,
        )

        /** Mutations the Hub answered: none of them is still to be sent. */
        private val ANSWERED = KEPT_AS_SENT + TransferState.REJECTED.column
    }
}
