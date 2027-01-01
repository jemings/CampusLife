package campuslife.android.ui

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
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
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.R
import campuslife.android.campus.Campus
import campuslife.android.capture.Photos
import campuslife.android.capture.Shares
import campuslife.android.data.BlobFiles
import campuslife.android.data.CachedRow
import campuslife.android.data.Captures
import campuslife.android.data.Lectures
import campuslife.android.data.MaterialFiles.Opened
import campuslife.android.data.MaterialShelf
import campuslife.android.data.UserData
import campuslife.android.data.memoryDatabase
import campuslife.android.data.ownerOf
import campuslife.android.lectures.LecturePhoto
import campuslife.android.lectures.LectureRecording
import campuslife.android.lectures.Stock
import campuslife.android.lectures.Thing
import campuslife.android.record.RecordingClock
import campuslife.android.record.Recordings
import campuslife.android.record.SegmentRecorder
import campuslife.wire.Attachment
import campuslife.wire.AttachmentRole
import campuslife.wire.Capture
import campuslife.wire.CloudPolicy
import campuslife.wire.Material
import campuslife.wire.Origin
import campuslife.wire.OriginType
import campuslife.wire.Recording
import java.io.File
import java.io.IOException
import java.time.Clock
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The capture screen shows each Capture's transfer state, the ACK and a previous Hub's answer too (decision Q1). */
@RunWith(AndroidJUnit4::class)
class CaptureScreenTest {
    @get:Rule
    val compose = createComposeRule()

    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** Until #312 no screen promises a backup, and the row says where the only copy is. */
    @Test
    fun `each capture shows where it came from, and that it is on this phone alone or not finished`() {
        val at = Instant.parse("2026-03-02T01:00:00Z")
        val entries = listOf(
            Captures.Listed("1", Origin(OriginType.RECORD), at, open = false),
            Captures.Listed("2", Origin(OriginType.CAMERA), at, open = false),
            Captures.Listed("3", Origin(OriginType.SHARE, app = "com.example.notes"), at, open = false),
            Captures.Listed("4", Origin(OriginType.IMPORT), at, open = false),
            Captures.Listed("5", Origin(OriginType.MANUAL), at, open = false),
            Captures.Listed("6", Origin(OriginType.RECORD), at, open = true),
        )

        compose.setContent { CaptureList(entries) }

        compose.onAllNodesWithText("이 휴대폰에만 있음").assertCountEquals(5)
        compose.onNodeWithText(context.getString(R.string.capture_open)).assertIsDisplayed()
        for (kind in listOf(R.string.capture_kind_camera, R.string.capture_kind_share, R.string.capture_kind_import, R.string.capture_kind_other)) {
            compose.onNodeWithText(context.getString(kind)).assertIsDisplayed()
        }
        compose.onAllNodesWithText(context.getString(R.string.capture_kind_record)).assertCountEquals(2)
    }

    /** Whatever was taken in opens from where it is listed; the photos of a recording are many, and are not on its row. */
    @Test
    fun `each recent capture opens what it holds`() {
        val at = Instant.parse("2026-03-02T01:00:00Z")
        val sound = Thing.Sound(LectureRecording("record", at, Recording(null, mapOf(0L to "21".repeat(32)))))
        val photo = Thing.Photo(LecturePhoto("in the recording", at, "22".repeat(32), "record"))
        val alone = Thing.Photo(LecturePhoto("alone", at, "23".repeat(32), "photo"))
        val note = Thing.Words(Capture(id = "note", deviceId = "d", createdAt = at, origin = Origin(OriginType.MANUAL), userNote = "내일 휴강"))
        val stock = Stock(listOf(sound, photo, alone, note), captures = setOf("record", "photo", "note"))
        val opened = mutableListOf<Thing>()
        val types = mapOf("record" to OriginType.RECORD, "photo" to OriginType.CAMERA, "note" to OriginType.MANUAL)
        compose.setContent { CaptureList(types.map { (id, type) -> Captures.Listed(id, Origin(type), at, open = false) }, stock::leftOf, opened::add) }

        for (button in listOf("2026-03-02 10:00 녹음 듣기", "2026-03-02 10:00 사진 열기", "2026-03-02 10:00 글 열기")) {
            compose.onNodeWithContentDescription(button).performClick()
        }

        assertEquals(listOf(sound, alone), opened)
        compose.onNodeWithText("내일 휴강").assertIsDisplayed()
    }

    /** The list of the Captures comes from other rows than what they hold, and may be the newer of the two. */
    @Test
    fun `a capture that what was taken in is not read of yet is not said to be deleted, and a recording with photos alone has no sound`() {
        val at = Instant.parse("2026-03-02T01:00:00Z")
        val photo = Thing.Photo(LecturePhoto("in the recording", at, "22".repeat(32), "silent"))
        val stock = Stock(listOf(photo), captures = setOf("silent", "emptied"))
        val shown = mutableStateOf("new")
        compose.setContent { CaptureList(listOf(Captures.Listed(shown.value, Origin(OriginType.RECORD), at, open = false)), stock::leftOf) }

        for ((id, says) in mapOf("new" to R.string.capture_only_here, "silent" to R.string.capture_no_sound, "emptied" to R.string.capture_deleted)) {
            shown.value = id
            compose.waitForIdle()
            for (label in listOf(R.string.capture_only_here, R.string.capture_no_sound, R.string.capture_deleted)) {
                compose.onAllNodesWithText(context.getString(label)).assertCountEquals(if (label == says) 1 else 0)
            }
        }
    }

    /** As several files shared at once are; two photos of one minute are called the same but for their number. */
    @Test
    fun `of one capture with several files each button says which it opens`() {
        val at = Instant.parse("2026-03-02T01:00:00Z")
        val things = listOf(
            shared("a1", "1주차.pdf", Material.PDF),
            shared("a2", "발표.pptx", "application/zip"),
            shared("a3", "발표.pptx", "application/zip"),
            Thing.Photo(LecturePhoto("p1", at, "b1".repeat(32), "several")),
            Thing.Photo(LecturePhoto("p2", at, "b2".repeat(32), "several")),
        )
        val opened = mutableListOf<Thing>()
        compose.setContent { CaptureList(listOf(Captures.Listed("several", Origin(OriginType.SHARE), at, open = false)), { things }, opened::add) }

        for (name in listOf("1주차.pdf", "발표.pptx (1)", "발표.pptx (2)", "2026-03-02 10:00 사진 (1)", "2026-03-02 10:00 사진 (2)")) compose.onNodeWithText(name).assertIsDisplayed()
        for (at in 1..2) compose.onNodeWithContentDescription("발표.pptx ($at) 다른 앱으로 열기").assertIsDisplayed()
        for (button in listOf("1주차.pdf 열기", "2026-03-02 10:00 사진 (2) 열기", "2026-03-02 10:00 사진 (1) 열기")) {
            compose.onNodeWithContentDescription(button).performClick()
        }
        assertEquals(listOf(things[0], things[4], things[3]), opened)

        // The number is this list's: the app that takes the file tells by the ending what it is.
        for (at in 1..2) {
            compose.onNodeWithContentDescription("발표.pptx ($at) 다른 앱으로 열기").performClick()
            val sent = shadowOf(context as Application).nextStartedActivity!!.let { it.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java) ?: it }
            assertEquals(listOf("a${at + 1}".repeat(32), "발표.pptx"), sent.data!!.pathSegments.let { listOf(it.first(), it.last()) })
        }
    }

    @Test
    fun `no two things of one capture are called the same, whatever their files are`() {
        fun titles(vararg names: String): List<String> {
            var titles = emptyMap<String, String>()
            val things = names.mapIndexed { at, name -> shared("f$at", name, "application/zip") }
            compose.runOnIdle { shown.value = { titles = titlesOf(things) } }
            compose.waitForIdle()
            return things.map { titles.getValue(it.id) }
        }
        compose.setContent { shown.value() }

        assertEquals(listOf("안.pdf (2)", "안.pdf (3)", "안.pdf (1)"), titles("안.pdf", "안.pdf", "안.pdf (1)"))
        assertEquals(listOf("안.pdf (1)", "안.pdf (3)", "안.pdf (2)"), titles("안.pdf", "안.pdf", "안.pdf (2)"))
        for (names in listOf(
            arrayOf("안", "안", "안 (1)", "안 (1)"),
            arrayOf("안 (1)", "안 (1)", "안", "안", "안 (1) (1)"),
            arrayOf("안 (2)", "안", "안 (2)", "안", "안"),
        )) assertEquals(names.size, titles(*names).toSet().size)
    }

    private val shown = mutableStateOf<@Composable () -> Unit>({})

    private fun shared(id: String, name: String, type: String) = Thing.File(
        MaterialShelf.Entry(
            Attachment(
                id = id, captureId = "several", blobSha256 = id.repeat(32), role = AttachmentRole.FILE, cloudPolicy = CloudPolicy.LOCAL_ONLY,
                originalFilename = name, detectedMime = type,
            ),
            Instant.parse("2026-03-02T01:00:00Z"),
            if (type == Material.PDF) Material.Original("several") else Material.Unsupported,
        ),
    )

    @Test
    fun `the capture tab lists what the store holds, through the model the app makes`() {
        ModelStore(memoryDatabase()).use { store ->
            val db = store.db
            val files = BlobFiles(folder.newFolder("blobs"))
            val captures = Captures(ownerOf(db, files), files, Clock.systemUTC())
            val campus = Campus(UserData(db))
            val recordings = Recordings(folder.newFolder("recordings"), campus, captures, { NoRecorder }, StillClock)
            val model = CaptureModel(
                Photos(captures, recordings, StillClock, folder.newFolder("photos")),
                Shares(captures),
                captures.observeRecent(),
                recordings.state,
                context.contentResolver,
                store.scope(),
            )
            val materials = stockModel(store, Lectures(db, UserData(db)).observeStock(), emptyFlow())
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

            compose.setContent { CaptureScreen(ONE_PANE, model, materials, NO_COURSES) }

            compose.waitUntil(5_000) {
                compose.onAllNodesWithText(context.getString(R.string.capture_kind_import)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(context.getString(R.string.capture_only_here)).assertIsDisplayed()
            compose.waitUntil(5_000) { compose.onAllNodesWithText("1주차 강의.pdf").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(context.getString(R.string.materials_title)).assertIsDisplayed()
        }
    }

    /** What was taken in is read from more rows, and is the older one for a while. */
    @Test
    fun `a photo just taken is not said to be deleted while what was taken in is not read anew`() {
        withScreen(emptyFlow(), shelf = flowOf(emptyList())) { capture, _ ->
            capture.keepPhoto(capture.shutter().also { it.file.writeText("칠판") })

            compose.waitUntil(5_000) { compose.onAllNodesWithText(context.getString(R.string.capture_kind_camera)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(context.getString(R.string.capture_only_here)).assertIsDisplayed()
            compose.onNodeWithText(context.getString(R.string.capture_deleted)).assertDoesNotExist()
        }
    }

    @Test
    fun `a photo asked for while a material is open shows the camera, and closing it shows the material at its page`() {
        withScreen(flowOf(Opened.Ready(folder.newFile("slides.pdf")))) { capture, materials ->
            materials.evidence.view(MATERIAL)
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
            materials.evidence.view(MATERIAL)

            compose.runOnIdle { capture.openCamera() }
            compose.onNodeWithText("fake camera").performClick()

            assertEquals(MaterialsModel.Step.Fetching(Opened.Progress(1, 10)), materials.evidence.material.value?.step)
            assertFalse(stopped.isCompleted)
        }
    }

    /** The capture tab over [opened], with a viewer and a camera that only say what they show. */
    @Test
    fun `a camera refused while a material is open says the camera is needed`() {
        withScreen(flowOf(Opened.Ready(folder.newFile("slides.pdf"))), granted = false, registry = Answering(granted = false)) { capture, materials ->
            materials.evidence.view(MATERIAL)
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
            materials.evidence.view(MATERIAL)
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

    @Test
    @Config(qualifiers = WIDE)
    fun `two panes show the lists and beside them the material opened, and until one is say so`() {
        withScreen(flowOf(Opened.Ready(folder.newFile("slides.pdf"))), layout = { TWO_PANES }, shelf = flowOf(SHELF)) { _, _ ->
            compose.onNodeWithText(context.getString(R.string.capture_none_open)).assertIsDisplayed()
            assertFalse(back!!.hasEnabledCallbacks())

            open(name(1))

            compose.onNodeWithText(context.getString(R.string.capture_none_open)).assertDoesNotExist()
            compose.onNodeWithText("viewer at 0").assertIsDisplayed()
            compose.onNodeWithText(context.getString(R.string.capture_photo)).assertIsDisplayed()
            compose.onNode(isSelected() and hasAnyDescendant(hasText(name(1)))).assertExists()
            assertEquals(name(1), compose.onNodeWithTag(DETAIL_PANE).fetchSemanticsNode().config.getOrNull(SemanticsProperties.PaneTitle))

            open(name(0))
            compose.onNode(isSelected() and hasAnyDescendant(hasText(name(0)))).assertExists()

            compose.runOnIdle { back!!.onBackPressed() }
            compose.onNodeWithText(context.getString(R.string.capture_none_open)).assertIsDisplayed()
            assertFalse(back!!.hasEnabledCallbacks())
        }
    }

    @Test
    @Config(qualifiers = WIDE)
    fun `the page a material is at stays as the window becomes two panes and one again`() {
        var layout by mutableStateOf(ONE_PANE)
        withScreen(flowOf(Opened.Ready(folder.newFile("slides.pdf"))), layout = { layout }) { _, materials ->
            materials.evidence.view(MATERIAL)
            compose.onNodeWithText("next page").performClick()

            for (next in listOf(TWO_PANES, ONE_PANE)) {
                compose.runOnIdle { layout = next }
                compose.onNodeWithText("viewer at 1").assertIsDisplayed()
                compose.onAllNodesWithText(context.getString(R.string.capture_photo)).assertCountEquals(if (next == TWO_PANES) 1 else 0)
            }
        }
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun `the list is where it was left as a material over it closes`() {
        withScreen(flowOf(Opened.Ready(folder.newFile("slides.pdf"))), shelf = flowOf(SHELF)) { _, _ ->
            compose.onNode(hasScrollToIndexAction() and hasAnyDescendant(hasText(name(0)))).performScrollToIndex(SHELF.lastIndex)
            open(name(SHELF.lastIndex))
            compose.onNodeWithText("viewer at 0").assertIsDisplayed()

            compose.onNodeWithText(context.getString(R.string.materials_close)).performClick()

            compose.onNodeWithText(name(SHELF.lastIndex)).assertIsDisplayed()
        }
    }

    /** Too low for both lists, the pane itself is scrolled to them. */
    @Test
    @Config(qualifiers = "w640dp-h360dp-land")
    fun `a low pane is where it was left as a material over it closes`() {
        withScreen(flowOf(Opened.Ready(folder.newFile("slides.pdf"))), shelf = flowOf(SHELF)) { _, _ ->
            val pane = hasScrollAction() and hasAnyDescendant(hasText(context.getString(R.string.capture_photo)))
            compose.onNode(pane).performSemanticsAction(SemanticsActions.ScrollBy) { by -> by(0f, 10_000f) }
            val row = compose.onNodeWithContentDescription(context.getString(R.string.materials_open_named, name(0)))
            row.assertIsDisplayed()
            open(name(0))
            compose.onNodeWithText("viewer at 0").assertIsDisplayed()

            compose.onNodeWithText(context.getString(R.string.materials_close)).performClick()

            row.assertIsDisplayed()
        }
    }

    /** The document chosen for it would be dropped, and nothing would say it was not saved. */
    @Test
    @Config(qualifiers = WIDE)
    fun `while an original is saved no other material opens over it`() {
        val asked = Answering(granted = null)
        withScreen(flowOf(Opened.Ready(folder.newFile("slides.pdf"))), registry = asked, layout = { TWO_PANES }, shelf = flowOf(SHELF)) { _, materials ->
            compose.onNodeWithContentDescription(context.getString(R.string.materials_save_named, name(0))).performClick()
            compose.waitForIdle()
            assertEquals(MaterialsModel.Step.Choosing, materials.evidence.material.value?.step)

            compose.onNodeWithContentDescription(context.getString(R.string.materials_open_named, name(1))).assertIsNotEnabled()
            compose.onNodeWithContentDescription(context.getString(R.string.materials_save_named, name(1))).assertIsNotEnabled()
            compose.runOnIdle { materials.evidence.view(SHELF[1]) }

            assertEquals(MaterialsModel.Step.Choosing, materials.evidence.material.value?.step)
        }
    }

    @Test
    fun `a material deleted while it is open says so, and its page stays`() {
        val shelf = MutableStateFlow(SHELF)
        withScreen(flowOf(Opened.Ready(folder.newFile("slides.pdf"))), shelf = shelf) { _, _ ->
            open(name(0))
            compose.onNodeWithText("next page").performClick()
            compose.onNodeWithText(context.getString(R.string.materials_removed)).assertDoesNotExist()

            compose.runOnIdle { shelf.value = SHELF.drop(1) }

            compose.onNodeWithText(context.getString(R.string.materials_removed)).assertIsDisplayed()
            compose.onNodeWithText("viewer at 1").assertIsDisplayed()
        }
    }

    @Test
    @Config(qualifiers = WIDE)
    fun `a camera refused in two panes is told once, over the lists`() {
        withScreen(
            flowOf(Opened.Ready(folder.newFile("slides.pdf"))),
            granted = false,
            registry = Answering(granted = false),
            layout = { TWO_PANES },
        ) { capture, materials ->
            materials.evidence.view(MATERIAL)
            compose.runOnIdle { capture.openCamera() }

            compose.onNode(hasText(context.getString(R.string.capture_camera_needed)) and hasAnyAncestor(hasTestTag(LIST_PANE))).assertIsDisplayed()
            compose.onNodeWithText("viewer at 0").assertIsDisplayed()
        }
    }

    @Test
    @Config(qualifiers = "w832dp-h2400dp")
    fun `touch areas stay apart, with a material open beside the lists`() {
        withScreen(flowOf(Opened.Ready(folder.newFile("slides.pdf"))), layout = { TWO_PANES }, shelf = flowOf(SHELF.take(3))) { _, _ ->
            open(name(0))
            compose.assertTouchAreasApart()
        }
    }

    private fun open(name: String) {
        compose.onNodeWithContentDescription(context.getString(R.string.materials_open_named, name)).performClick()
        compose.waitForIdle()
    }

    private fun name(at: Int): String = SHELF[at].attachment.originalFilename!!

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

    /** "자료" over [things], each of which opens as [opened]. */
    private fun stockModel(store: ModelStore, things: Flow<Stock>, opened: Flow<Opened>): StockModel {
        val named = MaterialShelf.Named(null, null)
        val scope = store.scope()
        val opener = MaterialsModel(things.map { it.files }, { _, _ -> opened }, { _, _ -> }, {}, scope, { named }, { flowOf(true) })
        val player = LecturesRig(store.db, folder.root).onePlayer(scope)
        return StockModel(things, Lectures(store.db, UserData(store.db)), { _, _ -> opened }, { named }, opener, player, scope)
    }

    private fun withScreen(
        opened: Flow<Opened>,
        granted: Boolean = true,
        registry: ActivityResultRegistry? = null,
        restoration: StateRestorationTester? = null,
        layout: () -> AppLayout = { ONE_PANE },
        shelf: Flow<List<MaterialShelf.Entry>> = flowOf(listOf(MATERIAL)),
        test: (CaptureModel, StockModel) -> Unit,
    ) {
        if (granted) {
            shadowOf(context as Application).grantPermissions(Manifest.permission.CAMERA)
        } else {
            shadowOf(context as Application).denyPermissions(Manifest.permission.CAMERA)
        }
        ModelStore(memoryDatabase()).use { store ->
            val db = store.db
            val files = BlobFiles(folder.newFolder("blobs"))
            val captures = Captures(ownerOf(db, files), files, Clock.systemUTC())
            val recordings = Recordings(folder.newFolder("recordings"), Campus(UserData(db)), captures, { NoRecorder }, StillClock)
            val capture = CaptureModel(
                Photos(captures, recordings, StillClock, folder.newFolder("photos")),
                Shares(captures),
                captures.observeRecent(),
                recordings.state,
                context.contentResolver,
                store.scope(),
            )
            val materials = stockModel(store, shelf.map { files -> Stock(files.map(Thing::File)) }, opened)
            val content: @Composable () -> Unit = {
                back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
                val screen: @Composable () -> Unit = {
                    CaptureScreen(
                        layout(),
                        capture,
                        materials,
                        NO_COURSES,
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

    /** Each says what became of the photo or the files: whether there is one, and whether the user has anything to do again. */
    @Test
    fun `how a photo or an import ended is said as it is`() {
        withScreen(emptyFlow()) { capture, _ ->
            fun says(words: String) = compose.onNodeWithText(words, substring = true).assertIsDisplayed()

            capture.keepPhoto(capture.shutter().also { it.file.writeText("칠판") })
            says("담았습니다.")

            capture.photoFailed(capture.shutter())
            says("사진을 찍지 못했습니다. 다시 찍어 주세요.")

            // The disk was full, as CameraX says of the file, and left nothing or a part of the picture.
            capture.photoFailed(capture.shutter(), fileFailed = true)
            says("사진을 저장하지 못했습니다. 저장 공간을 확인하고 다시 찍어 주세요.")
            val written = capture.shutter()
            File(written.file.parentFile, "CameraX1.jpg").writeBytes(ONE_PICTURE)
            capture.photoFailed(written, fileFailed = true)
            says("사진을 끝까지 저장하지 못했을 수 있습니다. 남은 것은 지우지 않고 두었다가 나중에 담습니다. 저장 공간을 확인하고 다시 찍어 주세요.")

            // CameraX says that it wrote the photo, and its bytes did not reach the disk.
            capture.keepPhoto(capture.shutter().also { it.file.writeBytes(byteArrayOf()) })
            says("사진을 저장하지 못했습니다. 저장 공간을 확인하고")

            capture.noCamera()
            says("이 기기에서 뒤쪽 카메라를 찾지 못해 사진을 찍을 수 없습니다.")
            compose.onNodeWithText("다시 찍어", substring = true).assertDoesNotExist()

            val gone = Uri.parse("content://campuslife.test/picked/gone")
            shadowOf(context.contentResolver).registerInputStreamSupplier(gone) { throw IOException("unreadable") }
            capture.import(listOf(gone))
            says("가져오지 못했습니다.")

            // A photo that is there and cannot be read now.
            capture.keepPhoto(capture.shutter().also { assertTrue(it.file.mkdirs()) })
            says("사진은 찍었지만 아직 담지 못했습니다.")
        }
    }

    @Test
    fun `a capture made while the list is at its top is in sight at the top`() {
        var entries by mutableStateOf(listed(30))
        compose.setContent { CaptureList(entries, modifier = Modifier.height(100.dp)) }

        compose.runOnIdle { entries = listOf(PHOTO) + entries }

        compose.onNodeWithText(context.getString(R.string.capture_kind_camera)).assertIsDisplayed()
    }

    @Test
    fun `a list scrolled away from its top stays where it is as a capture is made`() {
        var entries by mutableStateOf(listed(30))
        compose.setContent { CaptureList(entries, modifier = Modifier.height(100.dp)) }
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(20)

        compose.runOnIdle { entries = listOf(PHOTO) + entries }

        compose.onNodeWithText(context.getString(R.string.capture_kind_camera)).assertDoesNotExist()
    }

    private fun listed(count: Int): List<Captures.Listed> = List(count) {
        Captures.Listed("$it", Origin(OriginType.MANUAL), Instant.parse("2026-03-02T01:00:00Z"), open = false)
    }

    @Test
    fun `no capture yet says so`() {
        compose.setContent { CaptureList(emptyList()) }

        compose.onNodeWithText(context.getString(R.string.capture_none)).assertIsDisplayed()
    }

    private companion object {
        /** The start, the picture's own segment and the end, and nothing of a picture. */
        val ONE_PICTURE = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xDA.toByte(), 0, 2, 0xFF.toByte(), 0xD9.toByte())
        val NO_COURSES = Campus.Timetable(emptyList(), emptyList())
        val PHOTO = Captures.Listed("photo", Origin(OriginType.CAMERA), Instant.parse("2026-03-02T01:00:00Z"), open = false)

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

        /** A window with room for two panes. */
        const val WIDE = "w832dp-h900dp"

        val SHELF = List(30) { at ->
            val sha256 = "%02x".format(at).repeat(32)
            MATERIAL.copy(
                attachment = MATERIAL.attachment.copy(
                    id = "00000000-0000-4000-8000-0000000001%02x".format(at),
                    blobSha256 = sha256,
                    originalFilename = "%02d주차.pdf".format(at),
                ),
                material = Material.Original(sha256),
            )
        }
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
