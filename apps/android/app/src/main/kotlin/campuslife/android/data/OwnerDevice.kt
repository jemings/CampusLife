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
    /** The originals that databases name which another took the place of; null where that cannot be told. */
    private val replaced: () -> Set<String>? = { emptySet() },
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

    /** Lets go for good of those of [itemIds] that are in the trash; returns the ids of those that went. */
    fun letGo(itemIds: Set<String>): Set<String> = write { letGo(itemIds) }.also { afterCommit(::emptyLog) }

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
     * Removes the Blobs [sha256s]: their rows in one transaction, which writes down that their files are to go, then the files. If
     * the process dies between them, the next [look] goes on from what was written down. What [first] writes is of the same
     * transaction and before it. What the user is told and what else goes is of [Deleting], which asks for this.
     *
     * This is the only thing an original goes for. That no row names one is no reason: rows may be lost with nothing said, and
     * the original is then all there is. It goes when the user names it.
     */
    fun purge(sha256s: Set<String>, first: Writing.() -> Unit = {}): Purge = purging(first) { sha256s.sorted().map(owner::purge) }

    /** Removes the Capture [id] with its words, its files and the Blobs no other holds ([Owner.purgeCapture]), as [purge] does those. */
    fun purgeCapture(id: String, first: Writing.() -> Unit = {}): Purge = purging(first) { listOf(owner.purgeCapture(id)) }

    private fun purging(first: Writing.() -> Unit, purges: () -> List<Purge>): Purge {
        check(!db.inTransaction()) { "a purge began within a transaction, whose failure would bring back its rows and not its file" }
        return files.hold {
            val removed = try {
                db.inTransaction {
                    writing.first()
                    purges().flatMap { purge ->
                        when (purge) {
                            is Purge.Purged -> purge.removedBlobs.onEach(::writeDown)
                            is Purge.Refused -> throw Refusal(purge)
                        }
                    }
                }
            } catch (refusal: Refusal) {
                return@hold refusal.why
            }
            // Gone they are by now: what fails here is done by the next look, and is no failure of the purge.
            afterCommit(::finishPurges)
            dropParts()
            afterCommit(::emptyLog)
            Purge.Purged(removed)
        }
    }

    /** Ends the transaction of a purge the owner refused. */
    private class Refusal(val why: Purge.Refused) : RuntimeException()

    /** Whether the file of one of [sha256s] is here. */
    fun holdsAny(sha256s: Set<String>): Boolean = sha256s.any(files::has)

    /** Whether [sha256] is an original here that no row names ([unnamed]). */
    fun isUnnamed(sha256: String): Boolean =
        files.has(sha256) && !isNamed(sha256) && db.owner().purgedBlobs().none { it.sha256 == sha256 } && replaced()?.contains(sha256) == false

    private fun writeDown(removed: String) {
        files.writtenMs(removed)?.let { db.owner().put(PurgedBlob(removed, it)) }
    }

    private fun dropParts() {
        for ((name, failure) in files.dropParts()) Log.w(TAG, "$name was not deleted; the next look tries again", failure)
    }

    /**
     * Has the -wal, which holds rows as they were, emptied into the database's file, where what goes is written over
     * ([inTransaction]), and writes down how far it was. Until it is, as while another thread reads for long, every look tries again.
     */
    private fun emptyLog() {
        if (!db.owner().isLogToEmpty()) return
        // What goes meanwhile may be in the log again once it was emptied.
        val upTo = db.owner().changeSeq()
        val busy = db.query("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() && it.getInt(0) != 0 }
        if (busy) Log.w(TAG, "what was deleted is in the -wal still; it was being read") else db.owner().put(EmptiedLog(changeSeq = upTo))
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
        dropParts()
        emptyLog()
    }

    /**
     * The originals no row names, as when a damaged database took their rows along or the app died before it wrote them.
     * They stay. One that only a database names which another took the place of is none of these: it comes back with it.
     */
    fun unnamed(): List<String> = files.hold {
        val replaced = replaced() ?: return@hold emptyList()
        (files.all() - named() - replaced - db.owner().purgedBlobs().map { it.sha256 }.toSet()).toList()
    }

    private fun named(): Set<String> {
        val named = HashSet(db.captures().blobs())
        for (row in db.cache().rowsOfAny(NAMING)) SHA256.findAll(row.data).mapTo(named) { it.value }
        return named
    }

    /** How many records there are, those deleted too. */
    fun records(): Int = db.owner().records()

    /** Runs [give] with what this database holds, while nothing is written to it: another is to take its place ([StoreFolder.replaceWith]). */
    fun <T> handOver(give: (StoreFolder.Held) -> T): T =
        files.hold { db.inTransaction { give(StoreFolder.Held(db.owner().records(), named())) } }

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
    fun isNamed(sha256: String): Boolean = db.captures().hasBlob(sha256) || db.cache().anyHolds(NAMING, sha256)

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
