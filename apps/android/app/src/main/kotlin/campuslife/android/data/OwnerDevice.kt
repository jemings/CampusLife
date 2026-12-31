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
import java.io.IOException
import java.time.Clock
import java.time.Duration
import java.util.UUID

/** The owner did not apply a Mutation the app made, and nothing of the write it was part of was stored. */
class NotApplied(val result: MutationResult) : IllegalStateException("the owner answered ${result.result} for ${result.reason}")

/**
 * This phone as the owner of the data (D50): every write of a row is a [write] or a [purge] here, and an original goes for a
 * [purge] alone.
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
    private val owner = Owner(RoomOwnerStore(db, clock::millis), clock::instant, files::has, files::typeOf)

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

        /** Lets go for good of those of [itemIds] that are in the trash, with their words; returns the ids of those that went ([Owner.letGo]). */
        fun letGo(itemIds: Set<String>): Set<String> = owner.letGo(itemIds).toSet()
    }

    private val writing = Writing()

    /**
     * Runs [work] in one transaction: all it applied and wrote is stored, or, when it throws, none. No original goes meanwhile,
     * as the owner takes a Capture only while its files are here. It may be called within another write.
     */
    fun <T> write(work: Writing.() -> T): T {
        check(files.held || !db.inTransaction()) { "a write began within a transaction that does not hold the files" }
        return files.hold { db.inTransaction { writing.work().also { keepNamed() } } }
    }

    /**
     * A Blob a row names again is no more to go, from the transaction that names it on: were its row lost later, what an
     * earlier purge wrote down would take the new original.
     */
    private fun keepNamed() {
        for ((sha256) in db.owner().purgedBlobs()) if (isNamed(sha256)) db.owner().removePurged(sha256)
    }

    /** Who this owner is. The first to ask makes it, once for the database. */
    fun identity(): OwnerRow = db.inTransaction {
        db.owner().get() ?: OwnerRow(hubId = newId(), epoch = newId(), deviceId = newId()).also(db.owner()::begin)
    }

    /**
     * Removes the Blob [sha256]: its rows in one transaction, which writes down that its file is to go, then the file. If the
     * process dies between them, the next [look] goes on from what was written down. The Items written from it stay but for
     * [itemIds] ([Owner.purge]), and so do the words [Review.makeItem] copied into an Item (PR5 of #311 decides on them).
     *
     * This is the only thing an original goes for. That no row names one is no reason: rows may be lost with nothing said, and
     * the original is then all there is.
     */
    fun purge(sha256: String, itemIds: Set<String> = emptySet()): Purge {
        check(!db.inTransaction()) { "a purge began within a transaction, whose failure would bring back its rows and not its file" }
        return files.hold {
            // No screen shows an original no row names, to be purged.
            if (!isNamed(sha256)) return@hold Purge.Refused(Purge.Why.NOTHING_HELD)
            val purge = db.inTransaction {
                owner.purge(sha256, itemIds).also { if (it is Purge.Purged) it.removedBlobs.forEach(::writeDown) }
            }
            if (purge is Purge.Purged) finishPurges()
            purge
        }
    }

    private fun writeDown(removed: String) {
        files.writtenMs(removed)?.let { db.owner().put(PurgedBlob(removed, it)) }
    }

    /** Deletes the files the purges wrote down. What fails stays written down for the next time. */
    private fun finishPurges() = files.hold {
        for ((sha256, writtenMs) in db.owner().purgedBlobs()) {
            try {
                if (!isNamed(sha256)) files.delete(sha256, writtenMs)
                db.owner().removePurged(sha256)
            } catch (failure: IOException) {
                Log.w(TAG, "$sha256 was not deleted; the next look tries again", failure)
            }
        }
    }

    /**
     * What is looked at once a day and as the app starts: the Items whose thirty days in the trash are over go, and so do the
     * answers older than sixty days (D24, D50); the purges and copies a process that died left are ended.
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
        finishPurges()
        for ((name, failure) in files.dropParts()) Log.w(TAG, "$name was not deleted; the next look tries again", failure)
    }

    /**
     * The originals no row names, as when a damaged database took their rows along or the app died before it wrote them.
     * They stay.
     */
    fun unnamed(): List<String> = files.hold {
        val named = HashSet(db.captures().blobs())
        for (row in db.cache().rowsOfAny(NAMING)) SHA256.findAll(row.data).mapTo(named) { it.value }
        (files.all() - named - db.owner().purgedBlobs().map { it.sha256 }.toSet()).toList()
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
     * Whether a row names the Blob [sha256]: a file of a Capture, one not finished yet too, or what an Artifact or a layer of
     * handwriting names in any place. A Locator in an Item is no name: a purge leaves it there, marked, once the Blob is gone.
     */
    private fun isNamed(sha256: String): Boolean = db.captures().hasBlob(sha256) || db.cache().anyHolds(NAMING, sha256)

    internal companion object {
        /** How long an Item stays in the trash. */
        val TRASH: Duration = Duration.ofDays(30)

        private const val TAG = "OwnerDevice"
        private val ANSWERS: Duration = Duration.ofDays(60)
        private val DAY: Duration = Duration.ofDays(1)
        private val NAMING = listOf(EntityName.ATTACHMENT.value, EntityName.ARTIFACT.value, EntityName.ANNOTATION_LAYER.value)
        private val SHA256 = Regex("\\b[0-9a-f]{64}\\b")

        private fun newId(): String = UUID.randomUUID().toString()
    }
}
