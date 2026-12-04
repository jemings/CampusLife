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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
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

    /** Stopped before the store closes, so no collector of it runs a query on a closed store into a later test. */
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private lateinit var db: CampusLifeDatabase
    private lateinit var sync: SyncStore
    private lateinit var model: CaptureModel

    @Before
    fun open() {
        db = Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).allowMainThreadQueries().build()
        val files = BlobFiles(folder.newFolder("blobs"))
        val captures = CaptureOutbox(db, files, Clock.systemUTC())
        sync = SyncStore(db, files, Clock.systemUTC())
        val campus = Campus(UserData(db))
        val recordings = Recordings(folder.newFolder("recordings"), campus, captures, { NoRecorder }, StillClock)
        model = CaptureModel(
            Photos(captures, recordings, campus, StillClock),
            Shares(captures),
            captures.observeRecent(),
            recordings.state,
            context.contentResolver,
            scope,
        )
    }

    @After
    fun close() {
        scope.cancel()
        db.close()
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
