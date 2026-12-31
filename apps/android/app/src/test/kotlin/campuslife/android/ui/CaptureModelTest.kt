package campuslife.android.ui

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.campus.Campus
import campuslife.android.capture.Photos
import campuslife.android.capture.Shares
import campuslife.android.data.BlobFiles
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.Captures
import campuslife.android.data.OwnerDevice
import campuslife.android.data.UserData
import campuslife.android.data.commits
import campuslife.android.data.memoryDatabase
import campuslife.android.data.ownerOf
import campuslife.android.record.RecordingClock
import campuslife.android.record.Recordings
import campuslife.android.record.SegmentRecorder
import campuslife.wire.Origin
import campuslife.wire.OriginType
import java.io.File
import java.time.Clock
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/** Decision 14: files the system file picker gives are copied into one Capture of their own origin. */
@RunWith(AndroidJUnit4::class)
class CaptureModelTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    private lateinit var store: ModelStore
    private val db: CampusLifeDatabase get() = store.db
    private lateinit var model: CaptureModel
    private lateinit var owner: OwnerDevice

    @Before
    fun open() {
        store = ModelStore(memoryDatabase())
        val files = BlobFiles(folder.newFolder("blobs"))
        owner = ownerOf(db, files)
        val captures = Captures(owner, files, Clock.systemUTC())
        val campus = Campus(UserData(db))
        val recordings = Recordings(folder.newFolder("recordings"), campus, captures, { NoRecorder }, StillClock)
        model = CaptureModel(
            Photos(captures, recordings, StillClock, folder.newFolder("photos")),
            Shares(captures),
            captures.observeRecent(),
            recordings.state,
            context.contentResolver,
            store.scope(),
        )
    }

    @After
    fun close() {
        store.close()
    }

    @Test
    fun `files picked together are one imported capture`() {
        val uris = listOf("content://campuslife.test/picked/1" to "abc", "content://campuslife.test/picked/2" to "de").map { (uri, content) ->
            Uri.parse(uri).also { shadowOf(context.contentResolver).registerInputStreamSupplier(it) { content.byteInputStream() } }
        }

        model.import(uris)

        assertEquals(CaptureModel.End.KEPT, model.lastEnd.value)
        val commit = db.commits().single()
        assertEquals(Origin(OriginType.IMPORT), commit.origin)
        assertEquals(2, commit.attachments.size)
    }

    /** The copy of a failed import stays, as every original no purge wrote down; imported again it has its row. */
    @Test
    fun `an import that failed is said not to be there, and importing it again leaves nothing without a name`() {
        val uri = Uri.parse("content://campuslife.test/picked/1").also { shadowOf(context.contentResolver).registerInputStreamSupplier(it) { "abc".byteInputStream() } }
        val disk = db.openHelper.writableDatabase
        disk.execSQL("CREATE TRIGGER disk_full BEFORE INSERT ON mutation_outbox BEGIN SELECT RAISE(ABORT, 'disk full'); END")

        model.import(listOf(uri))
        assertEquals(CaptureModel.End.NOT_IMPORTED, model.lastEnd.value)
        assertEquals(0 to 1, db.commits().size to owner.unnamed().size)

        disk.execSQL("DROP TRIGGER disk_full")
        model.import(listOf(uri))
        assertEquals(CaptureModel.End.KEPT, model.lastEnd.value)
        assertEquals(1 to 0, db.commits().size to owner.unnamed().size)
    }

    private object NoRecorder : SegmentRecorder {
        override fun start(first: File, next: () -> File, listener: SegmentRecorder.Listener) = error("not in this test")

        override fun pause() = Unit

        override fun resume() = Unit

        override fun stop() = Unit
    }

    private object StillClock : RecordingClock {
        override fun monoNs(): Long = 1

        override fun wallMs(): Long = 1

        override fun bootId(): String = "1"
    }
}
