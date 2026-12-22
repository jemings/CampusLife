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
 * Drops the local copies of originals the Hub holds (decision 8, D14), and of those it purged (#218). A copy is kept per
 * sha256 and goes only when every Attachment of it lets it go ([Standing]). Nothing the Hub has not acknowledged goes,
 * whatever the settings.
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

    /** What one Attachment says of its copy, read from the rows each time and kept nowhere (#218). */
    private sealed interface Standing {
        /** The Hub has not acknowledged it: the copy stays. */
        data object Unsent : Standing

        /** Only the previous Hub acknowledged it: only the user drops the copy (#3 PR8 decision Q1). */
        data object PreviousHubOnly : Standing

        /** The Hub acknowledged it, and this device knows of no backup of it: only the user drops the copy. */
        data object NotBackedUp : Standing

        data class BackedUp(val at: Instant) : Standing

        /** The Hub purged it, so it keeps no copy: the others of the same bytes decide. */
        data object Purged : Standing
    }

    /**
     * Drops each copy whose every Attachment is purged, or in a Hub backup since retentionDays ago or more; one whose
     * Attachments are all purged goes at once. Then deletes what no row names, this time's failed deletes and earlier
     * ones included. Returns how many originals were dropped.
     */
    fun auto(): Int {
        val now = clock.instant()
        val keep = Duration.ofDays(retentionDays().toLong())
        val dropped = drop { row ->
            when (val said = standing(row)) {
                Standing.Purged -> true
                is Standing.BackedUp -> !now.isBefore(said.at.plus(keep))
                Standing.NotBackedUp, Standing.PreviousHubOnly, Standing.Unsent -> false
            }
        }
        sweep()
        return dropped
    }

    fun plan(): Plan {
        val chosen = chosen { standing(it) != Standing.Unsent }
        fun having(warned: Standing) = chosen.filterValues { rows -> rows.any { standing(it) == warned } }.keys.toSet()
        return Plan(
            files = chosen.size,
            bytes = chosen.keys.sumOf { files.file(it).length() },
            notBackedUp = having(Standing.NotBackedUp),
            previousHubOnly = having(Standing.PreviousHubOnly),
            copies = chosen.keys.toSet(),
        )
    }

    /**
     * The user's "free up space", after the warnings of [plan]: drops the copies [plan] named, each only under the
     * warnings it gave of that copy. One whose case changed since, or that came to qualify, stays until they are asked
     * again.
     */
    fun free(plan: Plan): Int = drop { row ->
        row.sha256 in plan.copies && when (standing(row)) {
            Standing.Unsent -> false
            Standing.PreviousHubOnly -> row.sha256 in plan.previousHubOnly + plan.notBackedUp
            Standing.NotBackedUp -> row.sha256 in plan.previousHubOnly + plan.notBackedUp
            is Standing.BackedUp, Standing.Purged -> true
        }
    }

    private fun standing(row: KeptAttachment): Standing = when (row.commitState) {
        TransferState.PREVIOUS_HUB.column -> Standing.PreviousHubOnly
        in COMMITTED -> when {
            purged(row) -> Standing.Purged
            else -> backedUpAt(row)?.let(Standing::BackedUp) ?: Standing.NotBackedUp
        }
        else -> Standing.Unsent
    }

    /**
     * Whether the Hub purged the Attachment: a pull that began after the Hub acknowledged its Capture ended (settled),
     * and brought the Capture but left no row of the Attachment, which only a purge takes from the feed.
     */
    private fun purged(row: KeptAttachment): Boolean =
        row.commitState in COMMITTED && row.feedRow == null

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

    /** When the Hub put the Attachment in a backup, from its feed row; null before that, or with no row that reads. */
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
