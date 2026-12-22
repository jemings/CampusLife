package campuslife.android.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.data.CaptureOutbox.CaptureTransfer
import campuslife.android.data.CaptureOutbox.NewFile
import campuslife.android.whileBusy
import campuslife.wire.AttachmentRole
import campuslife.wire.ChangesPage
import campuslife.wire.CloudPolicy
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.MutationOutcome
import campuslife.wire.MutationResult
import campuslife.wire.Origin
import campuslife.wire.OriginType
import campuslife.wire.RejectReason
import campuslife.wire.SENT_RETENTION_DAYS
import java.io.File
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SyncStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val clock = MovingClock(Instant.parse("2026-03-02T01:00:00.123Z"))
    private val photo = NewFile(role = AttachmentRole.PHOTO, cloudPolicy = CloudPolicy.LOCAL_ONLY, declaredMime = "image/jpeg")
    private lateinit var blobDir: File
    private lateinit var db: CampusLifeDatabase
    private lateinit var captures: CaptureOutbox
    private lateinit var items: UserData
    private lateinit var sync: SyncStore

    @Before
    fun open() {
        blobDir = folder.newFolder("blobs")
        db = Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).allowMainThreadQueries().build()
        val files = BlobFiles(blobDir)
        captures = CaptureOutbox(db, files, clock)
        items = UserData(db)
        sync = SyncStore(db, files, clock, HubCopies(folder.newFolder(), clock))
        sync.knowHub(HUB_ID, EPOCH)
    }

    @After
    fun close() = db.close()

    @Test
    fun `the base epoch is the first one the Hub named`() {
        sync.knowHub(HUB_ID, EPOCH_2)

        assertEquals(SyncMeta(hubId = HUB_ID, epoch = EPOCH, cursor = 0), sync.standing())
    }

    @Test
    fun `a stop stays with the standing until the user acts`() {
        sync.stop("device_revoked")
        val stopped = sync.standing()
        sync.resume()

        assertEquals(SyncMeta(hubId = HUB_ID, epoch = EPOCH, cursor = 0, stopped = "device_revoked"), stopped)
        assertEquals(SyncMeta(hubId = HUB_ID, epoch = EPOCH, cursor = 0), sync.standing())
    }

    @Test
    fun `a changed epoch sends what the Hub kept again ahead of what it never saw, each in its first order`() {
        val settled = create("settled")
        val held = sealedCapture(ABC)
        val refused = create("refused")
        val acked = create("acked")
        answer(settled, MutationOutcome.APPLIED)
        answer(refused, MutationOutcome.REJECTED)
        sync.beginPull()
        sync.applyPage(lastPage(cursor = 7))
        answer(acked, MutationOutcome.APPLIED)
        val unsent = create("unsent")

        sync.epochChanged(EPOCH_2)
        storeBlob(ABC_SHA)

        assertEquals(listOf(settled, acked, commitOf(held), unsent), sync.nextBatch().map { it.mutationId })
        assertEquals(TransferState.REJECTED.column, db.outbox().byMutationId(refused)?.state)
        assertEquals(SyncMeta(hubId = HUB_ID, epoch = EPOCH_2, cursor = 0), sync.standing())
    }

    @Test
    fun `a changed epoch leaves the rejected list to the user`() {
        val gone = sealedCapture(ABC)
        val lost = sealedCapture(NIST_448)
        storeBlob(ABC_SHA)
        assertEquals(listOf(commitOf(gone)), sync.nextBatch().map { it.mutationId })
        File(blobDir, ABC_SHA).delete()
        sync.onResults(listOf(MutationResult(commitOf(gone), MutationOutcome.RETRY, missingBlobs = listOf(ABC_SHA))))
        File(blobDir, NIST_448_SHA).delete()
        sync.onUpload(NIST_448_SHA, BlobEvent.COPY_LOST)
        val unreadable = create("unreadable")
        sync.refuse(unreadable)
        assertEquals(3L, sync.backlog().rejectedMutations)
        val refusal = db.outbox().byMutationId(commitOf(gone))

        sync.epochChanged(EPOCH_2)

        assertEquals(emptyList<String>(), sync.nextBatch().map { it.mutationId })
        assertEquals(3L, sync.backlog().rejectedMutations)
        assertEquals(refusal, db.outbox().byMutationId(commitOf(gone)))
    }

    @Test
    fun `a refusal the Hub kept in a ConflictRecord is kept as sent, not with the rejected`() {
        val edit = create("edit")
        sync.nextBatch()
        sync.onResults(
            listOf(
                MutationResult(edit, MutationOutcome.REJECTED, reason = RejectReason.DELETED, conflictRecordIds = listOf(edit)),
            ),
        )

        assertEquals(0L, sync.backlog().rejectedMutations)
        assertEquals(TransferState.SETTLED.column, db.outbox().byMutationId(edit)?.state)
        sync.epochChanged(EPOCH_2)
        assertEquals(listOf(edit), sync.nextBatch().map { it.mutationId })
    }

    @Test
    fun `a duplicate of a refusal kept in a ConflictRecord stays kept as sent`() {
        val edit = create("edit")
        sync.nextBatch()
        val recorded = MutationResult(edit, MutationOutcome.REJECTED, reason = RejectReason.DELETED, conflictRecordIds = listOf(edit))
        sync.onResults(listOf(recorded))
        sync.epochChanged(EPOCH_2)
        assertEquals(listOf(edit), sync.nextBatch().map { it.mutationId })

        sync.onResults(listOf(MutationResult(edit, MutationOutcome.DUPLICATE, original = recorded)))

        assertEquals(0L, sync.backlog().rejectedMutations)
        assertEquals(TransferState.SETTLED.column, db.outbox().byMutationId(edit)?.state)
    }

    @Test
    fun `a commit answered retry three times in a row, its Blobs uploaded each time, goes to the rejected list`() {
        val capture = sealedCapture(ABC)
        storeBlob(ABC_SHA)
        val commit = commitOf(capture)
        repeat(2) {
            assertEquals(listOf(commit), sync.nextBatch().map { it.mutationId })
            sync.onResults(listOf(MutationResult(commit, MutationOutcome.RETRY, missingBlobs = listOf(ABC_SHA))))
            assertEquals(TransferState.HELD.column, db.outbox().byMutationId(commit)?.state)
            storeBlob(ABC_SHA)
        }

        assertEquals(listOf(commit), sync.nextBatch().map { it.mutationId })
        sync.onResults(listOf(MutationResult(commit, MutationOutcome.RETRY, missingBlobs = listOf(ABC_SHA))))

        assertEquals(TransferState.REJECTED.column, db.outbox().byMutationId(commit)?.state)
        assertEquals(1L, sync.backlog().rejectedMutations)
        assertEquals(emptyList<String>(), sync.nextBatch().map { it.mutationId })
    }

    @Test
    fun `a commit sent again after an epoch change counts its retry answers afresh`() {
        val commit = commitRetriedTwice()
        sync.nextBatch()
        sync.onResults(listOf(MutationResult(commit, MutationOutcome.APPLIED)))
        sync.beginPull()
        sync.applyPage(lastPage(cursor = 1))
        sync.epochChanged(EPOCH_2)
        assertEquals(listOf(commit), sync.nextBatch().map { it.mutationId })

        sync.onResults(listOf(MutationResult(commit, MutationOutcome.RETRY, missingBlobs = listOf(ABC_SHA))))

        assertEquals(TransferState.HELD.column, db.outbox().byMutationId(commit)?.state)
    }

    @Test
    fun `a commit the previous Hub answered retry gets COMMIT_RETRIES answers from the new one`() {
        val commit = commitRetriedTwice()
        sync.changeHub()
        sync.knowHub(OTHER_HUB_ID, EPOCH_2)
        assertEquals(listOf(commit), sync.nextBatch().map { it.mutationId })

        sync.onResults(listOf(MutationResult(commit, MutationOutcome.RETRY, missingBlobs = listOf(ABC_SHA))))

        assertEquals(TransferState.HELD.column, db.outbox().byMutationId(commit)?.state)
    }

    @Test
    fun `a Mutation the previous Hub refused is kept SENT_RETENTION_DAYS from the new Hub's answer`() {
        val edit = create("edit")
        answer(edit, MutationOutcome.REJECTED)
        clock.now = clock.now.plus(Duration.ofDays(61))
        sync.changeHub()
        sync.knowHub(OTHER_HUB_ID, EPOCH_2)
        assertEquals(listOf(edit), sync.nextBatch().map { it.mutationId })
        sync.onResults(listOf(MutationResult(edit, MutationOutcome.APPLIED)))
        sync.beginPull()
        sync.applyPage(lastPage(cursor = 1))

        assertEquals(0, sync.forgetSent())
        assertEquals(TransferState.SETTLED.column, db.outbox().byMutationId(edit)?.state)
    }

    @Test
    fun `handling the same epoch change twice ends where handling it once does`() {
        val first = create("first")
        answer(first, MutationOutcome.APPLIED)
        val held = sealedCapture(ABC)
        val second = create("second")

        sync.epochChanged(EPOCH_2)
        val once = sync.nextBatch().map { it.mutationId }
        sync.epochChanged(EPOCH_2)
        storeBlob(ABC_SHA)

        assertEquals(listOf(first, second), once)
        assertEquals(listOf(first, commitOf(held), second), sync.nextBatch().map { it.mutationId })
    }

    @Test
    fun `a changed epoch empties the cache and reads the feed from its start`() {
        val id = items.create(ItemData(kind = ItemKind.COURSE, title = "A", fields = JsonObject(emptyMap())))
        db.cache().put(CachedRow("item", id, 3, """{"id":"$id"}"""))
        sync.applyPage(lastPage(cursor = 3))

        sync.epochChanged(EPOCH_2)

        assertNull(db.cache().get("item", id))
        assertEquals(0L, sync.standing()?.cursor)
    }

    @Test
    fun `a confirmed change of Hub forgets what the previous Hub answered and sends the new one what it refused`() {
        val settled = create("settled")
        answer(settled, MutationOutcome.APPLIED)
        sync.beginPull()
        sync.applyPage(lastPage(cursor = 3))
        val pulling = create("pulling")
        answer(pulling, MutationOutcome.APPLIED)
        sync.beginPull()
        val acked = create("acked")
        answer(acked, MutationOutcome.APPLIED)
        val refused = create("refused")
        answer(refused, MutationOutcome.REJECTED)
        val waiting = create("waiting")
        val held = commitOf(sealedCapture(ABC))
        db.cache().put(CachedRow("item", "x", 1, "{}"))
        sync.stop("wrong_hub")

        sync.changeHub()

        assertNull(sync.standing())
        assertNull(db.cache().get("item", "x"))
        for (gone in listOf(settled, pulling, acked)) assertNull(gone, db.outbox().byMutationId(gone))
        val resent = db.outbox().byMutationId(refused)!!
        assertEquals(listOf(TransferState.PENDING.column, null), listOf(resent.state, resent.result))
        assertEquals(TransferState.HELD.column, db.outbox().byMutationId(held)?.state)
        assertEquals(listOf(refused, waiting), sync.nextBatch().map { it.mutationId })
        sync.knowHub(OTHER_HUB_ID, EPOCH_2)
        assertEquals(SyncMeta(hubId = OTHER_HUB_ID, epoch = EPOCH_2, cursor = 0), sync.standing())
    }

    @Test
    fun `a confirmed change of Hub keeps each capture commit the previous Hub answered apart, and never sends it again`() {
        val settled = sealedCapture(ABC)
        storeBlob(ABC_SHA)
        answer(commitOf(settled), MutationOutcome.APPLIED)
        sync.beginPull()
        sync.applyPage(lastPage(cursor = 2))
        val acked = sealedCapture(NIST_448)
        storeBlob(NIST_448_SHA)
        answer(commitOf(acked), MutationOutcome.APPLIED)
        val edit = create("edit")
        answer(edit, MutationOutcome.APPLIED)

        sync.changeHub()

        assertNull(db.outbox().byMutationId(edit))
        for (capture in listOf(settled, acked)) {
            assertEquals(TransferState.PREVIOUS_HUB.column, db.outbox().byMutationId(commitOf(capture))?.state)
        }
        assertEquals(emptyList<SyncStore.Outgoing>(), sync.nextBatch())
        assertEquals(
            listOf(CaptureTransfer.PREVIOUS_HUB, CaptureTransfer.PREVIOUS_HUB),
            runBlocking { captures.observe().first() }.map { it.transfer },
        )

        sync.knowHub(OTHER_HUB_ID, EPOCH)
        sync.epochChanged(EPOCH_2)
        sync.changeHub()
        clock.now = clock.now.plus(Duration.ofDays(SENT_RETENTION_DAYS + 1))
        sync.forgetSent()

        assertEquals(emptyList<SyncStore.Outgoing>(), sync.nextBatch())
        for (capture in listOf(settled, acked)) {
            assertEquals(TransferState.PREVIOUS_HUB.column, db.outbox().byMutationId(commitOf(capture))?.state)
        }
    }

    @Test
    fun `a sent Mutation is forgotten SENT_RETENTION_DAYS after its first answer, a capture commit is kept`() {
        val edit = create("edit")
        val capture = sealedCapture(ABC)
        storeBlob(ABC_SHA)
        answer(edit, MutationOutcome.APPLIED)
        answer(commitOf(capture), MutationOutcome.APPLIED)
        sync.beginPull()
        sync.applyPage(lastPage(cursor = 2))

        clock.now = clock.now.plus(Duration.ofDays(60))
        assertEquals(0, sync.forgetSent())
        clock.now = clock.now.plusMillis(1)
        assertEquals(1, sync.forgetSent())

        assertEquals(listOf(commitOf(capture)), db.outbox().inState(TransferState.SETTLED.column).map { it.mutationId })
        assertNull(db.outbox().byMutationId(edit))
    }

    @Test
    fun `the retention of a sent Mutation counts from its first answer, not from its sending`() {
        val edit = create("edit")
        sync.nextBatch()
        clock.now = clock.now.plus(Duration.ofDays(10))
        sync.onResults(listOf(MutationResult(edit, MutationOutcome.APPLIED)))
        sync.beginPull()
        sync.applyPage(lastPage(cursor = 1))

        clock.now = clock.now.plus(Duration.ofDays(60))
        assertEquals(0, sync.forgetSent())
        clock.now = clock.now.plusMillis(1)
        assertEquals(1, sync.forgetSent())
        assertNull(db.outbox().byMutationId(edit))
    }

    @Test
    fun `a Mutation a restored Hub lost and applied again counts its retention from that answer`() {
        val edit = create("edit")
        answer(edit, MutationOutcome.APPLIED)
        sync.beginPull()
        sync.applyPage(lastPage(cursor = 1))
        clock.now = clock.now.plus(Duration.ofDays(50))
        sync.epochChanged(EPOCH_2)
        assertEquals(listOf(edit), sync.nextBatch().map { it.mutationId })
        sync.onResults(listOf(MutationResult(edit, MutationOutcome.APPLIED)))
        sync.beginPull()
        sync.applyPage(lastPage(cursor = 1))

        clock.now = clock.now.plus(Duration.ofDays(11))

        assertEquals(0, sync.forgetSent())
        assertEquals(TransferState.SETTLED.column, db.outbox().byMutationId(edit)?.state)
    }

    @Test
    fun `a conflict or a refusal kept in a ConflictRecord is forgotten SENT_RETENTION_DAYS after its answer`() {
        val conflicted = create("conflicted")
        val partly = create("partly")
        val recorded = create("recorded")
        sync.nextBatch()
        sync.onResults(
            listOf(
                MutationResult(conflicted, MutationOutcome.CONFLICT, appliedFields = emptyList(), conflictedFields = listOf("title")),
                MutationResult(partly, MutationOutcome.CONFLICT, appliedFields = listOf("title"), conflictedFields = listOf("fields")),
                MutationResult(recorded, MutationOutcome.REJECTED, reason = RejectReason.DELETED, conflictRecordIds = listOf(recorded)),
            ),
        )
        sync.beginPull()
        sync.applyPage(lastPage(cursor = 1))
        assertEquals(
            listOf(conflicted, partly, recorded),
            db.outbox().inState(TransferState.SETTLED.column).map { it.mutationId },
        )

        clock.now = clock.now.plus(Duration.ofDays(60))
        assertEquals(0, sync.forgetSent())
        clock.now = clock.now.plusMillis(1)
        assertEquals(3, sync.forgetSent())
    }

    @Test
    fun `a duplicate answer to a Mutation sent again after an epoch change keeps its first answer time`() {
        val edit = create("edit")
        answer(edit, MutationOutcome.APPLIED)
        sync.beginPull()
        sync.applyPage(lastPage(cursor = 1))
        clock.now = clock.now.plus(Duration.ofDays(40))
        sync.epochChanged(EPOCH_2)
        assertEquals(listOf(edit), sync.nextBatch().map { it.mutationId })
        sync.onResults(
            listOf(MutationResult(edit, MutationOutcome.DUPLICATE, original = MutationResult(edit, MutationOutcome.APPLIED))),
        )
        sync.beginPull()
        sync.applyPage(lastPage(cursor = 1))

        clock.now = clock.now.plus(Duration.ofDays(20)).plusMillis(1)

        assertEquals(1, sync.forgetSent())
        assertNull(db.outbox().byMutationId(edit))
    }

    @Test
    fun `the backlog counts what waits here`() {
        captures.open(Origin(OriginType.CAMERA))
        sealedCapture(ABC)
        val sent = create("sent")
        answer(sent, MutationOutcome.APPLIED)
        val refused = create("refused")
        answer(refused, MutationOutcome.REJECTED)
        create("waiting")
        db.cache().put(CachedRow("item", "x", 1, "{\"title\":\"가\"}"))

        assertEquals(
            SyncStore.Backlog(pendingCaptures = 2, pendingMutations = 2, rejectedMutations = 1, cacheBytes = 15, blobBytes = 3),
            sync.backlog(),
        )
    }

    @Test
    fun `the feed is read to its end only by a last page, and again from its start after an epoch or a Hub changed`() {
        assertEquals(FeedRead.UNKNOWN, sync.feed.value)
        sync.beginPull()
        assertEquals(FeedRead.AGAIN, sync.feed.value)
        sync.applyPage(lastPage(cursor = 3).copy(hasMore = true))
        assertEquals(FeedRead.AGAIN, sync.feed.value)
        sync.applyPage(lastPage(cursor = 7))
        assertEquals(FeedRead.WHOLE, sync.feed.value)

        sync.beginPull()
        assertEquals("a pull of what is new takes nothing away", FeedRead.WHOLE, sync.feed.value)

        sync.epochChanged(EPOCH_2)
        assertEquals(FeedRead.AGAIN, sync.feed.value)
        sync.applyPage(lastPage(cursor = 1))
        assertEquals(FeedRead.WHOLE, sync.feed.value)

        sync.changeHub()
        assertEquals(FeedRead.AGAIN, sync.feed.value)
    }

    /** Set after, the emptied cache would be read as the whole of what the Hub has. */
    @Test
    fun `the feed is said to be read again before the cache is emptied, and whole only once the last page is in it`() {
        sync.applyPage(lastPage(cursor = 7))
        for (restart in listOf({ sync.epochChanged(EPOCH_2) }, { sync.changeHub() })) {
            whileStoreIsBusy(restart) { assertEquals(FeedRead.AGAIN, sync.feed.value) }
            sync.knowHub(HUB_ID, EPOCH)
            whileStoreIsBusy({ sync.applyPage(lastPage(cursor = 7)) }) { assertEquals(FeedRead.AGAIN, sync.feed.value) }
            assertEquals(FeedRead.WHOLE, sync.feed.value)
        }
    }

    /** Runs [write] on a thread of its own, and [check] once it waits for the store. */
    private fun whileStoreIsBusy(write: () -> Unit, check: () -> Unit) {
        lateinit var writer: Thread
        db.whileBusy {
            writer = thread(block = write)
            val end = System.nanoTime() + 10_000_000_000
            while (writer.state !in listOf(Thread.State.WAITING, Thread.State.TIMED_WAITING) && System.nanoTime() < end) Thread.sleep(5)
            check()
        }
        writer.join()
    }

    private fun create(title: String): String {
        val id = items.create(ItemData(kind = ItemKind.COURSE, title = title, fields = JsonObject(emptyMap())))
        return db.outbox().overlayOf("item", id).single().mutationId
    }

    private fun sealedCapture(content: String): String {
        val id = captures.open(Origin(OriginType.CAMERA))
        captures.addFile(id, content.byteInputStream(), photo)
        captures.seal(id)
        return id
    }

    /** A sealed capture whose commit got two retry answers, its Blob uploaded after each, and is pending again. */
    private fun commitRetriedTwice(): String {
        val capture = sealedCapture(ABC)
        storeBlob(ABC_SHA)
        val commit = commitOf(capture)
        repeat(2) {
            assertEquals(listOf(commit), sync.nextBatch().map { it.mutationId })
            sync.onResults(listOf(MutationResult(commit, MutationOutcome.RETRY, missingBlobs = listOf(ABC_SHA))))
            storeBlob(ABC_SHA)
        }
        return commit
    }

    private fun commitOf(captureId: String): String =
        db.outbox().inStates(TransferState.entries.map { it.column }).single { it.entityId == captureId }.mutationId

    private fun storeBlob(sha256: String) {
        sync.onUpload(sha256, BlobEvent.SESSION_OPENED)
        sync.onUpload(sha256, BlobEvent.HUB_HAS_BLOB)
    }

    private fun answer(mutationId: String, outcome: MutationOutcome) {
        assertEquals(true, mutationId in sync.nextBatch().map { it.mutationId })
        val reason = if (outcome == MutationOutcome.REJECTED) RejectReason.SCHEMA else null
        sync.onResults(listOf(MutationResult(mutationId, outcome, reason = reason)))
    }

    private fun lastPage(cursor: Long) = ChangesPage(HUB_ID, EPOCH, emptyList(), nextSince = cursor, hasMore = false)

    class MovingClock(var now: Instant) : Clock() {
        override fun instant(): Instant = now

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this
    }

    private companion object {
        const val HUB_ID = "8a1d6f0e-3c2b-4e5f-9a7b-1c2d3e4f5a6b"
        const val EPOCH = "0d9c8b7a-6f5e-4d3c-8b2a-1f0e9d8c7b6a"
        const val EPOCH_2 = "1e2d3c4b-5a69-4788-9a0b-c1d2e3f4a5b6"
        const val OTHER_HUB_ID = "9f8e7d6c-5b4a-4392-8170-6f5e4d3c2b1a"
        const val ABC = "abc"
        const val ABC_SHA = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        const val NIST_448 = "abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq"
        const val NIST_448_SHA = "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1"
    }
}
