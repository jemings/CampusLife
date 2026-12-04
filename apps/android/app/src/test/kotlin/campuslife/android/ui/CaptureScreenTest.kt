package campuslife.android.ui

import android.content.Context
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.R
import campuslife.android.campus.Campus
import campuslife.android.capture.Photos
import campuslife.android.capture.Shares
import campuslife.android.data.BlobFiles
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.CaptureOutbox
import campuslife.android.data.CaptureOutbox.CaptureTransfer
import campuslife.android.data.UserData
import campuslife.android.record.RecordingClock
import campuslife.android.record.Recordings
import campuslife.android.record.SegmentRecorder
import campuslife.wire.Origin
import campuslife.wire.OriginType
import java.io.File
import java.time.Clock
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** The capture screen shows each Capture's transfer state, the ACK and a previous Hub's answer too (decision Q1). */
@RunWith(AndroidJUnit4::class)
class CaptureScreenTest {
    @get:Rule
    val compose = createComposeRule()

    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun `each capture shows where it came from and its transfer state, a previous Hub's answer too`() {
        val at = Instant.parse("2026-03-02T01:00:00Z")
        val entries = listOf(
            CaptureOutbox.Listed("1", Origin(OriginType.RECORD), at, CaptureTransfer.PENDING),
            CaptureOutbox.Listed("2", Origin(OriginType.CAMERA), at, CaptureTransfer.UPLOADING),
            CaptureOutbox.Listed("3", Origin(OriginType.SHARE, app = "com.example.notes"), at, CaptureTransfer.RETRY_WAIT),
            CaptureOutbox.Listed("4", Origin(OriginType.IMPORT), at, CaptureTransfer.COMMITTED),
            CaptureOutbox.Listed("5", Origin(OriginType.CAMERA), at, CaptureTransfer.NEEDS_ATTENTION),
            CaptureOutbox.Listed("6", Origin(OriginType.RECORD), at, CaptureTransfer.PREVIOUS_HUB),
        )

        compose.setContent { CaptureList(entries) }

        for (
            state in listOf(
                R.string.capture_transfer_pending,
                R.string.capture_transfer_uploading,
                R.string.capture_transfer_retry_wait,
                R.string.capture_transfer_committed,
                R.string.capture_transfer_needs_attention,
                R.string.capture_transfer_previous_hub,
            )
        ) {
            compose.onNodeWithText(context.getString(state)).assertIsDisplayed()
        }
        compose.onNodeWithText(context.getString(R.string.capture_kind_share)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.capture_kind_import)).assertIsDisplayed()
        compose.onAllNodesWithText(context.getString(R.string.capture_kind_record)).assertCountEquals(2)
        compose.onAllNodesWithText(context.getString(R.string.capture_kind_camera)).assertCountEquals(2)
    }

    @Test
    fun `the capture tab lists what the store holds, through the model the app makes`() {
        val db = Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).allowMainThreadQueries().build()
        // Stopped before the store closes, so no collector of it runs a query on a closed store into a later test.
        val scope = CoroutineScope(Dispatchers.Unconfined)
        try {
            val captures = CaptureOutbox(db, BlobFiles(folder.newFolder("blobs")), Clock.systemUTC())
            val campus = Campus(UserData(db))
            val recordings = Recordings(folder.newFolder("recordings"), campus, captures, { NoRecorder }, StillClock)
            val model = CaptureModel(
                Photos(captures, recordings, StillClock),
                Shares(captures),
                captures.observeRecent(),
                recordings.state,
                context.contentResolver,
                scope,
            )
            captures.capture(Origin(OriginType.IMPORT), emptyList(), url = "https://example.invalid/x")

            compose.setContent { CaptureScreen(model) }

            compose.waitUntil(5_000) {
                compose.onAllNodesWithText(context.getString(R.string.capture_kind_import)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(context.getString(R.string.capture_transfer_uploading)).assertIsDisplayed()
        } finally {
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun `no capture yet says so`() {
        compose.setContent { CaptureList(emptyList()) }

        compose.onNodeWithText(context.getString(R.string.capture_none)).assertIsDisplayed()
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
