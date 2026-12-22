package campuslife.android.ui

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityOptionsCompat
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.R
import campuslife.android.campus.Campus
import campuslife.android.capture.Photos
import campuslife.android.capture.Shares
import campuslife.android.data.BlobFiles
import campuslife.android.data.CachedRow
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.CaptureOutbox
import campuslife.android.data.CaptureOutbox.CaptureTransfer
import campuslife.android.data.MaterialShelf
import campuslife.android.data.UserData
import campuslife.android.record.RecordingClock
import campuslife.android.record.Recordings
import campuslife.android.record.SegmentRecorder
import campuslife.android.sync.MaterialFiles.Opened
import campuslife.wire.Attachment
import campuslife.wire.AttachmentRole
import campuslife.wire.CloudPolicy
import campuslife.wire.Material
import campuslife.wire.Origin
import campuslife.wire.OriginType
import java.io.File
import java.time.Clock
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onCompletion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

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
            CaptureOutbox.Listed("7", Origin(OriginType.MANUAL), at, transfer = null),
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
                R.string.capture_open,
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
        ModelStore(Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).allowMainThreadQueries().build()).use { store ->
            val db = store.db
            val captures = CaptureOutbox(db, BlobFiles(folder.newFolder("blobs")), Clock.systemUTC())
            val campus = Campus(UserData(db))
            val recordings = Recordings(folder.newFolder("recordings"), campus, captures, { NoRecorder }, StillClock)
            val model = CaptureModel(
                Photos(captures, recordings, StillClock),
                Shares(captures),
                captures.observeRecent(),
                recordings.state,
                context.contentResolver,
                store.scope(),
            )
            val materials = MaterialsModel(MaterialShelf(db).observe(), { _, _ -> emptyFlow() }, { _, _ -> }, {}, store.scope(), MaterialShelf(db)::named)
            captures.capture(Origin(OriginType.IMPORT), emptyList(), url = "https://example.invalid/x")
            db.cache().put(
                CachedRow(
                    "attachment",
                    "00000000-0000-4000-8000-000000000021",
                    1,
                    """{"id": "00000000-0000-4000-8000-000000000021", "capture_id": "00000000-0000-4000-8000-000000000011",
                       "blob_sha256": "${"11".repeat(32)}", "role": "file", "cloud_policy": "local_only",
                       "detected_mime": "application/pdf", "original_filename": "1주차 강의.pdf"}""",
                ),
            )

            compose.setContent { CaptureScreen(model, materials, NO_COURSES, onPair = {}, onSettings = {}) }

            compose.waitUntil(5_000) {
                compose.onAllNodesWithText(context.getString(R.string.capture_kind_import)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(context.getString(R.string.capture_transfer_uploading)).assertIsDisplayed()
            compose.waitUntil(5_000) { compose.onAllNodesWithText("1주차 강의.pdf").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(context.getString(R.string.materials_title)).assertIsDisplayed()
        }
    }

    @Test
    fun `a photo asked for while a material is open shows the camera, and closing it shows the material at its page`() {
        withScreen(flowOf(Opened.Ready(folder.newFile("slides.pdf")))) { capture, materials ->
            materials.view(MATERIAL)
            compose.onNodeWithText("viewer at 0").assertIsDisplayed()
            compose.onNodeWithText("next page").performClick()
            compose.onNodeWithText("viewer at 1").assertIsDisplayed()

            compose.runOnIdle { capture.openCamera() }

            compose.onNodeWithText("fake camera").assertIsDisplayed()
            compose.onNodeWithText("viewer at 1").assertDoesNotExist()

            compose.onNodeWithText("fake camera").performClick()

            compose.onNodeWithText("viewer at 1").assertIsDisplayed()
        }
    }

    @Test
    fun `taking a photo does not stop a material that is still coming`() {
        val stopped = CompletableDeferred<Unit>()
        val coming = flow<Opened> {
            emit(Opened.Progress(1, 10))
            awaitCancellation()
        }.onCompletion { stopped.complete(Unit) }
        withScreen(coming) { capture, materials ->
            materials.view(MATERIAL)

            compose.runOnIdle { capture.openCamera() }
            compose.onNodeWithText("fake camera").performClick()

            assertEquals(MaterialsModel.Step.Fetching(Opened.Progress(1, 10)), materials.session.value?.step)
            assertFalse(stopped.isCompleted)
        }
    }

    /** The capture tab over [opened], with a viewer and a camera that only say what they show. */
    @Test
    fun `a camera refused while a material is open says the camera is needed`() {
        withScreen(flowOf(Opened.Ready(folder.newFile("slides.pdf"))), granted = false, registry = Answering(granted = false)) { capture, materials ->
            materials.view(MATERIAL)
            compose.onNodeWithText("viewer at 0").assertIsDisplayed()

            compose.runOnIdle { capture.openCamera() }

            compose.onNodeWithText(context.getString(R.string.capture_camera_needed)).assertIsDisplayed()
            compose.onNodeWithText("viewer at 0").assertIsDisplayed()
            assertFalse(capture.camera.value)
        }
    }

    @Test
    fun `a camera permission asked once is not asked again when the screen is made again, and a yes then opens the camera`() {
        val asking = Answering(granted = null)
        val restoration = StateRestorationTester(compose)
        withScreen(flowOf(Opened.Ready(folder.newFile("slides.pdf"))), granted = false, registry = asking, restoration = restoration) { capture, _ ->
            compose.runOnIdle { capture.openCamera() }
            compose.waitForIdle()
            assertEquals(1, asking.asked)

            restoration.emulateSavedInstanceStateRestore()
            compose.waitForIdle()
            assertEquals(1, asking.asked)

            compose.runOnIdle { asking.answer(granted = true) }

            compose.onNodeWithText("fake camera").assertIsDisplayed()
        }
    }

    @Test
    fun `Back on the camera closes it and shows the material at its page`() {
        withScreen(flowOf(Opened.Ready(folder.newFile("slides.pdf")))) { capture, materials ->
            materials.view(MATERIAL)
            compose.onNodeWithText("next page").performClick()
            compose.runOnIdle { capture.openCamera() }
            compose.onNodeWithText("fake camera").assertIsDisplayed()

            compose.runOnIdle { back!!.onBackPressed() }

            compose.onNodeWithText("viewer at 1").assertIsDisplayed()
            assertFalse(capture.camera.value)
        }
    }

    @Test
    fun `Back on the camera over the list closes it and shows the list`() {
        withScreen(flowOf(Opened.Ready(folder.newFile("slides.pdf")))) { capture, _ ->
            compose.runOnIdle { capture.openCamera() }
            compose.onNodeWithText("fake camera").assertIsDisplayed()

            compose.runOnIdle { back!!.onBackPressed() }

            compose.onNodeWithText(context.getString(R.string.capture_photo)).assertIsDisplayed()
            assertFalse(capture.camera.value)
        }
    }

    private var back: OnBackPressedDispatcher? = null

    /** The system's permission dialog: answers [granted] at once, or, when null, waits for [answer]. */
    private class Answering(private val granted: Boolean?) : ActivityResultRegistry() {
        var asked = 0
        private var code = -1

        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
            asked++
            code = requestCode
            if (granted != null) answer(granted)
        }

        fun answer(granted: Boolean) {
            dispatchResult(
                code,
                Activity.RESULT_OK,
                Intent()
                    .putExtra(ActivityResultContracts.RequestMultiplePermissions.EXTRA_PERMISSIONS, arrayOf(Manifest.permission.CAMERA))
                    .putExtra(
                        ActivityResultContracts.RequestMultiplePermissions.EXTRA_PERMISSION_GRANT_RESULTS,
                        intArrayOf(if (granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED),
                    ),
            )
        }
    }

    private fun withScreen(
        opened: Flow<Opened>,
        granted: Boolean = true,
        registry: ActivityResultRegistry? = null,
        restoration: StateRestorationTester? = null,
        test: (CaptureModel, MaterialsModel) -> Unit,
    ) {
        if (granted) {
            shadowOf(context as Application).grantPermissions(Manifest.permission.CAMERA)
        } else {
            shadowOf(context as Application).denyPermissions(Manifest.permission.CAMERA)
        }
        ModelStore(Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).allowMainThreadQueries().build()).use { store ->
            val db = store.db
            val captures = CaptureOutbox(db, BlobFiles(folder.newFolder("blobs")), Clock.systemUTC())
            val recordings = Recordings(folder.newFolder("recordings"), Campus(UserData(db)), captures, { NoRecorder }, StillClock)
            val capture = CaptureModel(
                Photos(captures, recordings, StillClock),
                Shares(captures),
                captures.observeRecent(),
                recordings.state,
                context.contentResolver,
                store.scope(),
            )
            val materials = MaterialsModel(flowOf(listOf(MATERIAL)), { _, _ -> opened }, { _, _ -> }, {}, store.scope(), { MaterialShelf.Named(null, null) })
            val content: @Composable () -> Unit = {
                back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
                val screen: @Composable () -> Unit = {
                    CaptureScreen(
                        capture,
                        materials,
                        NO_COURSES,
                        onPair = {},
                        onSettings = {},
                        viewer = { viewing, modifier ->
                            Column(modifier) {
                                Text("viewer at ${viewing.page}")
                                Button(onClick = { viewing.onPage(viewing.page + 1) }) { Text("next page") }
                            }
                        },
                        camera = { modifier, close -> Button(onClick = close, modifier = modifier) { Text("fake camera") } },
                    )
                }
                if (registry == null) {
                    screen()
                } else {
                    val owner = object : ActivityResultRegistryOwner {
                        override val activityResultRegistry: ActivityResultRegistry = registry
                    }
                    CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) { screen() }
                }
            }
            if (restoration == null) compose.setContent(content) else restoration.setContent(content)
            test(capture, materials)
        }
    }

    @Test
    fun `a capture refused while the list is at its top is in sight at the top`() {
        var entries by mutableStateOf(uploading(30))
        compose.setContent { CaptureList(entries, modifier = Modifier.height(100.dp)) }

        compose.runOnIdle { entries = refused(entries, "3") }

        compose.onNodeWithText(context.getString(R.string.capture_transfer_needs_attention)).assertIsDisplayed()
    }

    @Test
    fun `a list scrolled away from its top stays where it is as a capture is refused`() {
        var entries by mutableStateOf(uploading(30))
        compose.setContent { CaptureList(entries, modifier = Modifier.height(100.dp)) }
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(20)

        compose.runOnIdle { entries = refused(entries, "3") }

        compose.onNodeWithText(context.getString(R.string.capture_transfer_needs_attention)).assertDoesNotExist()
    }

    private fun uploading(count: Int): List<CaptureOutbox.Listed> = List(count) {
        CaptureOutbox.Listed("$it", Origin(OriginType.MANUAL), Instant.parse("2026-03-02T01:00:00Z"), CaptureTransfer.UPLOADING)
    }

    /** As the store lists them: the ones that need the user first. */
    private fun refused(entries: List<CaptureOutbox.Listed>, id: String): List<CaptureOutbox.Listed> =
        entries.filter { it.id == id }.map { it.copy(transfer = CaptureTransfer.NEEDS_ATTENTION) } + entries.filterNot { it.id == id }

    @Test
    fun `no capture yet says so`() {
        compose.setContent { CaptureList(emptyList()) }

        compose.onNodeWithText(context.getString(R.string.capture_none)).assertIsDisplayed()
    }

    private companion object {
        val NO_COURSES = Campus.Timetable(emptyList(), emptyList())

        val MATERIAL = MaterialShelf.Entry(
            Attachment(
                id = "00000000-0000-4000-8000-000000000021",
                captureId = "00000000-0000-4000-8000-000000000011",
                blobSha256 = "11".repeat(32),
                role = AttachmentRole.FILE,
                originalFilename = "1주차.pdf",
                detectedMime = Material.PDF,
                cloudPolicy = CloudPolicy.LOCAL_ONLY,
            ),
            null,
            Material.Original("11".repeat(32)),
        )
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
