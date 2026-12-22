package campuslife.android.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.data.CaptureOutbox.Incoming
import campuslife.android.data.CaptureOutbox.NewFile
import campuslife.wire.AttachmentRole
import campuslife.wire.ChangesPage
import campuslife.wire.CloudPolicy
import campuslife.wire.MutationOutcome
import campuslife.wire.MutationResult
import campuslife.wire.Origin
import campuslife.wire.OriginType
import campuslife.wire.RejectReason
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        settle(commitOf(both))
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
        sync.changeHub()
        sync.knowHub(OTHER_HUB_ID, EPOCH)

        clock.now = BACKUP.plus(Duration.ofDays(3650))

        assertEquals(0, cleanup.auto())
        assertTrue(files.has(ABC_SHA))
    }

    @Test
    fun `a commit the previous Hub answered is not dropped by itself even once a backup of it shows up again`() {
        val id = committed(ABC)
        sync.changeHub()
        sync.knowHub(OTHER_HUB_ID, EPOCH)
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
        settle(bothCommit)
        backedUp(both, BACKUP)
        val waiting = sealed(NIST_448)
        clock.now = BACKUP.plus(Duration.ofDays(7))
        assertEquals(1, cleanup.auto())

        settle(commitOf(waiting))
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
        assertEquals(LocalCleanup.Plan(1, ABC.length.toLong(), 0, 0, setOf(ABC_SHA)), plan)
        // A pass acknowledges another capture while the dialog is up: it is in no backup yet, and the user was not told.
        committed(NIST_448)

        assertEquals(1, cleanup.free(plan))

        assertFalse(files.has(ABC_SHA))
        assertTrue(files.has(NIST_448_SHA))
    }

    @Test
    fun `free up space keeps a copy the user was warned of that no longer qualifies`() {
        val id = sealed(ABC)
        storeBlob(ABC_SHA)
        settle(commitOf(id))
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
        sync.changeHub()
        sync.knowHub(OTHER_HUB_ID, EPOCH)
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
                notBackedUp = 1,
                previousHubOnly = 1,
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
        assertEquals(LocalCleanup.Plan(0, 0, 0, 0, emptySet()), cleanup.plan())
    }

    @Test
    fun `a committed capture of a url alone keeps its commit, as it holds no original`() {
        val id = captures.open(Origin(OriginType.SHARE), url = "https://example.invalid/notice")
        captures.seal(id)
        val commit = commitOf(id)
        settle(commit)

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
        settle(commitOf(id))
        return id
    }

    private fun sealed(vararg contents: String): String {
        val id = captures.open(Origin(OriginType.CAMERA))
        for (content in contents) captures.addFile(id, content.byteInputStream(), photo)
        captures.seal(id)
        return id
    }

    private fun settle(commit: String) {
        answer(commit, MutationOutcome.APPLIED)
        sync.beginPull()
        sync.applyPage(ChangesPage(HUB_ID, EPOCH, emptyList(), nextSince = 1, hasMore = false))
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
        const val OTHER_HUB_ID = "9f8e7d6c-5b4a-4392-8170-6f5e4d3c2b1a"
        const val EPOCH = "0d9c8b7a-6f5e-4d3c-8b2a-1f0e9d8c7b6a"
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
