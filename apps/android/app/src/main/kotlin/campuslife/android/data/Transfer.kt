package campuslife.android.data

import campuslife.android.data.TransferState.ACKED
import campuslife.android.data.TransferState.HELD
import campuslife.android.data.TransferState.PENDING
import campuslife.android.data.TransferState.PREVIOUS_HUB
import campuslife.android.data.TransferState.PULLING
import campuslife.android.data.TransferState.REJECTED
import campuslife.android.data.TransferState.RETRY_WAIT
import campuslife.android.data.TransferState.SETTLED
import campuslife.android.data.TransferState.STORED
import campuslife.android.data.TransferState.UPLOADING
import campuslife.android.data.TransferState.WAITING

/** Where a blob_transfer or mutation_outbox row stands; [column] is its text in the state column. */
enum class TransferState(val column: String) {
    WAITING("waiting"),
    UPLOADING("uploading"),
    RETRY_WAIT("retry_wait"),
    STORED("stored"),
    HELD("held"),
    PENDING("pending"),
    ACKED("acked"),
    PULLING("pulling"),
    SETTLED("settled"),
    REJECTED("rejected"),

    /**
     * A capture.commit the previous Hub answered, kept after the user moved to another Hub (decision B) as long as its
     * originals are: it is not sent, and only the user's "free up space" drops its originals (#3 PR8 decision Q1).
     */
    PREVIOUS_HUB("previous_hub"),
    ;

    fun after(event: TransferEvent): TransferState = TRANSITIONS[this to event] ?: this

    companion object {
        fun of(column: String): TransferState = entries.first { it.column == column }
    }
}

sealed interface TransferEvent

/** What an upload call learned about one Blob. */
enum class BlobEvent : TransferEvent {
    SESSION_OPENED,
    HUB_HAS_BLOB,
    SESSION_LOST,
    DEFERRED,
    HUB_LOST_BLOB,

    /**
     * The copy is not there (ENOENT), or the Hub answered hash_mismatch; the store hashes the copy again before
     * it drops anything. A read that fails and may pass is DEFERRED.
     */
    COPY_LOST,
}

/** What a mutation result or a pull means for one outbox row. */
enum class OutboxEvent : TransferEvent {
    APPLIED,

    /** A conflict in which no key was written. */
    CONFLICTED,

    /**
     * A refusal the Hub kept in a ConflictRecord (conflict_record_ids, as for a patch to a deleted entity): kept as
     * sent, so a restored Hub gets it again, and not with the rejected (D24).
     */
    RECORDED,

    /** A conflict in which the Hub wrote applied_fields. */
    PARTLY_APPLIED,
    REFUSED,
    BLOBS_MISSING,
    BLOBS_GONE,

    /**
     * Copies a capture.commit names are gone from this device and others are not, and a Hub took it before: a commit of
     * those left takes its place (#218 decision 7).
     */
    BLOBS_PARTLY_GONE,

    /** A capture.commit got its COMMIT_RETRIES-th retry answer in a row, its Blobs uploaded after each (D24). */
    RETRIES_SPENT,
    BLOBS_STORED,

    /** A Blob of a held capture.commit can no longer be uploaded from this device. */
    BLOB_LOST,

    /** The Hub refused the whole batch for this Mutation alone (400), so no result will ever come for it. */
    UNSENDABLE,
    PULL_BEGUN,
    PULL_DONE,

    /** The Hub answered 409 epoch_changed: a Mutation kept as sent goes to it again; the rejected stay as they are (D24). */
    EPOCH_CHANGED,

    /** The whole feed is read and holds every row that a Mutation refused with link_target_missing names (#253). */
    TARGETS_BACK,

    /** The device paired with another Hub: a Mutation the previous Hub refused goes to the new one (decision B). */
    HUB_CHANGED,
}

/** The one table every transfer row moves by; a pair it does not list leaves the row where it is. */
val TRANSITIONS: Map<Pair<TransferState, TransferEvent>, TransferState> = mapOf(
    (WAITING to BlobEvent.SESSION_OPENED) to UPLOADING,
    (RETRY_WAIT to BlobEvent.SESSION_OPENED) to UPLOADING,
    (WAITING to BlobEvent.HUB_HAS_BLOB) to STORED,
    (UPLOADING to BlobEvent.HUB_HAS_BLOB) to STORED,
    (RETRY_WAIT to BlobEvent.HUB_HAS_BLOB) to STORED,
    (UPLOADING to BlobEvent.SESSION_LOST) to WAITING,
    (WAITING to BlobEvent.DEFERRED) to RETRY_WAIT,
    (UPLOADING to BlobEvent.DEFERRED) to RETRY_WAIT,
    (STORED to BlobEvent.HUB_LOST_BLOB) to WAITING,
    (PENDING to OutboxEvent.APPLIED) to ACKED,
    (PENDING to OutboxEvent.CONFLICTED) to SETTLED,
    (PENDING to OutboxEvent.RECORDED) to SETTLED,
    (PENDING to OutboxEvent.PARTLY_APPLIED) to ACKED,
    (PENDING to OutboxEvent.REFUSED) to REJECTED,
    (PENDING to OutboxEvent.BLOBS_MISSING) to HELD,
    (PENDING to OutboxEvent.BLOBS_GONE) to REJECTED,
    (PENDING to OutboxEvent.BLOBS_PARTLY_GONE) to HELD,
    (PENDING to OutboxEvent.RETRIES_SPENT) to REJECTED,
    (HELD to OutboxEvent.BLOBS_STORED) to PENDING,
    (HELD to OutboxEvent.BLOB_LOST) to REJECTED,
    (ACKED to OutboxEvent.PULL_BEGUN) to PULLING,
    (PULLING to OutboxEvent.PULL_DONE) to SETTLED,
    (PENDING to OutboxEvent.UNSENDABLE) to REJECTED,
    (ACKED to OutboxEvent.EPOCH_CHANGED) to PENDING,
    (PULLING to OutboxEvent.EPOCH_CHANGED) to PENDING,
    (SETTLED to OutboxEvent.EPOCH_CHANGED) to PENDING,
    (REJECTED to OutboxEvent.TARGETS_BACK) to PENDING,
    (REJECTED to OutboxEvent.HUB_CHANGED) to PENDING,
    (ACKED to OutboxEvent.HUB_CHANGED) to PREVIOUS_HUB,
    (PULLING to OutboxEvent.HUB_CHANGED) to PREVIOUS_HUB,
    (SETTLED to OutboxEvent.HUB_CHANGED) to PREVIOUS_HUB,
)
