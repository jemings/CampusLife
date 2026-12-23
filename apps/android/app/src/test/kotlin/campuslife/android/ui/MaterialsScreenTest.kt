package campuslife.android.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityOptionsCompat
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.R
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.CaptureOutbox
import campuslife.android.data.MaterialShelf
import campuslife.android.sync.MaterialFiles.Opened
import campuslife.android.sync.MaterialFiles.Reason
import campuslife.android.ui.MaterialsModel.Purpose
import campuslife.android.ui.MaterialsModel.Session
import campuslife.android.ui.MaterialsModel.Step
import campuslife.android.ui.MaterialsModel.Subject
import campuslife.wire.Attachment
import campuslife.wire.AttachmentRole
import campuslife.wire.CloudPolicy
import campuslife.wire.Material
import campuslife.wire.Origin
import campuslife.wire.OriginType
import java.io.File
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** The node's touch area is at least [least] tall, the 48dp a button needs (#64), whatever its drawn size. */
private fun SemanticsNodeInteraction.assertTouchHeightIsAtLeast(least: Dp): SemanticsNodeInteraction {
    val node = fetchSemanticsNode()
    val height = with(node.layoutInfo.density) { node.touchBoundsInRoot.height.toDp() }
    assertTrue("a touch area $height tall, under $least", height >= least)
    return this
}

/** What "Hub의 자료" shows (#76 PR2): each Material, each step of an open, what each reason asks the user to do. */
@RunWith(AndroidJUnit4::class)
class MaterialsScreenTest {
    @get:Rule
    val compose = createComposeRule()

    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val calls = mutableListOf<String>()
    private val stores = mutableListOf<ModelStore>()

    private val actions = object : MaterialActions {
        override fun view(entry: MaterialShelf.Entry) {
            calls += "view ${entry.attachment.id}"
        }

        override fun export(subject: Subject) {
            calls += "export ${subject.key}"
        }

        override fun chosen(subject: String, to: Uri?) {
            calls += "chosen $subject $to"
        }

        override fun fetchLarge() {
            calls += "fetchLarge"
        }

        override fun retry() {
            calls += "retry"
        }

        override fun close() {
            calls += "close"
        }

        override fun lost() {
            calls += "lost"
        }

        override fun turned(attempt: Int, page: Int) {
            calls += "turned $attempt $page"
        }

        override fun showInk(shown: Boolean) {
            calls += "showInk $shown"
        }

        override fun fetchInk(page: Int) {
            calls += "fetchInk $page"
        }

        override fun inkLost(overlay: File) {
            calls += "inkLost ${overlay.name}"
        }
    }

    @After
    fun closeStores() = stores.forEach { it.close() }

    private fun text(id: Int, vararg args: Any): String = context.getString(id, *args)

    private fun session(step: Step, entry: MaterialShelf.Entry = original, purpose: Purpose = Purpose.View, page: Int = 0) =
        Session(Subject.Shelved(entry), purpose, step, page)

    private fun show(session: Session) = compose.setContent {
        MaterialSessionView(session, actions, onPair = { calls += "pair" }, onSettings = { calls += "settings" }, viewer = fakeViewer)
    }

    private val fakeViewer: MaterialViewer = { viewing, modifier ->
        Column(modifier) {
            Button(onClick = viewing.onLost) { Text("viewer ${viewing.file.name} at ${viewing.page}") }
            Button(onClick = { viewing.onPage(viewing.page + 1) }) { Text("next page") }
            Button(onClick = viewing.onSave) { Text("save from the viewer") }
        }
    }

    @Test
    fun `the viewer is given the handwriting of the open, and what it tells of it goes to the model`() {
        val ink = Ink(mapOf(2 to Ink.Page(emptyList(), conflict = false)))
        var given: InkView? = null
        val shown = session(Step.Showing(File("copy.pdf"), 1), page = 5).copy(ink = ink)
        compose.setContent {
            MaterialSessionView(shown, actions, onPair = {}, onSettings = {}, viewer = { viewing, _ -> given = viewing.ink })
        }

        val view = compose.runOnIdle { given!! }
        view.onShow(false)
        view.onFetch(2)
        view.onLost(File("overlay"))

        assertEquals(ink, view.ink)
        assertEquals(5, view.at)
        assertEquals(listOf("showInk false", "fetchInk 2", "inkLost overlay"), calls)
    }

    private fun list(vararg entries: MaterialShelf.Entry) = compose.setContent {
        MaterialList(entries.toList(), actions::view, { calls += "export ${it.attachment.id}" })
    }

    @Test
    fun `a cited Blob saves as the type the cache knows it as, and as bytes under its own name when it knows none`() {
        val unnamed = "이름 없는 파일"
        val blob = "31".repeat(32)

        assertEquals(SaveAs.Request("과제.pdf", Material.PDF), saveRequestOf(Subject.Cited(blob, "과제.doc", Material.PDF), unnamed))
        assertEquals(SaveAs.Request("공지.html", "text/html"), saveRequestOf(Subject.Cited(blob, "공지.html", "text/html"), unnamed))
        assertEquals(SaveAs.Request("과제.doc", "application/octet-stream"), saveRequestOf(Subject.Cited(blob, "과제.doc"), unnamed))
        assertEquals(SaveAs.Request(unnamed, "application/octet-stream"), saveRequestOf(Subject.Cited(blob, null), unnamed))
    }

    @Test
    fun `each Material shows what can be done with it`() {
        list(original, noRendition, unsupported, identifying)

        compose.onNodeWithText("1주차.pdf").assertIsDisplayed()
        compose.onNodeWithText(text(R.string.materials_no_rendition)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.materials_unsupported)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.materials_identifying)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.materials_unnamed)).assertIsDisplayed()

        compose.onNodeWithText(text(R.string.materials_open)).assertTouchHeightIsAtLeast(48.dp).performClick()
        assertEquals(listOf("view ${original.attachment.id}"), calls)
    }

    @Test
    fun `an original with no rendition, or of a type nothing opens, can be saved`() {
        list(noRendition, unsupported)

        compose.onNodeWithText(text(R.string.materials_open)).assertDoesNotExist()
        compose.onNodeWithContentDescription(text(R.string.materials_save_named, "과제.doc")).assertTouchHeightIsAtLeast(48.dp).performClick()
        compose.onNodeWithContentDescription(text(R.string.materials_save_named, "메모.txt")).assertTouchHeightIsAtLeast(48.dp).performClick()

        assertEquals(listOf("export ${noRendition.attachment.id}", "export ${unsupported.attachment.id}"), calls)
    }

    @Test
    fun `an original of a type nothing opens can be saved`() {
        list(unsupported)

        compose.onNodeWithText(text(R.string.materials_open)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.materials_save)).assertTouchHeightIsAtLeast(48.dp).performClick()

        assertEquals(listOf("export ${unsupported.attachment.id}"), calls)
    }

    @Test
    fun `an original the Hub has not identified can be saved`() {
        list(identifying)

        compose.onNodeWithText(text(R.string.materials_identifying)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.materials_save)).assertTouchHeightIsAtLeast(48.dp).performClick()

        assertEquals(listOf("export ${identifying.attachment.id}"), calls)
    }

    @Test
    fun `a material that opens can also be saved, as its original`() {
        list(original)

        compose.onNodeWithContentDescription(text(R.string.materials_save_named, "1주차.pdf")).assertTouchHeightIsAtLeast(48.dp).performClick()

        assertEquals(listOf("export ${original.attachment.id}"), calls)
    }

    @Test
    fun `each button names its file`() {
        list(original, unsupported)

        compose.onNodeWithContentDescription(text(R.string.materials_open_named, "1주차.pdf")).performClick()
        compose.onNodeWithContentDescription(text(R.string.materials_save_named, "메모.txt")).performClick()

        assertEquals(listOf("view ${original.attachment.id}", "export ${unsupported.attachment.id}"), calls)
    }

    @Test
    fun `no materials yet says so`() {
        list()

        compose.onNodeWithText(text(R.string.materials_none)).assertIsDisplayed()
    }

    @Test
    fun `a fetch shows how far it is, and can be stopped`() {
        show(session(Step.Fetching(Opened.Progress(1_000_000, 4_000_000))))

        compose.onNodeWithText(
            text(R.string.materials_fetching, Formatter.formatShortFileSize(context, 1_000_000), Formatter.formatShortFileSize(context, 4_000_000)),
        ).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.materials_cancel)).assertTouchHeightIsAtLeast(48.dp).performClick()

        assertEquals(listOf("close"), calls)
    }

    @Test
    fun `the copy shows in the viewer at its page, and what the viewer reports goes to the model`() {
        show(session(Step.Showing(File("/copies/sha.pdf"), 1), page = 4))

        compose.onNodeWithText("viewer sha.pdf at 4").performClick()
        compose.onNodeWithText("next page").performClick()
        compose.onNodeWithText("save from the viewer").performClick()

        assertEquals(listOf("lost", "turned 1 5", "export ${original.attachment.id}"), calls)
        compose.onNodeWithText(text(R.string.materials_trouble)).assertDoesNotExist()
    }

    @Test
    fun `not paired asks to pair`() = reason(Reason.NOT_PAIRED, R.string.materials_reason_not_paired, R.string.materials_to_pairing, "pair")

    @Test
    fun `offline asks to try again`() = reason(Reason.OFFLINE, R.string.materials_reason_offline, R.string.materials_retry, "retry")

    @Test
    fun `not on the Hub goes back to the list`() = reason(Reason.NOT_ON_HUB, R.string.materials_reason_not_on_hub, R.string.materials_back, "close")

    @Test
    fun `a token refused asks to look at the link`() =
        reason(Reason.UNAUTHORIZED, R.string.materials_reason_unauthorized, R.string.materials_to_pairing, "pair")

    @Test
    fun `another Hub asks to look at the link`() = reason(Reason.OTHER_HUB, R.string.materials_reason_other_hub, R.string.materials_to_pairing, "pair")

    @Test
    fun `damaged bytes ask to try again`() = reason(Reason.DAMAGED, R.string.materials_reason_damaged, R.string.materials_retry, "retry")

    @Test
    fun `no room asks to free space in settings`() = reason(Reason.NO_ROOM, R.string.materials_reason_no_room, R.string.materials_to_settings, "settings")

    @Test
    fun `a reason fixed on another tab can be tried again on return`() {
        var shown by mutableStateOf(session(Step.Unavailable(Reason.NOT_PAIRED)))
        compose.setContent { MaterialSessionView(shown, actions, onPair = {}, onSettings = {}, viewer = fakeViewer) }

        for (reason in listOf(Reason.NOT_PAIRED, Reason.UNAUTHORIZED, Reason.OTHER_HUB, Reason.NO_ROOM)) {
            calls.clear()
            compose.runOnIdle { shown = session(Step.Unavailable(reason)) }

            compose.onNodeWithText(text(R.string.materials_retry)).assertTouchHeightIsAtLeast(48.dp).performClick()

            assertEquals("$reason", listOf("retry"), calls)
        }
    }

    @Test
    fun `a fetch whose copy was dropped is not an error, and opens again`() {
        show(session(Step.Unavailable(Reason.CLEARED)))

        compose.onNodeWithText(text(R.string.materials_reason_cleared)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.materials_trouble)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.materials_retry)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.materials_reopen)).assertTouchHeightIsAtLeast(48.dp).performClick()

        assertEquals(listOf("retry"), calls)
    }

    @Test
    fun `a large Blob on a metered network is fetched only on the user's yes`() {
        show(session(Step.Large(80_000_000)))

        compose.onNodeWithText(text(R.string.materials_large, Formatter.formatShortFileSize(context, 80_000_000))).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.materials_large_fetch)).assertTouchHeightIsAtLeast(48.dp).performClick()
        compose.onNodeWithText(text(R.string.materials_cancel)).performClick()

        assertEquals(listOf("fetchLarge", "close"), calls)
    }

    @Test
    fun `a write in progress says so`() {
        show(session(Step.Saving, unsupported, Purpose.Export))

        compose.onNodeWithText(text(R.string.materials_saving)).assertIsDisplayed()
    }

    @Test
    fun `a save says it saved`() {
        show(session(Step.Saved, unsupported, Purpose.Export))

        compose.onNodeWithText(text(R.string.materials_saved)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.materials_close)).performClick()

        assertEquals(listOf("close"), calls)
    }

    @Test
    fun `a save that failed asks to try again`() {
        show(session(Step.NotSaved, unsupported, Purpose.Export))

        compose.onNodeWithText(text(R.string.materials_not_saved)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.materials_retry)).performClick()

        assertEquals(listOf("retry"), calls)
    }

    @Test
    fun `a recent Capture whose file the Hub has opens from the recent list, named`() {
        val at = Instant.parse("2026-03-02T01:00:00Z")
        val entries = listOf(
            CaptureOutbox.Listed(original.attachment.captureId, Origin(OriginType.IMPORT), at, CaptureOutbox.CaptureTransfer.COMMITTED),
            CaptureOutbox.Listed("00000000-0000-4000-8000-000000000019", Origin(OriginType.CAMERA), at, CaptureOutbox.CaptureTransfer.PENDING),
        )

        compose.setContent { CaptureList(entries, listOf(original, unsupported), actions::view) }

        compose.onNodeWithText(text(R.string.materials_open_capture)).assertTouchHeightIsAtLeast(48.dp)
        compose.onNodeWithContentDescription(text(R.string.materials_open_named, "1주차.pdf")).performClick()
        assertEquals(listOf("view ${original.attachment.id}"), calls)
    }

    @Test
    fun `Back while a material is open closes it`() {
        var back: OnBackPressedDispatcher? = null
        compose.setContent {
            back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            MaterialOpen(session(Step.Unavailable(Reason.OFFLINE)), actions, onPair = {}, onSettings = {}, viewer = fakeViewer)
        }

        compose.runOnIdle { back!!.onBackPressed() }

        assertEquals(listOf("close"), calls)
    }

    @Test
    fun `Back while the original is being written does not close the save`() {
        var back: OnBackPressedDispatcher? = null
        compose.setContent {
            back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            MaterialOpen(session(Step.Saving, unsupported, Purpose.Export), actions, onPair = {}, onSettings = {}, viewer = fakeViewer)
        }

        compose.runOnIdle { back!!.onBackPressed() }

        assertEquals(emptyList<String>(), calls)
    }

    @Test
    fun `the same copy shown again is opened again`() {
        var shown by mutableStateOf(session(Step.Showing(File("/copies/sha.pdf"), 1)))
        var opened = 0
        compose.setContent {
            MaterialSessionView(shown, actions, onPair = {}, onSettings = {}, viewer = { viewing, modifier ->
                LaunchedEffect(viewing.file) { opened++ }
                Text("viewer", modifier)
            })
        }
        compose.waitForIdle()

        compose.runOnIdle { shown = session(Step.Showing(File("/copies/sha.pdf"), 2)) }
        compose.waitForIdle()

        assertEquals(2, opened)
    }

    @Test
    fun `a write the process lost is written again when the screen comes back`() {
        val before = Exporting(flowOf(Opened.Ready(folder.newFile("메모.txt"))), held())
        val registry = Answering(TARGET)
        val restoration = StateRestorationTester(compose)
        var current = before
        restoration.setContent { exportHost(current.model, registry) }
        compose.runOnIdle { before.model.export(unsupported) }
        compose.waitForIdle()
        assertTrue("${before.model.session.value?.step}", before.model.session.value?.step is Step.Fetching)

        val after = Exporting(flowOf(Opened.Ready(folder.newFile("다시.txt"))))
        current = after
        restoration.emulateSavedInstanceStateRestore()

        compose.waitUntil(5_000) { after.saved.isNotEmpty() }
        assertEquals(TARGET, after.saved.single().second)
        assertEquals(1, registry.asked.size)
    }

    @Test
    fun `a write that goes on through a turn of the device is not started again`() {
        val exporting = Exporting(flowOf(Opened.Ready(folder.newFile("메모.txt"))), held())
        val registry = Answering(TARGET)
        val restoration = StateRestorationTester(compose)
        restoration.setContent { exportHost(exporting.model, registry) }
        compose.runOnIdle { exporting.model.export(unsupported) }
        compose.waitForIdle()

        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()

        assertEquals(2, exporting.opens)
        assertTrue(exporting.saved.isEmpty())
    }

    @Test
    fun `a write that ended is not done again when the screen comes back`() {
        val before = Exporting(flowOf(Opened.Ready(folder.newFile("메모.txt"))))
        val registry = Answering(TARGET)
        val restoration = StateRestorationTester(compose)
        var current = before
        restoration.setContent { exportHost(current.model, registry) }
        compose.runOnIdle { before.model.export(unsupported) }
        compose.waitUntil(5_000) { before.model.session.value?.step == Step.Saved }

        val after = Exporting(flowOf(Opened.Ready(folder.newFile("다시.txt"))))
        current = after
        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()

        assertEquals(0, after.opens)
        assertTrue(after.saved.isEmpty())
    }

    /** A write that has asked for the original and waits for it: the process may die here. */
    private fun held(): Flow<Opened> = flow {
        emit(Opened.Progress(1, 10))
        awaitCancellation()
    }

    /** A model of its own, as a process has: its first open answers [first], each later one [later]. */
    private inner class Exporting(private val first: Flow<Opened>, private val later: Flow<Opened> = first) {
        val saved = mutableListOf<Pair<File, Uri>>()
        var opens = 0
        private val store = ModelStore(Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).build()).also { stores += it }
        val model = MaterialsModel(
            MutableStateFlow(listOf(unsupported)),
            { _, _ -> if (opens++ == 0) first else later },
            { from, to -> saved += from to to },
            {},
            store.scope(),
            { MaterialShelf.Named(null, null) },
            { flowOf(true) },
            MutableStateFlow(0),
        )
    }

    @androidx.compose.runtime.Composable
    private fun exportHost(model: MaterialsModel, registry: ActivityResultRegistry) {
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = registry
        }
        CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
            val session by model.session.collectAsState()
            MaterialExport(model, session)
        }
    }

    @Test
    fun `an export asks where only once the original is here, and writes where the user chose`() {
        val (model, saved) = exportModel(flowOf(Opened.Ready(folder.newFile("메모.txt"))))
        val registry = Answering(TARGET)
        exporting(model, registry)

        compose.runOnIdle { model.export(unsupported) }

        compose.waitUntil(5_000) { saved.isNotEmpty() }
        assertEquals(listOf(SaveAs.Request("메모.txt", "text/plain")), registry.asked)
        assertEquals(TARGET, saved.single().second)
        compose.waitUntil(5_000) { model.session.value?.step == Step.Saved }
    }

    @Test
    fun `an export that cannot fetch the original never asks where`() {
        val offline = CompletableDeferred<Unit>()
        val (model, saved) = exportModel(
            flow {
                emit(Opened.Progress(1, 10))
                offline.await()
                emit(Opened.Unavailable(Reason.OFFLINE))
            },
        )
        val registry = Answering(TARGET)
        exporting(model, registry)

        compose.runOnIdle { model.export(unsupported) }
        compose.waitForIdle()
        assertTrue("asked while the original still came", registry.asked.isEmpty())
        offline.complete(Unit)

        compose.waitForIdle()
        assertTrue(registry.asked.isEmpty())
        assertTrue(saved.isEmpty())
        assertEquals(Step.Unavailable(Reason.OFFLINE), model.session.value?.step)
    }

    @Test
    fun `an export the user cancels in the picker ends the open`() {
        val (model, saved) = exportModel(flowOf(Opened.Ready(folder.newFile("메모.txt"))))
        val registry = Answering(null)
        exporting(model, registry)

        compose.runOnIdle { model.export(unsupported) }

        compose.waitUntil(5_000) { registry.asked.isNotEmpty() }
        compose.waitUntil(5_000) { model.session.value == null }
        assertTrue(saved.isEmpty())
    }

    private fun exportModel(answer: Flow<Opened>): Pair<MaterialsModel, MutableList<Pair<File, Uri>>> {
        val saved = mutableListOf<Pair<File, Uri>>()
        val store = ModelStore(Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).build()).also { stores += it }
        val model = MaterialsModel(MutableStateFlow(listOf(unsupported)), { _, _ -> answer }, { from, to -> saved += from to to }, {}, store.scope(), { MaterialShelf.Named(null, null) }, { flowOf(true) }, MutableStateFlow(0))
        return model to saved
    }

    private fun exporting(model: MaterialsModel, registry: ActivityResultRegistry) = compose.setContent {
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = registry
        }
        CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
            val session by model.session.collectAsState()
            MaterialExport(model, session)
        }
    }

    /** The system's "save as", answered at once with [where], or cancelled when it is null. */
    private class Answering(private val where: Uri?) : ActivityResultRegistry() {
        val asked = mutableListOf<Any?>()

        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
            asked += input
            dispatchResult(requestCode, if (where == null) Activity.RESULT_CANCELED else Activity.RESULT_OK, where?.let { Intent().setData(it) })
        }
    }

    /** [reason] shows [said] under the trouble heading, and its button [does] the thing named [call]. */
    private fun reason(reason: Reason, said: Int, does: Int, call: String) {
        show(session(Step.Unavailable(reason)))

        compose.onNodeWithText(text(R.string.materials_trouble)).assertIsDisplayed()
        compose.onNodeWithText(text(said)).assertIsDisplayed()
        compose.onNodeWithText(text(does)).assertTouchHeightIsAtLeast(48.dp).performClick()

        assertEquals(listOf(call), calls)
    }

    private companion object {
        const val CAPTURE = "00000000-0000-4000-8000-000000000011"
        val TARGET: Uri = Uri.parse("content://campuslife.test/documents/saved")

        fun entry(id: String, sha: String, detected: String?, name: String?, material: Material) = MaterialShelf.Entry(
            Attachment(
                id = id,
                captureId = CAPTURE,
                blobSha256 = sha,
                role = AttachmentRole.FILE,
                originalFilename = name,
                detectedMime = detected,
                cloudPolicy = CloudPolicy.LOCAL_ONLY,
            ),
            null,
            material,
        )

        val original = entry("00000000-0000-4000-8000-000000000021", "11".repeat(32), Material.PDF, "1주차.pdf", Material.Original("11".repeat(32)))
        val noRendition = entry("00000000-0000-4000-8000-000000000022", "12".repeat(32), "application/msword", "과제.doc", Material.NoRendition)
        val unsupported = entry("00000000-0000-4000-8000-000000000023", "13".repeat(32), "text/plain", "메모.txt", Material.Unsupported)
        val identifying = entry("00000000-0000-4000-8000-000000000024", "14".repeat(32), null, null, Material.Identifying)
    }
}
