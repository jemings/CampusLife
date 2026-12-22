package campuslife.android.data

import android.util.Log
import java.io.IOException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Drops the local copies of originals the Hub holds (decision 8, D14). A copy is kept per sha256 and goes only when every
 * Attachment of it qualifies. Nothing the Hub has not acknowledged goes, whatever the settings.
 *
 * A Capture whose every copy is gone goes too, with its capture.commit, which is kept only as long as its originals are
 * (MULTI-DEVICE §3.3); one that holds no file, such as a URL, keeps its commit.
 *
 * The rows own the files: what none of them names goes too, except the copies a database made anew found (#209).
 */
class LocalCleanup(
    private val db: CampusLifeDatabase,
    private val files: BlobFiles,
    private val clock: Clock,
    private val retentionDays: () -> Int,
) {
    /**
     * What the user's "free up space" would drop: [files] copies of [bytes] in all, the copies named by sha256 in
     * [copies], which bounds what [free] drops (#3 PR8 review). The user is warned of those in [notBackedUp], which have
     * an Attachment the Hub has not put in a backup yet ("only on the laptop"), and of those in [previousHubOnly], which
     * have one only the previous Hub acknowledged, whose backup this device cannot know of.
     */
    data class Plan(
        val files: Int,
        val bytes: Long,
        val notBackedUp: Set<String>,
        val previousHubOnly: Set<String>,
        val copies: Set<String>,
    )

    /**
     * Drops each copy whose every Attachment is committed, in a Hub backup, and was backed up retentionDays ago or more.
     * The retention counts from the backup, the latest of the three. A commit the previous Hub answered never qualifies
     * here (#3 PR8 decision Q1). Then deletes what no row names, this time's failed deletes and earlier ones included.
     * Returns how many originals the Hub holds were dropped.
     */
    fun auto(): Int {
        val now = clock.instant()
        val keep = Duration.ofDays(retentionDays().toLong())
        val dropped = drop { it.commitState in COMMITTED && backedUpAt(it)?.let { at -> !now.isBefore(at.plus(keep)) } == true }
        sweep()
        return dropped
    }

    fun plan(): Plan {
        val chosen = chosen(::freeable)
        return Plan(
            files = chosen.size,
            bytes = chosen.keys.sumOf { files.file(it).length() },
            notBackedUp = chosen.having { it.commitState in COMMITTED && backedUpAt(it) == null },
            previousHubOnly = chosen.having { it.commitState == TransferState.PREVIOUS_HUB.column },
            copies = chosen.keys.toSet(),
        )
    }

    private fun Map<String, List<KeptAttachment>>.having(one: (KeptAttachment) -> Boolean): Set<String> =
        filterValues { it.any(one) }.keys.toSet()

    /**
     * The user's "free up space", after the warnings of [plan]: drops the copies [plan] named whose every Attachment is
     * still committed. A copy that came to qualify after the user was warned stays until they are asked again.
     */
    fun free(plan: Plan): Int = drop { it.sha256 in plan.copies && freeable(it) }

    /** Committed to this Hub, or to the previous one (decision Q1); never one the Hub has not acknowledged. */
    private fun freeable(row: KeptAttachment): Boolean =
        row.commitState in COMMITTED || row.commitState == TransferState.PREVIOUS_HUB.column

    /** The copies here whose every Attachment [qualifies], by sha256. */
    private fun chosen(qualifies: (KeptAttachment) -> Boolean): Map<String, List<KeptAttachment>> =
        db.captures().keptAttachments().groupBy { it.sha256 }.filter { (sha256, rows) -> files.has(sha256) && rows.all(qualifies) }

    /**
     * Forgets the chosen copies and the Captures left with none in one transaction, then deletes the files before a
     * capture can put the same bytes back (#136): a process that dies between leaves a file nothing names, which
     * [sweep] deletes, never a row that names a deleted file.
     */
    private fun drop(qualifies: (KeptAttachment) -> Boolean): Int {
        val forgotten = files.forget {
            db.inTransaction {
                val chosen = chosen(qualifies)
                for (sha256 in chosen.keys) db.blobs().remove(sha256)
                for (captureId in chosen.values.flatten().map { it.captureId }.toSet()) {
                    if (db.captures().blobsOf(captureId).all { it in chosen || !files.has(it) }) {
                        db.outbox().removeCommitsOf(captureId)
                        db.captures().remove(captureId)
                    }
                }
                chosen.keys
            }
        }
        warn(forgotten.left)
        return forgotten.copies.size
    }

    /** Deletes the copies no row names and the parts nothing writes: what a failed or cut capture or delete left (#209). */
    private fun sweep() {
        val swept = files.sweep { db.blobs().named().toSet() }
        warn(swept.left)
        swept.listUnread?.let { Log.w(TAG, "no copy was swept: the list of those kept was not read", it) }
    }

    private fun warn(left: Map<String, IOException>) {
        for ((name, failure) in left) Log.w(TAG, "the local file $name was not deleted", failure)
    }

    /** When the Hub put the Attachment in a backup, from its feed row; null before that, or before the row came. */
    private fun backedUpAt(row: KeptAttachment): Instant? = try {
        row.feedRow?.let { Json.parseToJsonElement(it).jsonObject["backed_up_at"]?.jsonPrimitive?.contentOrNull }?.let(Instant::parse)
    } catch (_: RuntimeException) {
        null
    }

    private companion object {
        const val TAG = "LocalCleanup"
        val COMMITTED = setOf(TransferState.ACKED.column, TransferState.PULLING.column, TransferState.SETTLED.column)
    }
}
