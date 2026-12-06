package campuslife.android.ui

import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.campus.Campus
import campuslife.android.capture.Photos
import campuslife.android.capture.Shares
import campuslife.android.data.BlobEvent
import campuslife.android.data.BlobFiles
import campuslife.android.data.HubCopies
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.CaptureOutbox
import campuslife.android.data.SyncStore
import campuslife.android.data.UserData
import campuslife.android.record.RecordingClock
import campuslife.android.record.Recordings
import campuslife.android.record.SegmentRecorder
import campuslife.wire.CommitCapture
import campuslife.wire.MutationSerializer
import campuslife.wire.Origin
import campuslife.wire.OriginType
import campuslife.wire.wireJson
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
    private lateinit var sync: SyncStore
    private lateinit var model: CaptureModel

    @Before
    fun open() {
        store = ModelStore(Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).allowMainThreadQueries().build())
        val files = BlobFiles(folder.newFolder("blobs"))
        val captures = CaptureOutbox(db, files, Clock.systemUTC())
        sync = SyncStore(db, files, Clock.systemUTC(), HubCopies(folder.newFolder(), Clock.systemUTC()))
        val campus = Campus(UserData(db))
        val recordings = Recordings(folder.newFolder("recordings"), campus, captures, { NoRecorder }, StillClock)
        model = CaptureModel(
            Photos(captures, recordings, StillClock),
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

        assertEquals(true, model.lastKept.value)
        val commit = commits().single().capture
        assertEquals(Origin(OriginType.IMPORT), commit.origin)
        assertEquals(2, commit.attachments.size)
    }

    private fun commits(): List<CommitCapture> {
        for (upload in sync.uploads()) sync.onUpload(upload.sha256, BlobEvent.HUB_HAS_BLOB)
        return sync.nextBatch().map { wireJson.decodeFromString(MutationSerializer, it.body) }.filterIsInstance<CommitCapture>()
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
