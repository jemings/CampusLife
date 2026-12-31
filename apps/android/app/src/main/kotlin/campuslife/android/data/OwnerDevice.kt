package campuslife.android.data

import android.util.Log
import campuslife.owner.Owner
import campuslife.owner.Purge
import campuslife.wire.EntityName
import campuslife.wire.Mutation
import campuslife.wire.MutationOutcome
import campuslife.wire.MutationResult
import campuslife.wire.MutationSerializer
import campuslife.wire.wireJson
import java.time.Clock
import java.time.Duration
import java.util.UUID

/** The owner did not apply a Mutation the app made, and nothing of the write it was part of was stored. */
class NotApplied(val result: MutationResult) : IllegalStateException("the owner answered ${result.result} for ${result.reason}")

/**
 * This phone as the owner of the data (D50): every write of a row is a [write] or a [purge] here, and nothing else deletes
 * an original.
 *
 * [elapsed] is how long the phone has run since it started, asleep too, in ms (SystemClock.elapsedRealtime). It goes on
 * while the user sets [clock], which is why [look] trusts it with what goes for good.
 */
class OwnerDevice(
    internal val db: CampusLifeDatabase,
    private val files: BlobFiles,
    private val clock: Clock,
    private val elapsed: () -> Long,
) {
    private val owner = Owner(RoomOwnerStore(db, clock::millis), clock::instant, files::has)

    /** What a [write] can do; it reads the rows itself. */
    inner class Writing internal constructor() {
        /**
         * Applies [mutation], after those applied before it in this write.
         *
         * @throws NotApplied when the owner refuses it, which ends the write.
         */
        fun apply(mutation: Mutation): MutationResult {
            val answer = owner.apply(listOf(wireJson.encodeToString(MutationSerializer, mutation)), identity().deviceId).single()
            val result = wireJson.decodeFromString(MutationResult.serializer(), answer)
            if (result.result != MutationOutcome.APPLIED && result.result != MutationOutcome.CONFLICT) throw NotApplied(result)
            return result
        }
    }

    private val writing = Writing()

    /**
     * Runs [work] in one transaction: all it applied and wrote is stored, or, when it throws, none. No original goes meanwhile,
     * as the owner takes a Capture only while its files are here. It may be called within another write.
     */
    fun <T> write(work: Writing.() -> T): T {
        check(files.held || !db.inTransaction()) { "a write began within a transaction that does not hold the files" }
        return files.hold { db.inTransaction { writing.work() } }
    }

    /** Who this owner is. The first to ask makes it, once for the database. */
    fun identity(): OwnerRow = db.inTransaction {
        db.owner().get() ?: OwnerRow(hubId = newId(), epoch = newId(), deviceId = newId()).also(db.owner()::begin)
    }

    /**
     * Removes every trace of the Blob [sha256]: its rows in one transaction, then its file. If the process dies between them,
     * the next [look] finds a file no row names. The Items written from it stay but for [itemIds] ([Owner.purge]).
     */
    fun purge(sha256: String, itemIds: Set<String> = emptySet()): Purge = files.hold {
        // An original only the list of BlobFiles keeps is one whose rows were lost, and no screen shows it to be purged.
        if (sha256 !in named()) return@hold Purge.Refused(Purge.Why.NOTHING_HELD)
        files.disown(sha256)
        val purge = owner.purge(sha256, itemIds)
        if (purge is Purge.Purged) told(files.sweep(among = purge.removedBlobs.toSet(), ::named))
        purge
    }

    /**
     * What is looked at once a day and as the app starts: the Items whose thirty days in the trash are over go, and so do the
     * originals no row names and the answers older than sixty days (D24, D50).
     *
     * What goes here is gone for good, so no time the user set is enough. An Item goes when [clock] says that it was deleted
     * thirty days ago and this phone has also run for thirty days since: a clock set ahead and back lets nothing go early,
     * and time the phone is off is not counted, so what goes may go later. The answers go by the time run alone.
     */
    fun look() {
        val marks = mark()
        val now = marks.first().steadyMs
        fun last(before: Duration): LookRow? = marks.firstOrNull { it.steadyMs <= now - before.toMillis() }
        last(TRASH)?.let { owner.expireTrash(writtenUpTo = it.changeSeq) }
        last(ANSWERS)?.let { db.outbox().forget(it.outboxSeq) }
        told(files.sweep(named = ::named))
    }

    /** Notes how far the owner has written by now, and returns these notes, the last first. */
    private fun mark(): List<LookRow> = db.inTransaction {
        identity()
        val before = db.owner().looks()
        val last = before.firstOrNull()
        val now = elapsed()
        // A phone started again counts from 0, and then at least that long has passed.
        val passed = if (last == null) 0 else if (now >= last.elapsedMs) now - last.elapsedMs else now
        val next = LookRow((last?.steadyMs ?: 0) + passed, now, db.owner().changeSeq(), db.outbox().lastSeq())
        // One a day is enough, and none before the last that is sixty days old is asked for again.
        if (last != null && before.size > 1 && last.steadyMs - before[1].steadyMs < DAY.toMillis()) db.owner().removeLook(last.steadyMs)
        before.filter { it.steadyMs <= next.steadyMs - ANSWERS.toMillis() }.drop(1).forEach { db.owner().removeLook(it.steadyMs) }
        db.owner().put(next)
        db.owner().looks()
    }

    /**
     * The sha256 of every Blob a row names: the files of the Captures, those of one not finished yet, and all an Artifact or
     * a layer of handwriting names in any place. A Locator in an Item is no name: a purge leaves it there, marked, once
     * the Blob is gone. A row that should name a Blob and does not is not understood, so then this throws.
     */
    private fun named(): Set<String> = buildSet {
        addAll(db.captures().blobs())
        for (row in db.cache().rowsOfAny(NAMING)) {
            val names = SHA256.findAll(row.data).map { it.value }.toList()
            check(names.isNotEmpty() || row.entity != EntityName.ATTACHMENT.value) { "attachment ${row.id} names no Blob" }
            addAll(names)
        }
    }

    private fun told(swept: BlobFiles.Swept) {
        for ((name, failure) in swept.left) Log.w(TAG, "$name was not deleted; the next look tries again", failure)
        swept.listUnread?.let { Log.w(TAG, "no original went, as those to be kept could not be listed", it) }
    }

    private companion object {
        const val TAG = "OwnerDevice"
        val TRASH: Duration = Duration.ofDays(30)
        val ANSWERS: Duration = Duration.ofDays(60)
        val DAY: Duration = Duration.ofDays(1)
        val NAMING = listOf(EntityName.ATTACHMENT.value, EntityName.ARTIFACT.value, EntityName.ANNOTATION_LAYER.value)
        val SHA256 = Regex("\\b[0-9a-f]{64}\\b")

        fun newId(): String = UUID.randomUUID().toString()
    }
}
