package campuslife.android.data

import android.content.Context
import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.data.CaptureOutbox.CaptureTransfer
import campuslife.android.data.CaptureOutbox.Incoming
import campuslife.android.data.CaptureOutbox.NewFile
import campuslife.wire.AttachmentRole
import campuslife.wire.CaptureLink
import campuslife.wire.CaptureLinkType
import campuslife.wire.Change
import campuslife.wire.ChangesPage
import campuslife.wire.CloudPolicy
import campuslife.wire.CommitCapture
import campuslife.wire.CreateRecall
import campuslife.wire.CreateRelation
import campuslife.wire.Delete
import campuslife.wire.EntityName
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.MutableEntity
import campuslife.wire.MutationOutcome
import campuslife.wire.MutationResult
import campuslife.wire.MutationSerializer
import campuslife.wire.Origin
import campuslife.wire.OriginType
import campuslife.wire.Rating
import campuslife.wire.RecallData
import campuslife.wire.RejectReason
import campuslife.wire.RelationData
import campuslife.wire.RelationType
import campuslife.wire.Restore
import campuslife.wire.wireJson
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/**
 * What the Hub refused for a target it did not hold goes again once the feed has every one (#253), case for case with
 * the iPad's SentAgainTests. After a restore link_target_missing says "not yet": the target comes back with the device
 * that made it, or with this one's originals.
 */
@RunWith(AndroidJUnit4::class)
class SentAgainTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val clock = SyncStoreTest.MovingClock(Instant.parse("2026-03-02T01:00:00.123Z"))
    private lateinit var db: CampusLifeDatabase
    private lateinit var files: BlobFiles
    private lateinit var captures: CaptureOutbox
    private lateinit var items: UserData
    private lateinit var sync: SyncStore

    @Before
    fun open() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).allowMainThreadQueries().build()
        files = BlobFiles(folder.newFolder("blobs"))
        captures = CaptureOutbox(db, files, clock)
        items = UserData(db)
        sync = SyncStore(db, files, clock, HubCopies(folder.newFolder(), clock))
        sync.knowHub(HUB_ID, EPOCH)
    }

    @After
    fun close() = db.close()

    // What goes again, and when.

    @Test
    fun `a Relation refused for its Capture goes again under a new id once the feed has it`() {
        val refused = relation("item:$NOTE", "capture:$PHOTO")
        refuse(refused.mutationId)
        pull(item(NOTE))
        assertEquals(emptyList<String>(), batch())
        assertEquals(TransferState.REJECTED.column, stateOf(refused.mutationId))

        pull(row(EntityName.CAPTURE, PHOTO))

        val again = only(EntityName.RELATION, refused.id)
        assertEquals(listOf(again.mutationId), batch())
        assertNotEquals(refused.mutationId, again.mutationId)
        assertEquals(refused.copy(mutationId = again.mutationId), wireJson.decodeFromString(MutationSerializer, again.body))
        assertEquals(TransferState.PENDING.column, again.state)
        assertNull(again.result)
        assertEquals(0, again.retries)
        assertNull(again.answeredAtMs)
        assertEquals(emptyList<OutboxRow>(), refusedRows())
    }

    @Test
    fun `a commit refused for its lecture goes again whole once the feed has it`() {
        val id = recording(LECTURE)
        val sent = commit(id)
        lacks(sent.mutationId, ABC_SHA)
        storeBlob(ABC_SHA)
        refuse(sent.mutationId)
        assertEquals(listOf(CaptureTransfer.NEEDS_ATTENTION), transfers())

        pull(item(LECTURE))

        val again = commit(id)
        assertNotEquals(sent.mutationId, again.mutationId)
        assertEquals(sent.capture, again.capture)
        assertEquals(listOf(again.mutationId), batch())
        assertEquals(listOf(CaptureTransfer.UPLOADING), transfers())
        assertNull(only(EntityName.CAPTURE, id).answeredAtMs)
        assertEquals(0, only(EntityName.CAPTURE, id).retries)
    }

    @Test
    fun `the targets are looked for only once the whole feed is read`() {
        val refused = relation("item:$NOTE", "capture:$PHOTO")
        refuse(refused.mutationId)

        sync.beginPull()
        sync.applyPage(page(listOf(item(NOTE), row(EntityName.CAPTURE, PHOTO)), hasMore = true))
        assertEquals(emptyList<String>(), batch())

        sync.applyPage(page(emptyList()))
        assertEquals(1, batch().size)
    }

    @Test
    fun `a Relation waits for both its ends`() {
        val refused = relation("item:$NOTE", "capture:$PHOTO")
        refuse(refused.mutationId)

        pull(row(EntityName.CAPTURE, PHOTO))
        assertEquals(TransferState.REJECTED.column, stateOf(refused.mutationId))

        pull(item(NOTE))
        assertEquals(1, batch().size)
    }

    @Test
    fun `a commit waits for every Item it is about`() {
        val id = recording(COURSE, LECTURE)
        val sent = commit(id)
        refuse(sent.mutationId)

        pull(item(COURSE))
        assertEquals(TransferState.REJECTED.column, stateOf(sent.mutationId))

        pull(item(LECTURE))
        assertEquals(TransferState.PENDING.column, only(EntityName.CAPTURE, id).state)
    }

    @Test
    fun `every row whose targets came goes with the same pull`() {
        val first = relation("item:$NOTE", "capture:$PHOTO")
        val second = relation("item:$NOTE", "item:$COURSE")
        refuse(first.mutationId)
        refuse(second.mutationId)

        pull(item(NOTE), item(COURSE), row(EntityName.CAPTURE, PHOTO))

        assertEquals(listOf(first.id, second.id).map { only(EntityName.RELATION, it).mutationId }, batch())
    }

    /** The Hub takes a link to an Item in the trash and none to what a purge took, whose tombstone leaves no cached row. */
    @Test
    fun `a target in the trash is there and a purged one is not`() {
        val toTrashed = relation("item:$NOTE", "item:$COURSE")
        val toPurged = relation("item:$COURSE", "capture:$PHOTO")
        refuse(toTrashed.mutationId)
        refuse(toPurged.mutationId)

        pull(
            item(COURSE),
            item(NOTE, "deleted_at" to JsonPrimitive("2026-03-02T01:00:00.000Z")),
            Change(EntityName.CAPTURE, PHOTO, 3, deleted = true),
        )

        assertEquals(TransferState.PENDING.column, only(EntityName.RELATION, toTrashed.id).state)
        assertEquals(listOf(only(EntityName.RELATION, toTrashed.id).mutationId), batch())
        assertEquals(TransferState.REJECTED.column, stateOf(toPurged.mutationId))
    }

    /** As when an earlier build left it refused although its target came back: the next pull is enough (decision 6). */
    @Test
    fun `what an earlier build left refused goes again though its target came before`() {
        pull(item(NOTE), row(EntityName.CAPTURE, PHOTO))
        val refused = relation("item:$NOTE", "capture:$PHOTO")
        refuse(refused.mutationId)

        pull()

        assertEquals(TransferState.PENDING.column, only(EntityName.RELATION, refused.id).state)
    }

    @Test
    fun `a refusal heard as a duplicate counts as the refusal it was`() {
        val refused = relation("item:$NOTE", "capture:$PHOTO")
        assertEquals(listOf(refused.mutationId), batch())
        val first = MutationResult(refused.mutationId, MutationOutcome.REJECTED, reason = RejectReason.LINK_TARGET_MISSING)
        sync.onResults(listOf(MutationResult(refused.mutationId, MutationOutcome.DUPLICATE, original = first)))
        assertEquals(TransferState.REJECTED.column, stateOf(refused.mutationId))

        pull(item(NOTE), row(EntityName.CAPTURE, PHOTO))

        assertEquals(TransferState.PENDING.column, only(EntityName.RELATION, refused.id).state)
    }

    // What does not.

    @Test
    fun `what is refused for another reason or is of another kind stays refused`() {
        refuse(relation("item:$NOTE", "capture:$PHOTO").mutationId, RejectReason.SCHEMA)
        refuse(commit(recording(LECTURE)).mutationId, RejectReason.ID_REUSE)
        val recall = CreateRecall(UUID.randomUUID().toString(), UUID.randomUUID().toString(), RecallData(NOTE, Rating.GOOD, clock.now))
        db.enqueue(recall, TransferState.PENDING)
        refuse(recall.mutationId)

        pull(item(NOTE), row(EntityName.CAPTURE, PHOTO), item(LECTURE))

        assertEquals(emptyList<String>(), batch())
        assertEquals(3, refusedRows().size)
    }

    @Test
    fun `a target that never comes is not asked for over and over`() {
        val refused = relation("item:$NOTE", "capture:$PHOTO")
        refuse(refused.mutationId)

        repeat(5) {
            pull(item(NOTE))
            assertEquals(emptyList<String>(), batch())
        }

        assertEquals(TransferState.REJECTED.column, stateOf(refused.mutationId))
    }

    @Test
    fun `one refused again for a target purged meanwhile stays refused`() {
        val refused = relation("item:$NOTE", "capture:$PHOTO")
        refuse(refused.mutationId)
        pull(item(NOTE), row(EntityName.CAPTURE, PHOTO))
        val again = only(EntityName.RELATION, refused.id).mutationId

        refuse(again)
        repeat(3) { pull(Change(EntityName.CAPTURE, PHOTO, 3, deleted = true)) }

        assertEquals(emptyList<String>(), batch())
        assertEquals(TransferState.REJECTED.column, stateOf(again))
    }

    @Test
    fun `a Relation the user deleted since is not made again`() {
        val refused = relation("item:$NOTE", "capture:$PHOTO")
        refuse(refused.mutationId)
        val delete = Delete(UUID.randomUUID().toString(), MutableEntity.RELATION, refused.id)
        db.enqueue(delete, TransferState.PENDING)

        pull(item(NOTE), row(EntityName.CAPTURE, PHOTO))

        assertEquals(TransferState.REJECTED.column, stateOf(refused.mutationId))
        assertEquals(listOf(delete.mutationId), batch())
    }

    /** The delete is forgotten in time and the refusal is not, so the refused create goes with the delete's answer. */
    @Test
    fun `a Relation the user deleted stays deleted once its delete is forgotten, and goes to no other Hub`() {
        val refused = relation("item:$NOTE", "capture:$PHOTO")
        refuse(refused.mutationId)
        val other = relation("item:$COURSE", "capture:$PHOTO")
        refuse(other.mutationId)
        val delete = Delete(UUID.randomUUID().toString(), MutableEntity.RELATION, refused.id)
        db.enqueue(delete, TransferState.PENDING)

        answer(delete.mutationId, MutationOutcome.APPLIED)
        assertEquals("one not deleted is still the user's", listOf(other.mutationId), refusedRows().map { it.mutationId })
        pull()
        clock.now = clock.now.plus(Duration.ofDays(61))
        assertEquals(1, sync.forgetSent())
        pull(item(NOTE), row(EntityName.CAPTURE, PHOTO))
        assertEquals(emptyList<String>(), batch())

        sync.changeHub()
        assertEquals(listOf(other.id), db.outbox().inState(TransferState.PENDING.column).map { it.entityId })
    }

    /** What a build before #261 left, which a pass forgets before any page of it is read (#265). */
    @Test
    fun `a create refused goes as its answered delete is forgotten, and one restored since stays`() {
        val deleted = relation("item:$NOTE", "capture:$PHOTO")
        refuse(deleted.mutationId)
        val restored = relation("item:$COURSE", "capture:$PHOTO")
        refuse(restored.mutationId)
        val since = listOf(
            Delete(UUID.randomUUID().toString(), MutableEntity.RELATION, deleted.id),
            Delete(UUID.randomUUID().toString(), MutableEntity.RELATION, restored.id),
            Restore(UUID.randomUUID().toString(), MutableEntity.RELATION, restored.id),
        )
        for (each in since) {
            db.enqueue(each, TransferState.PENDING)
            // Answered with no rule run after it, as then.
            val seq = db.outbox().byMutationId(each.mutationId)!!.seq
            db.outbox().decided(seq, TransferState.SETTLED.column, "{}", clock.millis())
        }
        clock.now = clock.now.plus(Duration.ofDays(60)).plusMillis(1)

        assertEquals(3, sync.forgetSent())

        assertEquals(listOf(restored.mutationId), refusedRows().map { it.mutationId })
    }

    @Test
    fun `a create refused stays beside its delete still to be sent as old answers are forgotten`() {
        val refused = relation("item:$NOTE", "capture:$PHOTO")
        refuse(refused.mutationId)
        db.enqueue(Delete(UUID.randomUUID().toString(), MutableEntity.RELATION, refused.id), TransferState.PENDING)

        sync.forgetSent()

        assertEquals(listOf(refused.mutationId), refusedRows().map { it.mutationId })
    }

    @Test
    fun `an Item made and deleted before the Hub refused it leaves the Outbox with the refusal`() {
        val id = items.create(ItemData(kind = ItemKind.COURSE, title = "만든 과목", fields = JsonObject(emptyMap())))
        items.delete(EntityRef(MutableEntity.ITEM, id))

        refuse(batch().first(), RejectReason.SCHEMA)

        assertEquals(emptyList<OutboxRow>(), refusedRows())
        assertEquals(1, batch().size)
    }

    @Test
    fun `a create refused stays when its row was restored after the delete`() {
        val refused = relation("item:$NOTE", "capture:$PHOTO")
        val delete = Delete(UUID.randomUUID().toString(), MutableEntity.RELATION, refused.id)
        val restore = Restore(UUID.randomUUID().toString(), MutableEntity.RELATION, refused.id)
        for (each in listOf(delete, restore)) db.enqueue(each, TransferState.PENDING)

        refuse(refused.mutationId)
        answer(delete.mutationId, MutationOutcome.APPLIED)

        assertEquals(TransferState.REJECTED.column, stateOf(refused.mutationId))
    }

    /** A commit is no create: it is what tells of the originals here, and stays as long as they do (D24). */
    @Test
    fun `a commit refused stays though its Capture was deleted since`() {
        val id = recording(LECTURE)
        val sent = commit(id)
        refuse(sent.mutationId)
        val delete = Delete(UUID.randomUUID().toString(), MutableEntity.CAPTURE, id)
        db.enqueue(delete, TransferState.PENDING)

        answer(delete.mutationId, MutationOutcome.APPLIED)

        assertEquals(TransferState.REJECTED.column, stateOf(sent.mutationId))
    }

    /** The last Mutation of its row tells what the user wants of it: an edit or a restore after the commit loses nothing. */
    @Test
    fun `a Capture the user deleted since goes again only once they restored it`() {
        val id = recording(LECTURE)
        refuse(commit(id).mutationId)
        val sent = only(EntityName.CAPTURE, id)
        db.enqueue(Delete(UUID.randomUUID().toString(), MutableEntity.CAPTURE, id), TransferState.PENDING)
        pull(item(LECTURE))
        assertEquals(TransferState.REJECTED.column, stateOf(sent.mutationId))

        val restore = Restore(UUID.randomUUID().toString(), MutableEntity.CAPTURE, id)
        db.enqueue(restore, TransferState.PENDING)
        pull()

        val again = db.outbox().inStates(TransferState.entries.map { it.column }).single { it.seq == sent.seq }
        assertEquals(TransferState.PENDING.column, again.state)
        assertNotEquals(sent.mutationId, again.mutationId)
        assertEquals(again.mutationId, batch().first())
        assertEquals(restore.mutationId, batch().last())
    }

    // How it goes.

    @Test
    fun `it goes in its old place, ahead of what was made since`() {
        val refused = relation("item:$NOTE", "capture:$PHOTO")
        refuse(refused.mutationId)
        val item = items.create(ItemData(kind = ItemKind.COURSE, title = "만든 과목", fields = JsonObject(emptyMap())))

        pull(item(NOTE), row(EntityName.CAPTURE, PHOTO))

        assertEquals(listOf(only(EntityName.RELATION, refused.id).mutationId, only(EntityName.ITEM, item).mutationId), batch())
    }

    /**
     * The Relation of a Capture that goes again in the same pull waits for the pull after its commit: each step has a
     * target that came, so it ends.
     */
    @Test
    fun `a Relation of a Capture that goes again too follows it one pull later`() {
        val recording = recording(LECTURE)
        val evidence = relation("item:$NOTE", "capture:$recording")
        refuse(commit(recording).mutationId)
        refuse(evidence.mutationId)

        pull(item(LECTURE), item(NOTE))
        assertEquals(listOf(commit(recording).mutationId), batch())

        answer(commit(recording).mutationId, MutationOutcome.APPLIED)
        pull(row(EntityName.CAPTURE, recording))
        assertEquals(listOf(only(EntityName.RELATION, evidence.id).mutationId), batch())

        answer(only(EntityName.RELATION, evidence.id).mutationId, MutationOutcome.APPLIED)
        pull()
        assertEquals(emptyList<String>(), batch())
        assertEquals(emptyList<OutboxRow>(), refusedRows())
    }

    /** The last page, what it settles and what goes again are one transaction. */
    @Test
    fun `a process that dies as it goes again leaves it refused and the page unread`() {
        val refused = relation("item:$NOTE", "capture:$PHOTO")
        refuse(refused.mutationId)
        val sqlite = db.openHelper.writableDatabase
        sqlite.execSQL("CREATE TRIGGER cut BEFORE INSERT ON mutation_outbox BEGIN SELECT RAISE(ABORT, 'cut'); END")

        assertThrows(SQLiteException::class.java) { pull(item(NOTE), row(EntityName.CAPTURE, PHOTO)) }

        assertEquals(0L, sync.standing()?.cursor)
        assertNull(db.cache().get("capture", PHOTO))
        assertEquals(TransferState.REJECTED.column, stateOf(refused.mutationId))

        sqlite.execSQL("DROP TRIGGER cut")
        pull(item(NOTE), row(EntityName.CAPTURE, PHOTO))
        assertEquals(TransferState.PENDING.column, only(EntityName.RELATION, refused.id).state)
    }

    /**
     * The first answer was from before the restore, 55 days ago. The Hub applied the new Mutation now, so it is kept from
     * now, though the answer was lost and comes as a duplicate.
     */
    @Test
    fun `the retention of a Relation sent again starts at its new answer`() {
        val sent = relation("item:$NOTE", "capture:$PHOTO")
        answer(sent.mutationId, MutationOutcome.APPLIED)
        pull()
        sync.epochChanged(RESTORED_EPOCH)
        refuse(sent.mutationId)
        clock.now = clock.now.plus(Duration.ofDays(55))
        pull(item(NOTE), row(EntityName.CAPTURE, PHOTO))
        val again = only(EntityName.RELATION, sent.id).mutationId

        assertEquals(listOf(again), batch())
        val first = MutationResult(again, MutationOutcome.APPLIED)
        sync.onResults(listOf(MutationResult(again, MutationOutcome.DUPLICATE, original = first)))
        pull()
        clock.now = clock.now.plus(Duration.ofDays(60))

        assertEquals(0, sync.forgetSent())
        clock.now = clock.now.plusMillis(1)
        assertEquals(1, sync.forgetSent())
    }

    @Test
    fun `a row whose body this build cannot read stays refused and does not stop the pull`() {
        val refused = relation("item:$NOTE", "capture:$PHOTO")
        refuse(refused.mutationId)
        db.openHelper.writableDatabase.execSQL("UPDATE mutation_outbox SET body = '{\"op\":\"create\",\"entity\":\"relation\"}'")

        pull(item(NOTE), row(EntityName.CAPTURE, PHOTO))

        assertEquals(1L, sync.standing()?.cursor)
        assertEquals(TransferState.REJECTED.column, stateOf(refused.mutationId))
    }

    // Whether a Hub took the commit before (#218 decision 7).

    /**
     * A refusal writes answered_at_ms too. Read as "a Hub took it", a Capture whose original was lost by accident would
     * go without it and without a word.
     */
    @Test
    fun `a commit no Hub took is not read as taken for having been refused`() {
        val id = recording(LECTURE)
        refuse(commit(id).mutationId)
        pull(item(LECTURE))
        val again = commit(id)
        assertTrue(files.file(ABC_SHA).delete())

        lacks(again.mutationId, ABC_SHA, NIST_448_SHA)

        assertEquals(again, commit(id))
        assertEquals(TransferState.REJECTED.column, stateOf(again.mutationId))
        assertEquals(2, db.captures().attachments(id).size)
    }

    @Test
    fun `an id_reuse of a commit no Hub took is refused after it went again`() {
        val id = recording(LECTURE)
        refuse(commit(id).mutationId)
        pull(item(LECTURE))
        val again = commit(id)

        refuse(again.mutationId, RejectReason.ID_REUSE)

        assertEquals(TransferState.REJECTED.column, stateOf(again.mutationId))
    }

    /** Taken, restored, refused for its lecture, sent again: that a Hub took it still holds, however often it is refused. */
    @Test
    fun `a commit a Hub took before its refusal goes on without a file that is gone`() {
        val id = recording(LECTURE)
        answer(commit(id).mutationId, MutationOutcome.APPLIED)
        pull(row(EntityName.CAPTURE, id), item(LECTURE))
        assertTrue(files.file(ABC_SHA).delete())
        sync.epochChanged(RESTORED_EPOCH)
        repeat(2) {
            refuse(commit(id).mutationId)
            pull(item(LECTURE))
        }
        val again = commit(id)
        assertEquals(listOf(ABC_SHA, NIST_448_SHA), again.capture.attachments.map { it.blobSha256 })

        lacks(again.mutationId, ABC_SHA, NIST_448_SHA)

        val rest = commit(id)
        assertEquals(listOf(NIST_448_SHA), rest.capture.attachments.map { it.blobSha256 })
        assertEquals(TransferState.HELD.column, stateOf(rest.mutationId))
    }

    /** The answer that refused it was lost, and the Hub tells it again as a duplicate's original. */
    @Test
    fun `a refusal heard as a duplicate still says that a Hub took the commit before`() {
        val id = recording(LECTURE)
        answer(commit(id).mutationId, MutationOutcome.APPLIED)
        pull(row(EntityName.CAPTURE, id), item(LECTURE))
        assertTrue(files.file(ABC_SHA).delete())
        sync.epochChanged(RESTORED_EPOCH)
        val sent = commit(id).mutationId
        val first = MutationResult(sent, MutationOutcome.REJECTED, reason = RejectReason.LINK_TARGET_MISSING)
        sync.onResults(listOf(MutationResult(sent, MutationOutcome.DUPLICATE, original = first)))
        pull(item(LECTURE))

        lacks(commit(id).mutationId, ABC_SHA, NIST_448_SHA)

        assertEquals(listOf(NIST_448_SHA), commit(id).capture.attachments.map { it.blobSha256 })
    }

    @Test
    fun `an id_reuse of a commit a Hub took before its refusal says that the Hub has it`() {
        val id = recording(LECTURE)
        answer(commit(id).mutationId, MutationOutcome.APPLIED)
        pull(row(EntityName.CAPTURE, id), item(LECTURE))
        sync.epochChanged(RESTORED_EPOCH)
        refuse(commit(id).mutationId)
        pull(item(LECTURE))
        val again = commit(id)

        refuse(again.mutationId, RejectReason.ID_REUSE)

        assertEquals(TransferState.ACKED.column, stateOf(again.mutationId))
    }

    /** An earlier build kept no word of whether a Hub took what it refused: such a commit counts as one no Hub took. */
    @Test
    fun `a commit an earlier build left refused counts as one no Hub took`() {
        val id = recording(LECTURE)
        val sent = only(EntityName.CAPTURE, id)
        val refusal = """{"mutation_id":"${sent.mutationId}","result":"rejected","reason":"link_target_missing"}"""
        db.outbox().decided(sent.seq, TransferState.REJECTED.column, refusal, 1)

        pull(item(LECTURE))

        assertEquals(TransferState.PENDING.column, only(EntityName.CAPTURE, id).state)
        assertNull(only(EntityName.CAPTURE, id).answeredAtMs)
    }

    // Retry answers and a restore.

    /** Decision 3: a Hub restored before the commit ended knows nothing of the uploads to the one before it. */
    @Test
    fun `a commit still to send counts its retry answers afresh after each restore`() {
        val id = recording()
        val commit = commit(id).mutationId

        for (epoch in listOf(RESTORED_EPOCH, EPOCH, RESTORED_EPOCH, EPOCH)) {
            lacks(commit, ABC_SHA)
            storeBlob(ABC_SHA)
            assertEquals(listOf(commit), batch())
            sync.epochChanged(epoch)
        }

        assertEquals(0, db.outbox().byMutationId(commit)?.retries)
        assertEquals(TransferState.PENDING.column, stateOf(commit))
    }

    /** A Relation this device made, waiting to go. */
    private fun relation(from: String, to: String): CreateRelation {
        val create = CreateRelation(UUID.randomUUID().toString(), "$from|evidence|$to", RelationData(from, RelationType.EVIDENCE, to))
        db.enqueue(create, TransferState.PENDING)
        return create
    }

    /** A sealed Capture of two files about the Items [about], its files uploaded. */
    private fun recording(vararg about: String): String {
        val segment = NewFile(role = AttachmentRole.PHOTO, cloudPolicy = CloudPolicy.LOCAL_ONLY, declaredMime = "image/jpeg")
        val id = captures.capture(
            Origin(OriginType.RECORD),
            listOf(ABC, NIST_448).map { content -> Incoming({ content.byteInputStream() }, segment) },
            links = about.map { CaptureLink(CaptureLinkType.ABOUT, "item:$it") },
        )
        storeBlob(ABC_SHA)
        storeBlob(NIST_448_SHA)
        return id
    }

    private fun refuse(mutationId: String, reason: RejectReason = RejectReason.LINK_TARGET_MISSING) {
        assertTrue(mutationId in batch())
        sync.onResults(listOf(MutationResult(mutationId, MutationOutcome.REJECTED, reason = reason)))
    }

    private fun answer(mutationId: String, outcome: MutationOutcome) {
        assertTrue(mutationId in batch())
        sync.onResults(listOf(MutationResult(mutationId, outcome)))
    }

    private fun lacks(mutationId: String, vararg missing: String) {
        assertTrue(mutationId in batch())
        sync.onResults(listOf(MutationResult(mutationId, MutationOutcome.RETRY, missingBlobs = missing.toList())))
    }

    private fun batch(): List<String> = sync.nextBatch().map { it.mutationId }

    private fun commit(captureId: String): CommitCapture =
        wireJson.decodeFromString(MutationSerializer, only(EntityName.CAPTURE, captureId).body) as CommitCapture

    /** The one row the Outbox has of [entity]'s row [id]. */
    private fun only(entity: EntityName, id: String): OutboxRow =
        db.outbox().inStates(TransferState.entries.map { it.column }).single { it.entity == entity.value && it.entityId == id }

    private fun refusedRows(): List<OutboxRow> = db.outbox().inState(TransferState.REJECTED.column)

    private fun stateOf(mutationId: String): String? = db.outbox().byMutationId(mutationId)?.state

    private fun transfers(): List<CaptureTransfer> = runBlocking { captures.observe().first() }.map { it.transfer }

    private fun storeBlob(sha256: String) {
        sync.onUpload(sha256, BlobEvent.SESSION_OPENED)
        sync.onUpload(sha256, BlobEvent.HUB_HAS_BLOB)
    }

    private fun pull(vararg changes: Change) {
        sync.beginPull()
        sync.applyPage(page(changes.toList()))
    }

    private fun page(changes: List<Change>, hasMore: Boolean = false) = ChangesPage(HUB_ID, EPOCH, changes, nextSince = 1, hasMore = hasMore)

    private fun row(entity: EntityName, id: String) = Change(entity, id, 1, deleted = false, data = JsonObject(emptyMap()))

    private fun item(id: String, vararg data: Pair<String, JsonPrimitive>) = row(EntityName.ITEM, id).copy(data = JsonObject(data.toMap()))

    private companion object {
        const val HUB_ID = "8a1d6f0e-3c2b-4e5f-9a7b-1c2d3e4f5a6b"
        const val EPOCH = "0d9c8b7a-6f5e-4d3c-8b2a-1f0e9d8c7b6a"
        const val RESTORED_EPOCH = "1e2d3c4b-5a69-4788-9a0b-c1d2e3f4a5b6"
        const val LECTURE = "6d1f0a52-7c3e-4b8f-9a21-5e4d3c2b1a01"
        const val COURSE = "6d1f0a52-7c3e-4b8f-9a21-5e4d3c2b1a02"
        const val PHOTO = "6d1f0a52-7c3e-4b8f-9a21-5e4d3c2b1a03"
        const val NOTE = "6d1f0a52-7c3e-4b8f-9a21-5e4d3c2b1a04"
        const val ABC = "abc"
        const val ABC_SHA = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        const val NIST_448 = "abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq"
        const val NIST_448_SHA = "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1"
    }
}
