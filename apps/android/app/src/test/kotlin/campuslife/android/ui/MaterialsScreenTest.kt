package campuslife.android.ui

import android.content.Context
import android.net.Uri
import android.text.format.Formatter
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.R
import campuslife.android.data.CaptureOutbox
import campuslife.android.data.MaterialShelf
import campuslife.android.sync.MaterialFiles.Opened
import campuslife.android.sync.MaterialFiles.Reason
import campuslife.android.ui.MaterialsModel.Purpose
import campuslife.android.ui.MaterialsModel.Session
import campuslife.android.ui.MaterialsModel.Step
import campuslife.wire.Attachment
import campuslife.wire.AttachmentRole
import campuslife.wire.CloudPolicy
import campuslife.wire.Material
import campuslife.wire.Origin
import campuslife.wire.OriginType
import java.io.File
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** What "Hub의 자료" shows (#76 PR2): each Material, each step of an open, what each reason asks the user to do. */
/** The node's touch area is at least [least] tall, the 48dp a button needs (#64), whatever its drawn size. */
private fun SemanticsNodeInteraction.assertTouchHeightIsAtLeast(least: Dp): SemanticsNodeInteraction {
    val node = fetchSemanticsNode()
    val height = with(node.layoutInfo.density) { node.touchBoundsInRoot.height.toDp() }
    assertTrue("a touch area $height tall, under $least", height >= least)
    return this
}

@RunWith(AndroidJUnit4::class)
class MaterialsScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val calls = mutableListOf<String>()

    private val actions = object : MaterialActions {
        override fun view(entry: MaterialShelf.Entry) {
            calls += "view ${entry.attachment.id}"
        }

        override fun save(entry: MaterialShelf.Entry, to: Uri) {
            calls += "save ${entry.attachment.id} $to"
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
    }

    private fun text(id: Int, vararg args: Any): String = context.getString(id, *args)

    private fun session(step: Step, entry: MaterialShelf.Entry = original, purpose: Purpose = Purpose.View) = Session(entry, purpose, step)

    private fun show(session: Session) = compose.setContent {
        MaterialSessionView(session, actions, onPair = { calls += "pair" }, onSettings = { calls += "settings" }, viewer = fakeViewer)
    }

    private val fakeViewer: MaterialViewer = { file, onLost, modifier ->
        Box(modifier) { Button(onClick = onLost) { Text("viewer ${file.name}") } }
    }

    @Test
    fun `each Material shows what can be done with it`() {
        compose.setContent { MaterialList(listOf(original, noRendition, unsupported, identifying), actions::view, { calls += "saveAs ${it.attachment.id}" }) }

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
        compose.setContent { MaterialList(listOf(noRendition), actions::view, { calls += "saveAs ${it.attachment.id}" }) }

        compose.onNodeWithText(text(R.string.materials_open)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.materials_save)).assertTouchHeightIsAtLeast(48.dp).performClick()

        assertEquals(listOf("saveAs ${noRendition.attachment.id}"), calls)
    }

    @Test
    fun `an original of a type nothing opens can be saved`() {
        compose.setContent { MaterialList(listOf(unsupported), actions::view, { calls += "saveAs ${it.attachment.id}" }) }

        compose.onNodeWithText(text(R.string.materials_open)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.materials_save)).assertTouchHeightIsAtLeast(48.dp).performClick()

        assertEquals(listOf("saveAs ${unsupported.attachment.id}"), calls)
    }

    @Test
    fun `no materials yet says so`() {
        compose.setContent { MaterialList(emptyList(), actions::view, {}) }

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
    fun `the copy shows in the viewer, and a copy the viewer finds gone is reported, not shown as an error`() {
        show(session(Step.Showing(File("/copies/sha.pdf"))))

        compose.onNodeWithText("viewer sha.pdf").performClick()

        assertEquals(listOf("lost"), calls)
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
    fun `a fetch the user's clearing stopped is not an error, and opens again`() {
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
    fun `a save says it saved`() {
        show(session(Step.Saved, unsupported, Purpose.Save(Uri.parse("content://campuslife.test/saved"))))

        compose.onNodeWithText(text(R.string.materials_saved)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.materials_close)).performClick()

        assertEquals(listOf("close"), calls)
    }

    @Test
    fun `a save that failed asks to try again`() {
        show(session(Step.NotSaved, unsupported, Purpose.Save(Uri.parse("content://campuslife.test/saved"))))

        compose.onNodeWithText(text(R.string.materials_not_saved)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.materials_retry)).performClick()

        assertEquals(listOf("retry"), calls)
    }

    @Test
    fun `a recent Capture whose file the Hub has opens from the recent list`() {
        val at = Instant.parse("2026-03-02T01:00:00Z")
        val entries = listOf(
            CaptureOutbox.Listed(original.attachment.captureId, Origin(OriginType.IMPORT), at, CaptureOutbox.CaptureTransfer.COMMITTED),
            CaptureOutbox.Listed("00000000-0000-4000-8000-000000000019", Origin(OriginType.CAMERA), at, CaptureOutbox.CaptureTransfer.PENDING),
        )

        compose.setContent { CaptureList(entries, listOf(original, unsupported), actions::view) }

        compose.onNodeWithText(text(R.string.materials_open_capture)).assertTouchHeightIsAtLeast(48.dp).performClick()
        assertEquals(listOf("view ${original.attachment.id}"), calls)
    }

    /** [reason] shows [said] under the trouble heading, and its one button [does] the thing named [call]. */
    private fun reason(reason: Reason, said: Int, does: Int, call: String) {
        show(session(Step.Unavailable(reason)))

        compose.onNodeWithText(text(R.string.materials_trouble)).assertIsDisplayed()
        compose.onNodeWithText(text(said)).assertIsDisplayed()
        compose.onNodeWithText(text(does)).assertTouchHeightIsAtLeast(48.dp).performClick()

        assertEquals(listOf(call), calls)
    }

    private companion object {
        const val CAPTURE = "00000000-0000-4000-8000-000000000011"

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
