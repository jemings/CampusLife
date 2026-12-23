package campuslife.android.data

import android.content.Context
import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.data.CaptureOutbox.Incoming
import campuslife.android.data.CaptureOutbox.NewFile
import campuslife.wire.Attachment
import campuslife.wire.AttachmentRole
import campuslife.wire.CaptureLink
import campuslife.wire.CaptureLinkType
import campuslife.wire.Change
import campuslife.wire.ChangesPage
import campuslife.wire.CloudPolicy
import campuslife.wire.CommitCapture
import campuslife.wire.EntityName
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.MutationOutcome
import campuslife.wire.MutationResult
import campuslife.wire.MutationSerializer
import campuslife.wire.Origin
import campuslife.wire.OriginType
import campuslife.wire.RejectReason
import campuslife.wire.Timeline
import campuslife.wire.TimelineAnchor
import campuslife.wire.TimelineEvent
import campuslife.wire.TimelineEventType
import campuslife.wire.wireJson
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** Decision 8 (D14): which local originals go, by themselves and by the user's "free up space", and which never do. */
@RunWith(AndroidJUnit4::class)
class LocalCleanupTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val clock = SyncStoreTest.MovingClock(BACKUP)
    private val photo = NewFile(role = AttachmentRole.PHOTO, cloudPolicy = CloudPolicy.LOCAL_ONLY, declaredMime = "image/jpeg")
    private var retentionDays = 7
    private lateinit var db: CampusLifeDatabase
    private lateinit var files: DropSeam
    private lateinit var captures: CaptureOutbox
    private lateinit var sync: SyncStore
    private lateinit var cleanup: LocalCleanup

    @Before
    fun open() {
        db = Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).allowMainThreadQueries().build()
        files = DropSeam(folder.newFolder("blobs"))
        captures = CaptureOutbox(db, files, clock)
        sync = SyncStore(db, files, clock, HubCopies(folder.newFolder(), clock))
        sync.knowHub(HUB_ID, EPOCH)
        cleanup = LocalCleanup(db, files, clock) { retentionDays }
    }

    @After
    fun close() = db.close()

    @Test
    fun `an original goes once committed, in a Hub backup, and kept the retention days after that backup`() {
        val id = committed(ABC)
        val commit = commitOf(id)
        backedUp(id, BACKUP)

        clock.now = BACKUP.plus(Duration.ofDays(7)).minusMillis(1)
        assertEquals(0, cleanup.auto())
        assertTrue(files.has(ABC_SHA))

        clock.now = BACKUP.plus(Duration.ofDays(7))
        assertEquals(1, cleanup.auto())

        assertFalse(files.has(ABC_SHA))
        assertNull(db.blobs().get(ABC_SHA))
        assertNull(db.captures().get(id))
        assertNull(db.outbox().byMutationId(commit))
        assertEquals(emptyList<CaptureOutbox.CaptureView>(), views())
    }

    @Test
    fun `an original the Hub has not acknowledged stays, whatever its age and backup`() {
        val pending = sealed(ABC)
        storeBlob(ABC_SHA)
        val held = sealed(NIST_448)
        val refused = sealed(EMPTY)
        storeBlob(EMPTY_SHA)
        answer(commitOf(refused), MutationOutcome.REJECTED)
        val open = captures.open(Origin(OriginType.CAMERA))
        captures.addFile(open, OTHER.byteInputStream(), photo)
        for (id in listOf(pending, held, refused, open)) backedUp(id, BACKUP)

        clock.now = BACKUP.plus(Duration.ofDays(3650))

        assertEquals(0, cleanup.auto())
        for (sha in listOf(ABC_SHA, NIST_448_SHA, EMPTY_SHA, OTHER_SHA)) assertTrue(sha, files.has(sha))
    }

    @Test
    fun `an original in no Hub backup stays by itself, as when no backup ever ran`() {
        val id = committed(ABC)
        db.cache().put(CachedRow("attachment", attachmentsOf(id).single(), 1, "{}"))

        clock.now = BACKUP.plus(Duration.ofDays(3650))

        assertEquals(0, cleanup.auto())
        assertTrue(files.has(ABC_SHA))
        assertNotNull(db.captures().get(id))
    }

    @Test
    fun `a copy goes only once every attachment of it qualifies`() {
        val first = committed(ABC)
        val second = committed(ABC)
        backedUp(first, BACKUP)
        clock.now = BACKUP.plus(Duration.ofDays(30))

        assertEquals(0, cleanup.auto())
        assertTrue(files.has(ABC_SHA))
        assertNotNull(db.captures().get(first))

        backedUp(second, BACKUP.plus(Duration.ofDays(29)))
        clock.now = BACKUP.plus(Duration.ofDays(36))

        assertEquals(1, cleanup.auto())
        assertFalse(files.has(ABC_SHA))
        assertNull(db.captures().get(first))
        assertNull(db.captures().get(second))
    }

    @Test
    fun `the retention is the user's to set`() {
        val id = committed(ABC)
        backedUp(id, BACKUP)
        retentionDays = 30

        clock.now = BACKUP.plus(Duration.ofDays(29))
        assertEquals(0, cleanup.auto())
        clock.now = BACKUP.plus(Duration.ofDays(30))
        assertEquals(1, cleanup.auto())

        val next = committed(NIST_448)
        backedUp(next, clock.now)
        retentionDays = 0
        assertEquals(1, cleanup.auto())
        assertFalse(files.has(NIST_448_SHA))
    }

    @Test
    fun `a capture keeps its rows while a copy of it stays, and the copies that went are no longer uploaded`() {
        val both = sealed(ABC, NIST_448)
        storeBlob(ABC_SHA)
        storeBlob(NIST_448_SHA)
        settle(both)
        backedUp(both, BACKUP)
        val waiting = sealed(NIST_448)
        clock.now = BACKUP.plus(Duration.ofDays(7))

        assertEquals(1, cleanup.auto())

        assertFalse(files.has(ABC_SHA))
        assertNull(db.blobs().get(ABC_SHA))
        assertTrue(files.has(NIST_448_SHA))
        assertNotNull(db.captures().get(both))
        assertNotNull(db.outbox().byMutationId(commitOf(both)))
        assertNotNull(db.captures().get(waiting))
    }

    @Test
    fun `a commit the previous Hub answered is never dropped by itself`() {
        val id = committed(ABC)
        backedUp(id, BACKUP)
        moveToAnotherHub()

        clock.now = BACKUP.plus(Duration.ofDays(3650))

        assertEquals(0, cleanup.auto())
        assertTrue(files.has(ABC_SHA))
    }

    @Test
    fun `a commit the previous Hub answered is not dropped by itself even once a backup of it shows up again`() {
        val id = committed(ABC)
        moveToAnotherHub()
        // Paired again with the Hub there was: its feed from since=0 brings the backup back.
        backedUp(id, BACKUP)
        clock.now = BACKUP.plus(Duration.ofDays(3650))

        assertEquals(0, cleanup.auto())
        assertTrue(files.has(ABC_SHA))
    }

    @Test
    fun `a capture whose last copy goes after the others went in an earlier pass goes with its commit`() {
        val both = sealed(ABC, NIST_448)
        storeBlob(ABC_SHA)
        storeBlob(NIST_448_SHA)
        val bothCommit = commitOf(both)
        settle(both)
        backedUp(both, BACKUP)
        val waiting = sealed(NIST_448)
        clock.now = BACKUP.plus(Duration.ofDays(7))
        assertEquals(1, cleanup.auto())

        settle(waiting)
        backedUp(waiting, BACKUP)
        assertEquals(1, cleanup.auto())

        assertNull(db.captures().get(both))
        assertNull(db.outbox().byMutationId(bothCommit))
        assertNull(db.captures().get(waiting))
    }

    @Test
    fun `free up space drops only what the user was warned of`() {
        val warned = committed(ABC)
        backedUp(warned, BACKUP)
        val plan = cleanup.plan()
        assertEquals(LocalCleanup.Plan(1, ABC.length.toLong(), emptySet(), emptySet(), setOf(ABC_SHA)), plan)
        // A pass acknowledges another capture while the dialog is up: it is in no backup yet, and the user was not told.
        committed(NIST_448)

        assertEquals(1, cleanup.free(plan))

        assertFalse(files.has(ABC_SHA))
        assertTrue(files.has(NIST_448_SHA))
    }

    @Test
    fun `free up space keeps a copy the user was warned of that no longer qualifies`() {
        committed(ABC)
        val plan = cleanup.plan()
        // Another capture of the same bytes comes before the user confirms, and the Hub has not acknowledged it.
        sealed(ABC)

        assertEquals(0, cleanup.free(plan))

        assertTrue(files.has(ABC_SHA))
    }

    @Test
    fun `free up space names what it would drop and its warnings, then drops every committed copy and nothing else`() {
        val previous = committed(ABC)
        backedUp(previous, BACKUP)
        moveToAnotherHub()
        val fresh = committed(NIST_448)
        backedUp(fresh, BACKUP)
        val notBackedUp = committed(EMPTY)
        val pending = sealed(OTHER)
        storeBlob(OTHER_SHA)
        val refused = sealed(REFUSED)
        storeBlob(REFUSED_SHA)
        answer(commitOf(refused), MutationOutcome.REJECTED)
        val open = captures.open(Origin(OriginType.CAMERA))
        captures.addFile(open, OPEN.byteInputStream(), photo)

        assertEquals(
            LocalCleanup.Plan(
                files = 3,
                bytes = (ABC.length + NIST_448.length).toLong(),
                notBackedUp = setOf(EMPTY_SHA),
                previousHubOnly = setOf(ABC_SHA),
                copies = setOf(ABC_SHA, NIST_448_SHA, EMPTY_SHA),
            ),
            cleanup.plan(),
        )
        assertTrue("nothing goes as the user is asked", listOf(ABC_SHA, NIST_448_SHA, EMPTY_SHA).all(files::has))

        assertEquals(3, cleanup.free(cleanup.plan()))

        for (sha in listOf(ABC_SHA, NIST_448_SHA, EMPTY_SHA)) assertFalse(sha, files.has(sha))
        for (id in listOf(previous, fresh, notBackedUp)) {
            assertNull(id, db.captures().get(id))
            assertNull(id, db.outbox().inStates(TransferState.entries.map { it.column }).firstOrNull { it.entityId == id })
        }
        for (sha in listOf(OTHER_SHA, REFUSED_SHA, OPEN_SHA)) assertTrue(sha, files.has(sha))
        for (id in listOf(pending, refused, open)) assertNotNull(id, db.captures().get(id))
        assertEquals(LocalCleanup.Plan(0, 0, emptySet(), emptySet(), emptySet()), cleanup.plan())
    }

    /** #218: what the user was told of a copy no longer holds, so it waits until they are asked again. */
    @Test
    fun `free up space keeps a copy that is only on the previous Hub since the user was asked`() {
        backedUp(committed(ABC), BACKUP)
        val plan = cleanup.plan()
        assertEquals(emptySet<String>(), plan.previousHubOnly)
        moveToAnotherHub()

        assertEquals(0, cleanup.free(plan))

        assertTrue(files.has(ABC_SHA))
        assertEquals(setOf(ABC_SHA), cleanup.plan().previousHubOnly)
    }

    /** The Hub was restored while the question was up, and took the capture again, in no backup of it. */
    @Test
    fun `free up space keeps a copy that is in no backup since the user was asked`() {
        val id = committed(ABC)
        backedUp(id, BACKUP)
        val plan = cleanup.plan()
        assertEquals(emptySet<String>(), plan.notBackedUp)
        sync.epochChanged(RESTORED_EPOCH)
        settle(id)

        assertEquals(0, cleanup.free(plan))

        assertTrue(files.has(ABC_SHA))
        assertEquals(setOf(ABC_SHA), cleanup.plan().notBackedUp)
    }

    @Test
    fun `free up space keeps a copy the user was told is only on the laptop that is now only on the previous Hub`() {
        committed(ABC)
        val plan = cleanup.plan()
        assertEquals(setOf(ABC_SHA), plan.notBackedUp)
        moveToAnotherHub()

        assertEquals(0, cleanup.free(plan))

        assertTrue(files.has(ABC_SHA))
        assertEquals(1, cleanup.free(cleanup.plan()))
        assertFalse(files.has(ABC_SHA))
    }

    @Test
    fun `free up space keeps a copy the user was told is only on the previous Hub that is now only on the laptop too`() {
        committed(ABC)
        moveToAnotherHub()
        val plan = cleanup.plan()
        assertEquals(setOf(ABC_SHA), plan.previousHubOnly)
        assertEquals(emptySet<String>(), plan.notBackedUp)
        // The new Hub takes another capture of the same bytes, in no backup of it yet.
        committed(ABC)

        assertEquals(0, cleanup.free(plan))

        assertTrue(files.has(ABC_SHA))
        assertEquals(1, cleanup.free(cleanup.plan()))
        assertFalse(files.has(ABC_SHA))
    }

    @Test
    fun `free up space drops a copy the user was told is only on the laptop that is backed up since`() {
        val id = committed(ABC)
        val plan = cleanup.plan()
        assertEquals(setOf(ABC_SHA), plan.notBackedUp)
        backedUp(id, BACKUP)

        assertEquals(1, cleanup.free(plan))

        assertFalse(files.has(ABC_SHA))
    }

    @Test
    fun `free up space takes no copy that came to qualify since the user was asked`() {
        val plan = cleanup.plan()
        backedUp(committed(ABC), BACKUP)

        assertEquals(0, cleanup.free(plan))

        assertTrue(files.has(ABC_SHA))
    }

    /** #218: a purge is for a deletion an instructor or a participant asks for, so the originals here follow it. */
    @Test
    fun `an original the Hub purged goes with the next cleanup, whatever the retention and its backup`() {
        retentionDays = 365
        val inNoBackup = committed(ABC)
        val inABackup = committed(NIST_448)
        backedUp(inABackup, BACKUP)
        val commits = listOf(inNoBackup, inABackup).map(::commitOf)
        assertEquals(0, cleanup.auto())
        purge(inNoBackup, ABC_SHA)
        purge(inABackup, NIST_448_SHA)

        assertEquals(2, cleanup.auto())

        for (sha in listOf(ABC_SHA, NIST_448_SHA)) {
            assertFalse(sha, files.has(sha))
            assertNull(sha, db.blobs().get(sha))
        }
        assertEquals(emptyList<CaptureOutbox.CaptureView>(), views())
        for (commit in commits) assertNull(db.outbox().byMutationId(commit))
    }

    @Test
    fun `an original the Hub purged is not counted as only on the laptop, and goes as the user frees up space`() {
        val purged = committed(ABC)
        committed(NIST_448)
        purge(purged, ABC_SHA)

        val plan = cleanup.plan()
        assertEquals(setOf(ABC_SHA, NIST_448_SHA), plan.copies)
        assertEquals(setOf(NIST_448_SHA), plan.notBackedUp)

        assertEquals(2, cleanup.free(plan))
        assertFalse(files.has(ABC_SHA))
    }

    @Test
    fun `free up space drops a copy the Hub purged since the user was asked`() {
        val id = committed(ABC)
        backedUp(id, BACKUP)
        val plan = cleanup.plan()
        purge(id, ABC_SHA)

        assertEquals(1, cleanup.free(plan))

        assertFalse(files.has(ABC_SHA))
    }

    @Test
    fun `purging one file of a capture leaves its other file and its commit`() {
        val both = sealed(ABC, NIST_448)
        storeBlob(ABC_SHA)
        storeBlob(NIST_448_SHA)
        settle(both)
        purge(both, ABC_SHA)

        assertEquals(1, cleanup.auto())

        assertFalse(files.has(ABC_SHA))
        assertTrue(files.has(NIST_448_SHA))
        assertNotNull(db.captures().get(both))
        assertNotNull(db.outbox().byMutationId(commitOf(both)))
    }

    @Test
    fun `a copy with a purged attachment follows the backup and the retention of its live one`() {
        val purged = committed(ABC)
        val live = committed(ABC)
        purge(purged, ABC_SHA)

        assertEquals(0, cleanup.auto())
        assertEquals(setOf(ABC_SHA), cleanup.plan().notBackedUp)

        backedUp(live, BACKUP)
        assertEquals(emptySet<String>(), cleanup.plan().notBackedUp)
        clock.now = BACKUP.plus(Duration.ofDays(7)).minusMillis(1)
        assertEquals(0, cleanup.auto())
        assertTrue(files.has(ABC_SHA))

        clock.now = BACKUP.plus(Duration.ofDays(7))
        assertEquals(1, cleanup.auto())
        assertFalse(files.has(ABC_SHA))
        assertEquals(emptyList<CaptureOutbox.CaptureView>(), views())
    }

    @Test
    fun `a purged original stays while the Hub has not acknowledged another capture of the same bytes`() {
        val purged = committed(ABC)
        val plan = cleanup.plan()
        val waiting = sealed(ABC)
        purge(purged, ABC_SHA)

        assertEquals("pending", 0, cleanup.auto())
        assertEquals("pending", 0, cleanup.free(plan))
        answer(commitOf(waiting), MutationOutcome.REJECTED)
        assertEquals("rejected", 0, cleanup.auto())
        assertEquals("rejected", 0, cleanup.free(plan))

        assertEquals(emptySet<String>(), cleanup.plan().copies)
        assertTrue(files.has(ABC_SHA))
        assertNotNull(db.captures().get(waiting))
    }

    /** The feed's rows of a capture may come over two pages, so only a pull that ended tells what the Hub does not have. */
    @Test
    fun `an original whose attachment row is not here is not taken for purged before the pull after its commit ends`() {
        val id = sealed(ABC)
        storeBlob(ABC_SHA)
        db.cache().put(CachedRow("capture", id, 1, "{}"))

        answer(commitOf(id), MutationOutcome.APPLIED)
        assertEquals("acked", 0, cleanup.auto())
        assertEquals("acked", setOf(ABC_SHA), cleanup.plan().notBackedUp)

        sync.beginPull()
        sync.applyPage(page(listOf(row(EntityName.CAPTURE, id)), hasMore = true))
        assertEquals("pulling", 0, cleanup.auto())
        assertEquals("pulling", setOf(ABC_SHA), cleanup.plan().notBackedUp)
        assertTrue(files.has(ABC_SHA))
    }

    @Test
    fun `an original whose capture's row is not here either is not taken for purged`() {
        val id = sealed(ABC)
        storeBlob(ABC_SHA)
        answer(commitOf(id), MutationOutcome.APPLIED)
        pull(emptyList())

        assertEquals(0, cleanup.auto())

        assertTrue(files.has(ABC_SHA))
        assertEquals(setOf(ABC_SHA), cleanup.plan().notBackedUp)
    }

    @Test
    fun `an original is not taken for purged after an epoch change until the feed is read again`() {
        val id = committed(ABC)
        backedUp(id, BACKUP)
        sync.epochChanged(RESTORED_EPOCH)
        assertEquals("pending", 0, cleanup.auto())
        assertEquals("pending", emptySet<String>(), cleanup.plan().copies)

        answer(commitOf(id), MutationOutcome.APPLIED)
        assertEquals("acked", 0, cleanup.auto())
        sync.beginPull()
        assertEquals("pulling", 0, cleanup.auto())

        assertTrue(files.has(ABC_SHA))
    }

    /** The Hub was restored to before the purge, before a cleanup ran here: what it holds again is kept as any other. */
    @Test
    fun `a restore that undoes the purge has the original kept until its backup is old enough`() {
        val id = committed(ABC)
        purge(id, ABC_SHA)
        sync.epochChanged(RESTORED_EPOCH)
        settle(id)

        assertEquals(0, cleanup.auto())
        assertEquals(setOf(ABC_SHA), cleanup.plan().notBackedUp)

        backedUp(id, BACKUP)
        clock.now = BACKUP.plus(Duration.ofDays(7))
        assertEquals(1, cleanup.auto())
    }

    @Test
    fun `an original only the previous Hub acknowledged is not taken for purged`() {
        val id = committed(ABC)
        moveToAnotherHub()
        assertEquals(0, cleanup.auto())
        // Paired again with the Hub there was, which purged the file meanwhile.
        db.cache().put(CachedRow("capture", id, 1, "{}"))

        assertEquals(0, cleanup.auto())
        assertEquals(setOf(ABC_SHA), cleanup.plan().previousHubOnly)
        assertTrue(files.has(ABC_SHA))
    }

    @Test
    fun `a purged original stays while the previous Hub acknowledged another capture of the same bytes`() {
        committed(ABC)
        moveToAnotherHub()
        purge(committed(ABC), ABC_SHA)

        assertEquals(0, cleanup.auto())

        val plan = cleanup.plan()
        assertEquals(setOf(ABC_SHA), plan.previousHubOnly)
        assertEquals(emptySet<String>(), plan.notBackedUp)
        assertTrue(files.has(ABC_SHA))
    }

    @Test
    fun `an original whose attachment row does not read is not taken for purged`() {
        val id = committed(ABC)
        clock.now = BACKUP.plus(Duration.ofDays(3650))
        for (row in listOf("{}", """{"backed_up_at":null}""", """{"backed_up_at":"soon"}""", """{"backed_up_at":[]}""", "not JSON")) {
            db.cache().put(CachedRow("attachment", attachmentsOf(id).single(), 1, row))
            assertEquals(row, 0, cleanup.auto())
            assertEquals(row, setOf(ABC_SHA), cleanup.plan().notBackedUp)
        }
        assertTrue(files.has(ABC_SHA))
    }

    @Test
    fun `a committed capture of a url alone keeps its commit, as it holds no original`() {
        val id = captures.open(Origin(OriginType.SHARE), url = "https://example.invalid/notice")
        captures.seal(id)
        val commit = commitOf(id)
        settle(id)

        assertEquals(0, cleanup.free(cleanup.plan()))
        clock.now = BACKUP.plus(Duration.ofDays(3650))
        assertEquals(0, cleanup.auto())

        assertNotNull(db.outbox().byMutationId(commit))
        assertNotNull(db.captures().get(id))
    }

    /**
     * #136: the same bytes captured again while cleanup is deleting their old copy. A capture that comes to an end in
     * that window would keep only the copy cleanup deletes next; one that cannot must wait until cleanup is done.
     */
    @Test
    fun `bytes captured again as cleanup deletes their old copy keep the new copy`() {
        val old = committed(ABC)
        backedUp(old, BACKUP)
        clock.now = BACKUP.plus(Duration.ofDays(7))
        var again: String? = null
        var failure: Throwable? = null
        lateinit var writer: Thread
        files.beforeDrop = {
            writer = thread {
                try {
                    again = sealed(ABC)
                } catch (thrown: Throwable) {
                    failure = thrown
                }
            }
            writer.join(WINDOW_MS)
            assertEquals("the capture did not wait for cleanup", Thread.State.BLOCKED, writer.state)
        }

        assertEquals(1, cleanup.auto())
        writer.join(WRITER_MS)

        assertFalse("the capture did not finish", writer.isAlive)
        failure?.let { throw it }
        assertNull(db.captures().get(old))
        assertEquals(listOf(ABC_SHA), db.captures().blobsOf(again!!))
        assertNotNull(db.blobs().get(ABC_SHA))
        assertTrue("the new capture's only copy is gone", files.verify(ABC_SHA))
    }

    /** #136: the same bytes copied in as cleanup runs, before the capture holding them is written. */
    @Test
    fun `bytes copied in again as cleanup runs keep the new copy`() {
        val old = committed(ABC)
        backedUp(old, BACKUP)
        clock.now = BACKUP.plus(Duration.ofDays(7))
        var dropped = -1

        val again = captures.capture(
            Origin(OriginType.SHARE),
            listOf(
                Incoming({ ABC.byteInputStream() }, photo),
                Incoming({ OTHER.byteInputStream().also { dropped = cleanup.auto() } }, photo),
            ),
        )

        assertEquals(1, dropped)
        assertNull(db.captures().get(old))
        assertEquals(setOf(ABC_SHA, OTHER_SHA), db.captures().blobsOf(again).toSet())
        assertTrue("the new capture's copy is gone", files.verify(ABC_SHA))
        assertTrue(files.verify(OTHER_SHA))
    }

    /** #136: no cleanup runs between a capture putting its copy in place and writing the rows that name it. */
    @Test
    fun `cleanup waits while a capture writes the rows naming its copy`() {
        val old = committed(ABC)
        backedUp(old, BACKUP)
        clock.now = BACKUP.plus(Duration.ofDays(7))
        var dropped = -1
        var failure: Throwable? = null
        lateinit var cleaner: Thread

        val again = files.put(listOf({ ABC.byteInputStream() })) { _ ->
            cleaner = thread {
                try {
                    dropped = cleanup.auto()
                } catch (thrown: Throwable) {
                    failure = thrown
                }
            }
            cleaner.join(WINDOW_MS)
            assertTrue("cleanup ran while the rows were being written", cleaner.isAlive)
            sealed(ABC)
        }
        cleaner.join(WRITER_MS)

        assertFalse("cleanup did not finish", cleaner.isAlive)
        failure?.let { throw it }
        assertEquals(0, dropped)
        assertNotNull(db.captures().get(old))
        assertEquals(listOf(ABC_SHA), db.captures().blobsOf(again))
        assertTrue("the new capture's only copy is gone", files.verify(ABC_SHA))
    }

    /** #136: no capture puts its copy in place while cleanup forgets the rows of the same bytes. */
    @Test
    fun `a capture waits while cleanup forgets the rows of the same bytes`() {
        committed(ABC)
        var again: String? = null
        var failure: Throwable? = null
        lateinit var writer: Thread

        files.forget {
            writer = thread {
                try {
                    again = sealed(ABC)
                } catch (thrown: Throwable) {
                    failure = thrown
                }
            }
            writer.join(WINDOW_MS)
            assertTrue("a capture wrote its rows while cleanup forgot those of the same bytes", writer.isAlive)
            setOf(ABC_SHA)
        }
        writer.join(WRITER_MS)

        assertFalse("the capture did not finish", writer.isAlive)
        failure?.let { throw it }
        assertEquals(listOf(ABC_SHA), db.captures().blobsOf(again!!))
        assertTrue("the new capture's only copy is gone", files.verify(ABC_SHA))
    }

    /** #136: a copy found to hold other bytes, dropped as the same bytes are captured again, keeps the new copy. */
    @Test
    fun `bytes captured again as a lost copy is dropped keep the new copy`() {
        sealed(ABC)
        files.file(ABC_SHA).writeText("not abc")
        var again: String? = null
        var failure: Throwable? = null
        lateinit var writer: Thread
        files.beforeDrop = {
            writer = thread {
                try {
                    again = sealed(ABC)
                } catch (thrown: Throwable) {
                    failure = thrown
                }
            }
            writer.join(WINDOW_MS)
        }

        sync.onUpload(ABC_SHA, BlobEvent.COPY_LOST)
        writer.join(WRITER_MS)

        assertFalse("the capture did not finish", writer.isAlive)
        failure?.let { throw it }
        assertTrue("the new capture's only copy is gone", files.verify(ABC_SHA))
        assertNotNull("the new capture's blob row is gone", db.blobs().get(ABC_SHA))
        assertEquals(listOf(ABC_SHA), db.captures().blobsOf(again!!))
    }

    @Test
    fun `a copy that cannot be deleted is left, and the others still go`() {
        sealed(ABC, NIST_448)
        files.failing = ABC_SHA

        val forgotten = files.forget { setOf(ABC_SHA, NIST_448_SHA) }

        assertEquals(setOf(ABC_SHA, NIST_448_SHA), forgotten.copies)
        assertEquals(setOf(ABC_SHA), forgotten.left.keys)
        assertTrue(files.has(ABC_SHA))
        assertFalse(files.has(NIST_448_SHA))
    }

    @Test
    fun `the row of another capture is no evidence that the Hub purged a file of this one`() {
        val id = sealed(ABC)
        storeBlob(ABC_SHA)
        answer(commitOf(id), MutationOutcome.APPLIED)
        pull(listOf(row(EntityName.CAPTURE, ANOTHER_CAPTURE)))

        assertEquals(0, cleanup.auto())

        assertTrue(files.has(ABC_SHA))
        assertEquals(setOf(ABC_SHA), cleanup.plan().notBackedUp)
    }

    /** #218 decision 7: the Hub was restored to before a capture whose one copy went, and the other goes to it alone. */
    @Test
    fun `a capture the Hub purged a file of comes back to a restored Hub without it`() {
        val id = recording()
        val sent = commit(id)
        purge(id, ABC_SHA)
        assertEquals(1, cleanup.auto())
        sync.epochChanged(RESTORED_EPOCH)

        lacks(id, ABC_SHA, NIST_448_SHA)

        assertCommitsOnlyTheRest(sent, id)
    }

    @Test
    fun `a capture the user freed a file of comes back to a restored Hub without it`() {
        val id = recording()
        val sent = commit(id)
        val open = captures.open(Origin(OriginType.CAMERA))
        captures.addFile(open, NIST_448.byteInputStream(), photo)
        val plan = cleanup.plan()
        assertEquals(setOf(ABC_SHA), plan.copies)
        assertEquals(1, cleanup.free(plan))
        sync.epochChanged(RESTORED_EPOCH)

        lacks(id, ABC_SHA, NIST_448_SHA)

        assertCommitsOnlyTheRest(sent, id)
    }

    /** [id], whose commit was [sent], waits for the one file it has left under a new commit, which the Hub then takes. */
    private fun assertCommitsOnlyTheRest(sent: CommitCapture, id: String) {
        val rest = commit(id)
        assertNotEquals(sent.mutationId, rest.mutationId)
        assertEquals(sent.capture.copy(attachments = sent.capture.attachments.drop(1)), rest.capture)
        assertNull(db.outbox().byMutationId(sent.mutationId))
        assertEquals(TransferState.HELD.column, stateOf(rest))
        assertEquals("only the file left is asked for", listOf(NIST_448_SHA), sync.uploads().map { it.sha256 })
        assertEquals(CaptureOutbox.CaptureView(id, sealed = true, CaptureOutbox.CaptureTransfer.PENDING, attachments = 1), views().single { it.id == id })

        storeBlob(NIST_448_SHA)
        assertEquals(listOf(rest.mutationId), sync.nextBatch().map { it.mutationId })
        settle(id)

        assertEquals(TransferState.SETTLED.column, stateOf(rest))
        assertEquals(0L, sync.backlog().rejectedMutations)
        assertEquals(setOf(NIST_448_SHA), stored())
    }

    @Test
    fun `the new commit goes at once when the restored Hub lacks only the file that is gone here`() {
        val sent = partlyPurged()
        val id = sent.capture.id

        lacks(id, ABC_SHA)

        val rest = commit(id)
        assertEquals(listOf(rest.mutationId), sync.nextBatch().map { it.mutationId })
        assertEquals(sent.capture.attachments.drop(1), rest.capture.attachments)
        assertEquals(emptyList<SyncStore.Upload>(), sync.uploads())
    }

    @Test
    fun `a file that is gone here is left out though the restored Hub lacks only another`() {
        val sent = partlyPurged()
        val id = sent.capture.id

        lacks(id, NIST_448_SHA)
        storeBlob(NIST_448_SHA)

        val rest = commit(id)
        assertEquals(listOf(rest.mutationId), sync.nextBatch().map { it.mutationId })
        assertEquals(sent.capture.attachments.drop(1), rest.capture.attachments)
    }

    /** One transaction (decision 7): a process that dies in it has the old commit, whole, and is answered the same again. */
    @Test
    fun `a new commit that is cut as it takes the place of the old one leaves the old one`() {
        val sent = partlyPurged()
        val id = sent.capture.id
        val sqlite = db.openHelper.writableDatabase
        sqlite.execSQL("CREATE TRIGGER cut BEFORE DELETE ON local_attachment BEGIN SELECT RAISE(ABORT, 'cut'); END")

        assertThrows(SQLiteException::class.java) { lacks(id, ABC_SHA, NIST_448_SHA) }

        assertEquals(sent, commit(id))
        assertEquals(TransferState.PENDING.column, stateOf(sent))
        assertEquals(2, attachmentsOf(id).size)
        assertEquals(emptyList<SyncStore.Upload>(), sync.uploads())

        sqlite.execSQL("DROP TRIGGER cut")
        lacks(id, ABC_SHA, NIST_448_SHA)
        assertEquals(1, commit(id).capture.attachments.size)
        assertEquals(1, attachmentsOf(id).size)
    }

    @Test
    fun `one commit is left when the answer to it is lost, or one to the old commit comes late`() {
        val sent = partlyPurged()
        val id = sent.capture.id
        lacks(id, ABC_SHA)
        val rest = commit(id)

        sync.onResults(listOf(MutationResult(sent.mutationId, MutationOutcome.APPLIED)))
        assertEquals(TransferState.PENDING.column, stateOf(rest))
        val first = MutationResult(rest.mutationId, MutationOutcome.APPLIED)
        sync.onResults(listOf(MutationResult(rest.mutationId, MutationOutcome.DUPLICATE, original = first)))

        assertEquals(rest, commit(id))
        assertEquals(TransferState.ACKED.column, stateOf(rest))
        assertEquals(emptyList<SyncStore.Outgoing>(), sync.nextBatch())
    }

    /**
     * A Hub restored after that from a backup of the whole capture holds other content under its id: the capture, with
     * at least the files the new commit names. So it took it, but which copies may go is for the rows it sends to say.
     */
    @Test
    fun `a Hub that has the whole capture took the rest of it, and no copy goes by that`() {
        val sent = partlyPurged()
        val id = sent.capture.id
        lacks(id, ABC_SHA)
        val rest = commit(id)

        refuse(rest, RejectReason.ID_REUSE)

        assertEquals(TransferState.ACKED.column, stateOf(rest))
        assertEquals(0L, sync.backlog().rejectedMutations)
        clock.now = BACKUP.plus(Duration.ofDays(400))
        assertEquals(0, cleanup.auto())
        assertEquals(setOf(NIST_448_SHA), cleanup.plan().notBackedUp)

        pull(whole(sent))

        assertEquals(TransferState.SETTLED.column, stateOf(rest))
        assertEquals(0, cleanup.auto())
        assertEquals(setOf(NIST_448_SHA), cleanup.plan().notBackedUp)
        assertEquals(CaptureOutbox.CaptureTransfer.COMMITTED, views().single().transfer)
        assertTrue(files.has(NIST_448_SHA))
    }

    /** The dialog was open since before the restore, when the copy left was in a backup: it warned of nothing. */
    @Test
    fun `a plan made before the restore takes no copy it did not warn of`() {
        val id = partlyPurged().capture.id
        lacks(id, ABC_SHA, NIST_448_SHA)
        storeBlob(NIST_448_SHA)
        settle(id)
        val rest = commit(id)
        backedUp(id, BACKUP)
        val asked = cleanup.plan()
        assertEquals(setOf(NIST_448_SHA), asked.copies)
        assertEquals(emptySet<String>(), asked.notBackedUp)

        sync.epochChanged(EPOCH)
        refuse(rest, RejectReason.ID_REUSE)

        assertEquals(0, cleanup.free(asked))
        assertTrue(files.has(NIST_448_SHA))
    }

    @Test
    fun `an id_reuse of any other mutation a Hub took is refused as before`() {
        val create = commitOf(UserData(db).create(ItemData(ItemKind.COURSE, "자료구조", fields = JsonObject(emptyMap()))))
        answer(create, MutationOutcome.APPLIED)
        pull(emptyList())
        sync.epochChanged(RESTORED_EPOCH)

        sync.onResults(listOf(MutationResult(create, MutationOutcome.REJECTED, reason = RejectReason.ID_REUSE)))

        assertEquals(TransferState.REJECTED.column, checkNotNull(db.outbox().byMutationId(create)).state)
    }

    @Test
    fun `the answer of a Hub that has the whole capture counts when it comes as a duplicate`() {
        val sent = partlyPurged()
        lacks(sent.capture.id, ABC_SHA)
        val rest = commit(sent.capture.id)

        val first = MutationResult(rest.mutationId, MutationOutcome.REJECTED, reason = RejectReason.ID_REUSE)
        sync.onResults(listOf(MutationResult(rest.mutationId, MutationOutcome.DUPLICATE, original = first)))

        assertEquals(TransferState.ACKED.column, stateOf(rest))
    }

    @Test
    fun `a capture comes back each time though a Hub that has all of it answered between, and a purge there is followed`() {
        val sent = partlyPurged()
        val id = sent.capture.id
        lacks(id, ABC_SHA, NIST_448_SHA)
        storeBlob(NIST_448_SHA)
        settle(id)
        val rest = commit(id)

        repeat(2) {
            sync.epochChanged(EPOCH)
            refuse(rest, RejectReason.ID_REUSE)
            pull(whole(sent))
            assertEquals(0, cleanup.auto())

            sync.epochChanged(RESTORED_EPOCH)
            lacks(id, NIST_448_SHA)
            assertEquals(listOf(NIST_448_SHA), sync.uploads().map { it.sha256 })
            storeBlob(NIST_448_SHA)
            settle(id)
            assertEquals(rest, commit(id))
        }
        sync.epochChanged(EPOCH)
        refuse(rest, RejectReason.ID_REUSE)
        pull(whole(sent))
        purge(id, NIST_448_SHA)

        assertEquals(1, cleanup.auto())
        assertEquals(emptyList<CaptureOutbox.CaptureView>(), views())
    }

    @Test
    fun `the materials of a Hub that has the whole capture list the file that is gone here`() {
        val sent = partlyPurged(ABC, NIST_448, role = AttachmentRole.FILE)
        lacks(sent.capture.id, ABC_SHA)
        refuse(commit(sent.capture.id), RejectReason.ID_REUSE)

        pull(whole(sent))

        val listed = runBlocking { MaterialShelf(db).observe().first() }.map { it.attachment.blobSha256 }
        assertEquals(setOf(ABC_SHA, NIST_448_SHA), listed.toSet())
        assertEquals(listOf(NIST_448_SHA), listed.filter(files::has))
    }

    @Test
    fun `a commit no Hub took is refused by a Hub that has other content under its id`() {
        val id = recording(taken = false)

        refuse(commit(id), RejectReason.ID_REUSE)

        assertEquals(CaptureOutbox.CaptureTransfer.NEEDS_ATTENTION, views().single().transfer)
        assertEquals(emptySet<String>(), cleanup.plan().copies)
    }

    @Test
    fun `a commit a Hub took is refused for any other reason as before`() {
        val sent = partlyPurged()
        lacks(sent.capture.id, ABC_SHA)

        refuse(commit(sent.capture.id), RejectReason.LINK_TARGET_MISSING)

        assertEquals(CaptureOutbox.CaptureTransfer.NEEDS_ATTENTION, views().single().transfer)
        assertEquals(emptySet<String>(), cleanup.plan().copies)
    }

    @Test
    fun `each file that is gone is left out when more than one is`() {
        val sent = partlyPurged(ABC, OTHER, NIST_448)
        val id = sent.capture.id

        lacks(id, ABC_SHA, OTHER_SHA, NIST_448_SHA)

        assertEquals(sent.capture.attachments.takeLast(1), commit(id).capture.attachments)
        assertEquals(listOf(NIST_448_SHA), db.captures().attachments(id).map { it.sha256 })
    }

    @Test
    fun `two captures of one file that is gone each come back with their own rest`() {
        val one = taken(ABC, NIST_448)
        val other = taken(ABC, OTHER)
        purge(one, ABC_SHA)
        purge(other, ABC_SHA)
        assertEquals(1, cleanup.auto())
        sync.epochChanged(RESTORED_EPOCH)

        lacks(one, ABC_SHA, NIST_448_SHA)
        assertEquals(listOf(ABC_SHA, OTHER_SHA), db.captures().attachments(other).map { it.sha256 })
        lacks(other, ABC_SHA, OTHER_SHA)

        assertEquals(listOf(NIST_448_SHA), commit(one).capture.attachments.map { it.blobSha256 })
        assertEquals(listOf(OTHER_SHA), commit(other).capture.attachments.map { it.blobSha256 })
        assertEquals(setOf(NIST_448_SHA, OTHER_SHA), sync.uploads().map { it.sha256 }.toSet())
    }

    /** A process that died as it cleaned up left the copy without its row. */
    @Test
    fun `a copy that is left goes up though its row went`() {
        val sent = partlyPurged()
        db.blobs().remove(NIST_448_SHA)

        lacks(sent.capture.id, ABC_SHA, NIST_448_SHA)

        assertEquals(listOf(NIST_448_SHA), sync.uploads().map { it.sha256 })
        assertEquals(TransferState.HELD.column, stateOf(commit(sent.capture.id)))
    }

    @Test
    fun `the retry answers in a row of the old commit do not count for the new one`() {
        val id = recording()
        sync.epochChanged(RESTORED_EPOCH)
        repeat(2) {
            lacks(id, ABC_SHA, NIST_448_SHA)
            storeBlob(ABC_SHA)
            storeBlob(NIST_448_SHA)
        }
        assertTrue(files.file(ABC_SHA).delete())
        lacks(id, ABC_SHA)

        lacks(id, NIST_448_SHA)

        assertEquals(TransferState.HELD.column, stateOf(commit(id)))
    }

    /** Decision 7: only what a Hub took before is sent without a file, since one lost before that is an accident. */
    @Test
    fun `a commit no Hub took goes to needs attention whole when a copy of it is gone`() {
        val id = recording(taken = false)
        val sent = commit(id)
        assertTrue(files.file(ABC_SHA).delete())

        lacks(id, ABC_SHA, NIST_448_SHA)

        assertEquals(sent, commit(id))
        assertEquals(TransferState.REJECTED.column, stateOf(sent))
        assertEquals(2, attachmentsOf(id).size)
        assertTrue(files.has(NIST_448_SHA))
    }

    @Test
    fun `a commit a Hub refused counts as one no Hub took after the user moved to another`() {
        val id = recording(taken = false)
        val sent = commit(id)
        answer(sent.mutationId, MutationOutcome.REJECTED)
        moveToAnotherHub()
        assertTrue(files.file(ABC_SHA).delete())

        lacks(id, ABC_SHA, NIST_448_SHA)

        assertEquals(sent, commit(id))
        assertEquals(TransferState.REJECTED.column, stateOf(sent))
    }

    /** The user moved to another Hub before the restored one answered: the commit goes to the new one (decision B). */
    @Test
    fun `a commit a Hub took before the user moved to another goes to that one without the file that is gone`() {
        val sent = partlyPurged()
        val id = sent.capture.id
        moveToAnotherHub()

        lacks(id, ABC_SHA, NIST_448_SHA)

        val rest = commit(id)
        assertEquals(sent.capture.attachments.drop(1), rest.capture.attachments)
        assertEquals(TransferState.HELD.column, stateOf(rest))
    }

    @Test
    fun `a change of Hub keeps who took a commit still to send, and forgets the other answers`() {
        val held = partlyPurged().capture.id
        val pending = taken(OTHER)
        val item = UserData(db).create(ItemData(ItemKind.COURSE, "자료구조", fields = JsonObject(emptyMap())))
        val create = commitOf(item)
        answer(create, MutationOutcome.APPLIED)
        pull(emptyList())
        sync.epochChanged(EPOCH)
        sync.onResults(listOf(MutationResult(commitOf(held), MutationOutcome.RETRY, missingBlobs = listOf(ABC_SHA, NIST_448_SHA))))

        moveToAnotherHub()

        val rows = listOf(commitOf(held), commitOf(pending), create).map { checkNotNull(db.outbox().byMutationId(it)) }
        assertEquals(listOf(TransferState.HELD, TransferState.PENDING, TransferState.PENDING).map { it.column }, rows.map { it.state })
        assertEquals(listOf(true, true, false), rows.map { it.answeredAtMs != null })
    }

    @Test
    fun `a commit a Hub took goes to needs attention when no copy of it is left`() {
        val sent = partlyPurged()
        assertTrue(files.file(NIST_448_SHA).delete())

        lacks(sent.capture.id, ABC_SHA, NIST_448_SHA)

        assertEquals(sent, commit(sent.capture.id))
        assertEquals(TransferState.REJECTED.column, stateOf(sent))
    }

    /** #209: a process that dies there leaves the same, a copy in place with no row written. */
    @Test
    fun `a copy whose rows were never written goes with the next cleanup`() {
        unnamed(ABC)
        assertTrue("the copy is not in place", files.has(ABC_SHA))

        assertEquals("no original the Hub holds went", 0, cleanup.auto())

        assertFalse(files.has(ABC_SHA))
    }

    @Test
    fun `a copy only an attachment names stays`() {
        val id = sealed(ABC)
        db.blobs().remove(ABC_SHA)

        cleanup.auto()

        assertEquals(listOf(ABC_SHA), db.captures().blobsOf(id))
        assertTrue(files.verify(ABC_SHA))
    }

    @Test
    fun `a copy only a blob row names stays`() {
        files.put(listOf({ ABC.byteInputStream() })) { (kept) ->
            db.blobs().addIfAbsent(BlobRow(kept.sha256, kept.size, TransferState.WAITING.column))
        }

        cleanup.auto()

        assertTrue(files.verify(ABC_SHA))
    }

    @Test
    fun `cleanup leaves what is named neither as a copy nor as a part`() {
        val others = listOf("notes.txt", ABC_SHA.uppercase(), "$ABC_SHA.part", ABC_SHA.drop(1), "incoming-1.tmp", "1.part")
        for (name in others) files.file(name).writeText("x")
        assertTrue(files.file(OTHER_SHA).mkdir())

        cleanup.auto()

        assertEquals((others + OTHER_SHA).toSet(), stored())
    }

    @Test
    fun `a copy whose delete failed goes with the next cleanup`() {
        val id = committed(ABC)
        backedUp(id, BACKUP)
        clock.now = BACKUP.plus(Duration.ofDays(7))
        files.failing = ABC_SHA
        assertEquals(1, cleanup.auto())
        assertNull(db.captures().get(id))
        assertNull(db.blobs().get(ABC_SHA))
        assertTrue("the delete did not fail", files.has(ABC_SHA))
        files.failing = null

        assertEquals(0, cleanup.auto())

        assertFalse(files.has(ABC_SHA))
    }

    @Test
    fun `an unnamed copy that cannot be deleted does not keep the others`() {
        unnamed(ABC)
        unnamed(NIST_448)
        files.failing = ABC_SHA

        cleanup.auto()

        assertEquals(setOf(ABC_SHA), stored())
    }

    /** #209: what a process that died while copying left goes; the part of the copy going on is another. */
    @Test
    fun `a part nothing writes goes, and the part being written stays`() {
        val abandoned = "incoming-123.part"
        files.file(abandoned).writeText("ab")
        var during = emptySet<String>()
        val source = object : FilterInputStream(ABC.byteInputStream()) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = super.read(buffer, offset, length).also { read ->
                if (read < 0) {
                    cleanup.auto()
                    during = stored()
                }
            }
        }

        val id = captures.capture(Origin(OriginType.SHARE), listOf(Incoming({ source }, photo)))

        assertFalse("the abandoned part is still there", abandoned in during)
        assertEquals("the part being written", 1, during.size)
        assertEquals(listOf(ABC_SHA), db.captures().blobsOf(id))
        assertEquals(setOf(ABC_SHA), stored())
        assertTrue(files.verify(ABC_SHA))
    }

    /** #209: between cleanup reading which copies rows name and deleting the others, no capture puts its copy in place. */
    @Test
    fun `bytes captured as cleanup deletes an unnamed copy of them keep the new copy`() {
        unnamed(ABC)
        var again: String? = null
        var failure: Throwable? = null
        var writer: Thread? = null
        files.beforeDrop = {
            val capturing = thread {
                try {
                    again = sealed(ABC)
                } catch (thrown: Throwable) {
                    failure = thrown
                }
            }
            writer = capturing
            capturing.join(WINDOW_MS)
            assertEquals("the capture did not wait for cleanup", Thread.State.BLOCKED, capturing.state)
        }

        cleanup.auto()
        val capturing = requireNotNull(writer) { "cleanup deleted no unnamed copy" }
        capturing.join(WRITER_MS)

        assertFalse("the capture did not finish", capturing.isAlive)
        failure?.let { throw it }
        assertEquals(listOf(ABC_SHA), db.captures().blobsOf(again!!))
        assertTrue("the new capture's only copy is gone", files.verify(ABC_SHA))
    }

    /** #209: reading the rows may be what opens the database, and so what finds it corrupt and makes it anew. */
    @Test
    fun `the copies kept as cleanup reads the rows stay`() {
        unnamed(ABC)

        val swept = files.sweep {
            assertEquals(1, files.keepUnnamed())
            emptySet()
        }

        assertEquals(BlobFiles.Swept(left = emptyMap(), listUnread = null), swept)
        assertTrue(files.verify(ABC_SHA))
    }

    /** #209: another thread may be making the database while a put, holding the lock, waits for it to open. */
    @Test
    fun `the copies are listed as kept while a put holds the store`() {
        files.put(listOf({ ABC.byteInputStream() })) {
            val opening = thread { files.keepUnnamed() }
            opening.join(WINDOW_MS)
            assertFalse("listing the copies waits for the put, which may wait for the database", opening.isAlive)
        }
    }

    /** #209: a database made anew twice; what the first list kept is still here, so the second names it too. */
    @Test
    fun `the copies kept once stay when the database is made anew again`() {
        unnamed(ABC)
        assertEquals(1, files.keepUnnamed())
        unnamed(OTHER)
        assertEquals(2, files.keepUnnamed())
        val before = stored()

        assertEquals(BlobFiles.Swept(left = emptyMap(), listUnread = null), files.sweep { emptySet() })

        assertEquals(before, stored())
    }

    @Test
    fun `the part of a copy whose source fails to close goes`() {
        val source = object : FilterInputStream(ABC.byteInputStream()) {
            override fun close(): Unit = throw IOException("the source did not close")
        }
        assertThrows(IOException::class.java) { files.put(listOf({ source })) { } }

        cleanup.auto()

        assertEquals(emptySet<String>(), stored())
    }

    /** #136, #209: a copy that came in before cleanup began is put in place only once cleanup is done. */
    @Test
    fun `a copy already made waits to be put in place until cleanup ends`() {
        unnamed(ABC)
        val copied = CountDownLatch(1)
        val go = CountDownLatch(1)
        // Closed once its bytes are in the part, outside the lock.
        val source = object : FilterInputStream(ABC.byteInputStream()) {
            override fun close() {
                copied.countDown()
                go.await(WRITER_MS, TimeUnit.MILLISECONDS)
                super.close()
            }
        }
        var again: String? = null
        var failure: Throwable? = null
        val capturing = thread {
            try {
                again = captures.capture(Origin(OriginType.SHARE), listOf(Incoming({ source }, photo)))
            } catch (thrown: Throwable) {
                failure = thrown
            }
        }
        assertTrue("the copy was not made", copied.await(WRITER_MS, TimeUnit.MILLISECONDS))
        files.beforeDrop = {
            go.countDown()
            capturing.join(WINDOW_MS)
            assertEquals("the capture did not wait for cleanup", Thread.State.BLOCKED, capturing.state)
        }

        cleanup.auto()
        assertEquals("cleanup deleted no unnamed copy", 0L, go.count)
        capturing.join(WRITER_MS)

        assertFalse("the capture did not finish", capturing.isAlive)
        failure?.let { throw it }
        assertEquals(listOf(ABC_SHA), db.captures().blobsOf(again!!))
        assertTrue("the new capture's only copy is gone", files.verify(ABC_SHA))
    }

    /** #209: no capture writes its rows between cleanup reading which copies rows name and deleting the others. */
    @Test
    fun `a capture waits while cleanup reads which copies rows name`() {
        var again: String? = null
        var failure: Throwable? = null
        lateinit var capturing: Thread

        files.sweep {
            val named = db.blobs().named().toSet()
            capturing = thread {
                try {
                    again = sealed(ABC)
                } catch (thrown: Throwable) {
                    failure = thrown
                }
            }
            capturing.join(WINDOW_MS)
            assertTrue("a capture wrote its rows after cleanup had read them", capturing.isAlive)
            named
        }
        capturing.join(WRITER_MS)

        assertFalse("the capture did not finish", capturing.isAlive)
        failure?.let { throw it }
        assertEquals(listOf(ABC_SHA), db.captures().blobsOf(again!!))
        assertTrue("the new capture's only copy is gone", files.verify(ABC_SHA))
    }

    /** Puts a copy of [content] in place and fails before any row names it. */
    private fun unnamed(content: String) {
        assertThrows(IllegalStateException::class.java) {
            files.put(listOf({ content.byteInputStream() })) { error("the rows were not written") }
        }
    }

    /** The names in the Blob store. */
    private fun stored(): Set<String> = File(folder.root, "blobs").list().orEmpty().toSet()

    /** A sealed capture of one photo per content, its commit applied and pulled. */
    private fun committed(content: String): String {
        val id = sealed(content)
        storeBlob(sha(content))
        settle(id)
        return id
    }

    private fun sealed(vararg contents: String): String {
        val id = captures.open(Origin(OriginType.CAMERA))
        for (content in contents) captures.addFile(id, content.byteInputStream(), photo)
        captures.seal(id)
        return id
    }

    /** A recording of two segments with all a commit may hold; [taken] by the Hub, and pulled, or on its way. */
    private fun recording(taken: Boolean = true): String {
        val segment = photo.copy(role = AttachmentRole.AUDIO_SEGMENT, declaredMime = "audio/mp4")
        val id = captures.capture(
            Origin(OriginType.RECORD),
            listOf(ABC, NIST_448).mapIndexed { seq, content -> Incoming({ content.byteInputStream() }, segment.copy(seq = seq.toLong())) },
            links = listOf(CaptureLink(CaptureLinkType.ABOUT, "item:$ANOTHER_CAPTURE")),
            userNote = "자료구조 3주차",
            timeline = Timeline("boot", listOf(TimelineAnchor(1_772_413_200_123, 7)), null, listOf(TimelineEvent(TimelineEventType.START, 7, 0))),
        )
        storeBlob(ABC_SHA)
        storeBlob(NIST_448_SHA)
        if (taken) settle(id)
        return id
    }

    /** The commit of a recording the Hub took, whose first segment it then purged, pending for a restored Hub. */
    private fun partlyPurged(): CommitCapture = purgedButTheLast(recording())

    private fun partlyPurged(vararg contents: String, role: AttachmentRole = AttachmentRole.PHOTO): CommitCapture =
        purgedButTheLast(taken(*contents, role = role))

    private fun purgedButTheLast(captureId: String): CommitCapture {
        val gone = db.captures().attachments(captureId).dropLast(1).map { it.sha256 }
        for (sha256 in gone) purge(captureId, sha256)
        assertEquals(gone.size, cleanup.auto())
        sync.epochChanged(RESTORED_EPOCH)
        return commit(captureId)
    }

    /** A sealed capture of [contents] the Hub took, and pulled. */
    private fun taken(vararg contents: String, role: AttachmentRole = AttachmentRole.PHOTO): String {
        val id = captures.open(Origin(OriginType.CAMERA))
        for (content in contents) captures.addFile(id, content.byteInputStream(), photo.copy(role = role))
        captures.seal(id)
        for (content in contents) storeBlob(sha(content))
        settle(id)
        return id
    }

    private fun refuse(commit: CommitCapture, reason: RejectReason) {
        assertEquals(commit.mutationId, sync.nextBatch().first().mutationId)
        sync.onResults(listOf(MutationResult(commit.mutationId, MutationOutcome.REJECTED, reason = reason)))
    }

    /** The rows of a Hub that has all the files of the commit [sent], in no backup yet. */
    private fun whole(sent: CommitCapture): List<Change> =
        listOf(row(EntityName.CAPTURE, sent.capture.id)) + sent.capture.attachments.map {
            val row = Attachment(it.id, sent.capture.id, it.blobSha256, it.role, it.seq, cloudPolicy = it.cloudPolicy)
            Change(EntityName.ATTACHMENT, it.id, 1, deleted = false, data = wireJson.encodeToJsonElement(Attachment.serializer(), row).jsonObject)
        }

    /** The Hub answers the commit of [captureId] that it lacks [missing]. */
    private fun lacks(captureId: String, vararg missing: String) {
        assertEquals(commitOf(captureId), sync.nextBatch().first().mutationId)
        sync.onResults(listOf(MutationResult(commitOf(captureId), MutationOutcome.RETRY, missingBlobs = missing.toList())))
    }

    /** The one commit of [captureId]. */
    private fun commit(captureId: String): CommitCapture =
        wireJson.decodeFromString(MutationSerializer, checkNotNull(db.outbox().byMutationId(commitOf(captureId))).body) as CommitCapture

    private fun stateOf(commit: CommitCapture): String? = db.outbox().byMutationId(commit.mutationId)?.state

    /** The commit of [captureId] applied, and the pull that brings the rows the Hub made of it, in no backup yet. */
    private fun settle(captureId: String) {
        answer(commitOf(captureId), MutationOutcome.APPLIED)
        pull(listOf(row(EntityName.CAPTURE, captureId)) + attachmentsOf(captureId).map { row(EntityName.ATTACHMENT, it) })
    }

    /** The Hub purged [sha256], a file of [captureId], and a pull brings that: the Capture keeps its row. */
    private fun purge(captureId: String, sha256: String) = pull(
        db.captures().attachments(captureId).filter { it.sha256 == sha256 }.map { Change(EntityName.ATTACHMENT, it.id, 2, deleted = true) },
    )

    private fun pull(changes: List<Change>) {
        sync.beginPull()
        sync.applyPage(page(changes))
    }

    private fun page(changes: List<Change>, hasMore: Boolean = false) = ChangesPage(HUB_ID, EPOCH, changes, nextSince = 1, hasMore = hasMore)

    private fun row(entity: EntityName, id: String) = Change(entity, id, 1, deleted = false, data = JsonObject(emptyMap()))

    private fun moveToAnotherHub() {
        sync.changeHub()
        sync.knowHub(OTHER_HUB_ID, EPOCH)
    }

    /** The Hub's feed row of each attachment of [captureId], put in a backup at [at]. */
    private fun backedUp(captureId: String, at: Instant) {
        for (attachment in attachmentsOf(captureId)) {
            db.cache().put(CachedRow("attachment", attachment, 1, """{"id":"$attachment","backed_up_at":"$at"}"""))
        }
    }

    private fun attachmentsOf(captureId: String): List<String> = db.captures().attachments(captureId).map { it.id }

    private fun commitOf(captureId: String): String =
        db.outbox().inStates(TransferState.entries.map { it.column }).single { it.entityId == captureId }.mutationId

    private fun storeBlob(sha256: String) {
        sync.onUpload(sha256, BlobEvent.SESSION_OPENED)
        sync.onUpload(sha256, BlobEvent.HUB_HAS_BLOB)
    }

    private fun answer(mutationId: String, outcome: MutationOutcome) {
        assertTrue(mutationId in sync.nextBatch().map { it.mutationId })
        val reason = if (outcome == MutationOutcome.REJECTED) RejectReason.SCHEMA else null
        sync.onResults(listOf(MutationResult(mutationId, outcome, reason = reason)))
    }

    private fun views(): List<CaptureOutbox.CaptureView> = runBlocking { captures.observe().first() }

    private fun sha(content: String): String = when (content) {
        ABC -> ABC_SHA
        NIST_448 -> NIST_448_SHA
        EMPTY -> EMPTY_SHA
        OTHER -> OTHER_SHA
        else -> error("no sha for $content")
    }

    /**
     * The Blob store, running [beforeDrop] once as the next file is about to be deleted, and failing to delete the file
     * [failing].
     */
    private class DropSeam(dir: File) : BlobFiles(dir) {
        var beforeDrop: (() -> Unit)? = null
        var failing: String? = null

        override fun drop(name: String) {
            beforeDrop?.also { beforeDrop = null }?.invoke()
            if (name == failing) throw IOException("the file $name is held")
            super.drop(name)
        }
    }

    private companion object {
        const val HUB_ID = "8a1d6f0e-3c2b-4e5f-9a7b-1c2d3e4f5a6b"
        const val ANOTHER_CAPTURE = "0b0e0c1e-0000-4000-8000-000000000001"
        const val OTHER_HUB_ID = "9f8e7d6c-5b4a-4392-8170-6f5e4d3c2b1a"
        const val EPOCH = "0d9c8b7a-6f5e-4d3c-8b2a-1f0e9d8c7b6a"
        const val RESTORED_EPOCH = "1e2d3c4b-5a69-4788-9a0b-c1d2e3f4a5b6"
        val BACKUP: Instant = Instant.parse("2026-03-02T01:00:00.123Z")
        const val WINDOW_MS = 2_000L
        const val WRITER_MS = 30_000L
        const val ABC = "abc"
        const val ABC_SHA = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        const val NIST_448 = "abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq"
        const val NIST_448_SHA = "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1"
        const val EMPTY = ""
        const val EMPTY_SHA = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        const val OTHER = "abcd"
        const val OTHER_SHA = "88d4266fd4e6338d13b845fcf289579d209c897823b9217da3e161936f031589"
        const val REFUSED = "a"
        const val REFUSED_SHA = "ca978112ca1bbdcafac231b39a23dc4da786eff8147c4e72b9807785afee48bb"
        const val OPEN = "b"
        const val OPEN_SHA = "3e23e8160039594a33894f6564e1b1348bbd7a0088d42c4acb73eeaed59c009d"
    }
}
