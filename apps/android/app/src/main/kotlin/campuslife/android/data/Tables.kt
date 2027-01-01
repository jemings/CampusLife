package campuslife.android.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/** entity_cache: every row this phone, the owner, has (D50); data is the row's canonical JSON, rev the change_seq of its last write. */
@Entity(tableName = "entity_cache", primaryKeys = ["entity", "id"])
data class CachedRow(
    val entity: String,
    val id: String,
    val rev: Long,
    val data: String,
)

/** mutation_outbox: a Mutation the owner applied, with its [result]. [body] loses its content once what it is of is gone (D50). */
@Entity(
    tableName = "mutation_outbox",
    indices = [Index(value = ["mutation_id"], unique = true), Index(value = ["entity", "entity_id"])],
)
data class OutboxRow(
    @PrimaryKey(autoGenerate = true) val seq: Long = 0,
    @ColumnInfo(name = "mutation_id") val mutationId: String,
    val op: String,
    val entity: String,
    @ColumnInfo(name = "entity_id") val entityId: String,
    val body: String,
    val state: String = SETTLED,
    val result: String? = null,
    @ColumnInfo(name = "answered_at_ms") val answeredAtMs: Long? = null,
    val retries: Int = 0,
) {
    companion object {
        /** The one state a Mutation of the owner has: its result is in entity_cache. */
        const val SETTLED = "settled"
    }
}

/** local_capture: a Capture that still takes files; draft is its capture/commit without attachments. It goes with its capture.commit. */
@Entity(tableName = "local_capture")
data class LocalCapture(
    @PrimaryKey val id: String,
    val seal: String = OPEN,
    val draft: String,
) {
    companion object {
        /** The one seal a row here has on the owner. */
        const val OPEN = "open"
    }
}

/** local_attachment: a file of a [LocalCapture]; body is its capture/commit_attachment JSON. */
@Entity(
    tableName = "local_attachment",
    foreignKeys = [
        ForeignKey(
            entity = LocalCapture::class,
            parentColumns = ["id"],
            childColumns = ["capture_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["capture_id", "position"], unique = true), Index(value = ["sha256"])],
)
data class LocalAttachment(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "capture_id") val captureId: String,
    val position: Int,
    val sha256: String,
    val body: String,
)

/** owner: who this owner is, one row, and the change_seq of its last write. */
@Entity(tableName = "owner")
data class OwnerRow(
    @PrimaryKey val id: Int = 0,
    @ColumnInfo(name = "hub_id") val hubId: String,
    val epoch: String,
    @ColumnInfo(name = "device_id") val deviceId: String,
    @ColumnInfo(name = "change_seq") val changeSeq: Long = 0,
)

/** tombstone: a row that is gone, kept for good. */
@Entity(tableName = "tombstone", primaryKeys = ["entity", "id"])
data class TombstoneRow(
    val entity: String,
    val id: String,
    val rev: Long,
    @ColumnInfo(name = "purged_at") val purgedAt: String?,
)

/** created_content: the sha256 of what a row was first created with. */
@Entity(tableName = "created_content", primaryKeys = ["entity", "id"])
data class CreatedRow(
    val entity: String,
    val id: String,
    @ColumnInfo(name = "content_sha256") val contentSha256: String,
)

/**
 * purged_blob: an original that a purge took the rows of and whose file, [writtenMs], is still to be deleted ([OwnerDevice.purge]).
 * Nothing else is a reason to delete one.
 */
@Entity(tableName = "purged_blob")
data class PurgedBlob(
    @PrimaryKey val sha256: String,
    @ColumnInfo(name = "written_ms") val writtenMs: Long,
)

/** emptied_log: the change_seq of the owner as the -wal was last emptied ([OwnerDevice.look]), one row. */
@Entity(tableName = "emptied_log")
data class EmptiedLog(
    @PrimaryKey val id: Int = 0,
    @ColumnInfo(name = "change_seq") val changeSeq: Long,
)

/** owner_look: how far the owner had written once it had seen [steadyMs] of time pass ([OwnerDevice.look]). */
@Entity(tableName = "owner_look")
data class LookRow(
    @PrimaryKey @ColumnInfo(name = "steady_ms") val steadyMs: Long,
    @ColumnInfo(name = "elapsed_ms") val elapsedMs: Long,
    @ColumnInfo(name = "change_seq") val changeSeq: Long,
    @ColumnInfo(name = "outbox_seq") val outboxSeq: Long,
)
