package campuslife.android

import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.DeadObjectException
import android.os.IBinder
import android.os.Parcel
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows.id
import campuslife.android.MainActivity.Destination
import campuslife.android.lectures.Playing
import campuslife.android.lectures.Stop
import campuslife.android.lectures.Thing
import campuslife.android.play.Sounds
import campuslife.android.record.mpeg4
import campuslife.android.ui.INBOX_LIST
import campuslife.android.ui.MaterialsModel.Session
import campuslife.android.ui.MaterialsModel.Step
import campuslife.android.ui.MaterialsModel.Subject
import campuslife.android.ui.Original
import campuslife.android.ui.PageSize
import campuslife.android.ui.PdfBinder
import campuslife.android.ui.PdfDocument
import campuslife.android.ui.PdfService
import campuslife.android.ui.StockModel
import campuslife.android.ui.THINGS_LIST
import campuslife.android.ui.onThing
import campuslife.android.ui.saveRequestOf
import campuslife.wire.Locator
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/** What was taken in, on the destinations of the app: opened from a card of the Inbox, left for another, and open as the process dies. */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = AppShellTest.FOLDED)
class StockTabsTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()
    private val sounds = Sounds()

    @Before
    fun put() {
        awaitUpkeep()
        begin()
        for ((sha256, bytes) in mapOf(PDF to "%PDF-1.7".toByteArray(), PHOTO to "그림".toByteArray(), SECOND to "뒤".toByteArray(), SOUND to "소리".toByteArray()) + DECKS.associateWith { it.toByteArray() }) original(sha256, bytes)
        runBlocking(Dispatchers.IO) {
            for (row in listOf(
                HubRows.lecture(1, "월요일 강의"),
                HubRows.captured(10, "2026-03-02T01:00:00.000Z", origin = "import"),
                HubRows.attachment(11, 10, PDF, "file", "과제.pdf", "application/pdf"),
                HubRows.attachment(12, 10, PHOTO, "photo", mime = "image/jpeg"),
                HubRows.attachment(13, 10, SOUND, "file", "특강.m4a", "audio/mp4"),
                HubRows.attachment(14, 10, SECOND, "photo", mime = "image/jpeg"),
                HubRows.attachment(15, 10, DECKS[0], "file", "발표.pptx", PPTX),
                HubRows.attachment(16, 10, DECKS[1], "file", "발표.pptx", PPTX),
            )) app.graph.db.cache().put(row)
        }
    }

    /** What a process holds is gone, and the next one begins. */
    private fun begin() = ReflectionHelpers.setField(app, "graph\$delegate", lazyOf(AppGraph(app, openSound = sounds::open)))

    private fun original(sha256: String, bytes: ByteArray): File =
        File(app.filesDir, "${AppGraph.BLOBS}/$sha256").apply { parentFile!!.mkdirs() }.also { it.writeBytes(bytes) }

    private fun waitFor(what: SemanticsMatcher) {
        compose.waitUntil(TIMEOUT) { compose.onAllNodes(what).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
    }

    private fun press(button: SemanticsMatcher) {
        val here = button and hasClickAction()
        waitFor(here)
        if (compose.onAllNodes(here and hasAnyAncestor(hasScrollAction())).fetchSemanticsNodes().isNotEmpty()) compose.onAllNodes(here).onFirst().performScrollTo()
        compose.onAllNodes(here).onFirst().performClick()
        compose.waitForIdle()
    }

    private fun named(what: Int, name: String) = hasContentDescription(app.getString(what, name))

    private fun text(id: Int) = hasText(app.getString(id))

    @Test
    fun `a PDF and each of two photos of one minute open from their card in the Inbox`() {
        shadowOf(app).setComponentNameAndServiceForBindService(ComponentName(app, PdfService::class.java), PdfBinder({ throw IOException("none is drawn here") }, end = {}))
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.goTo(Destination.INBOX)
            for ((name, sha256) in listOf("과제.pdf" to PDF, "2026-03-02 10:00 사진 (1)" to PHOTO, "2026-03-02 10:00 사진 (2)" to SECOND)) {
                press(named(R.string.materials_open_named, name))

                compose.waitUntil(TIMEOUT) { (app.graph.citations.evidence.material.value?.step as? Step.Showing)?.file?.name == sha256 }
                press(text(R.string.materials_close))
                waitFor(hasTestTag(INBOX_LIST))
            }
        }
    }

    /** As the lists of what came with a Capture do. */
    @Test
    fun `the materials of one capture with the same name are told apart, whatever is done with them`() {
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.goTo(Destination.CAPTURE)
            val photos = (1..2).flatMap { at -> listOf(R.string.materials_open_named, R.string.bind_named).map { it to "2026-03-02 10:00 사진 ($at)" } }
            val decks = (1..2).flatMap { at -> listOf(R.string.other_app_named, R.string.materials_save_named, R.string.bind_named).map { it to "발표.pptx ($at)" } }
            waitFor(hasTestTag(THINGS_LIST))
            for ((what, name) in photos + decks) {
                compose.onNodeWithTag(THINGS_LIST).performScrollToNode(named(what, name))
                assertEquals(name, 1, compose.onAllNodes(named(what, name) and hasAnyAncestor(hasTestTag(THINGS_LIST))).fetchSemanticsNodes().size)
                compose.onNode(hasText(name) and hasAnyAncestor(hasTestTag(THINGS_LIST))).assertExists()
            }
        }
    }

    /** As one cut before its picture is, or one of a kind the app does not know (#311 PR3): its row says what it is. */
    @Test
    fun `a photo that cannot be drawn leaves as the photo its row says it is`() {
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.goTo(Destination.INBOX)
            press(named(R.string.materials_open_named, "2026-03-02 10:00 사진 (1)"))
            // The files in the cards have such a button too.
            press(named(R.string.other_app_named, app.getString(R.string.materials_unnamed)))

            val sent = shadowOf(app).nextStartedActivity!!.let { chooser -> chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java) ?: chooser }
            assertEquals(PHOTO to "image/jpeg", sent.data!!.pathSegments.first() to sent.type)
        }
    }

    /** The system, with a process for each PDF opened, which the first page of three ends. */
    private inner class Renderers : ContextWrapper(app.baseContext) {
        val drawn = CopyOnWriteArrayList<Int>()

        override fun bindIsolatedService(service: Intent, flags: Int, instanceName: String, executor: Executor, conn: ServiceConnection): Boolean {
            var died = false
            val document = object : PdfDocument {
                override val pageCount = 3

                override fun pageSize(index: Int) = PageSize(720, 405)

                override fun render(index: Int, bitmap: Bitmap) {
                    drawn += index
                    died = index == 0
                }

                override fun close() = Unit
            }
            val binder = PdfBinder({ document }, end = {})
            conn.onServiceConnected(
                ComponentName(app, PdfService::class.java),
                object : IBinder by binder {
                    override fun isBinderAlive() = !died

                    override fun transact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean =
                        binder.transact(code, data, reply, flags).also { if (died) throw DeadObjectException() }
                },
            )
            return true
        }

        override fun unbindService(conn: ServiceConnection) = Unit
    }

    private val died get() = hasText(app.getString(R.string.pdf_died_at, 1))
    private val leftOut get() = hasText(app.getString(R.string.pdf_page_unreadable, 1))

    private fun theSystem() = Renderers().also { ReflectionHelpers.setField(ContextWrapper::class.java, app, "mBase", it) }

    /** What shows of the PDF once nothing changes any more. */
    private fun shows(): SemanticsMatcher {
        waitFor(died or leftOut)
        repeat(3) {
            Thread.sleep(200)
            compose.waitForIdle()
        }
        return if (compose.onAllNodes(died).fetchSemanticsNodes().isNotEmpty()) died else leftOut
    }

    @Test
    fun `a page that ended what draws the PDF is not drawn again while the PDF is open, wherever the user went`() {
        val system = theSystem()
        ActivityScenario.launch(MainActivity::class.java).use {
            fun leaveAndReturn() {
                compose.goTo(Destination.RECORD)
                compose.goTo(Destination.CAPTURE)
            }
            compose.goTo(Destination.CAPTURE)
            press(named(R.string.materials_open_named, "과제.pdf"))
            assertEquals(died.description, shows().description)

            leaveAndReturn()
            assertEquals(died.description, shows().description)
            assertEquals("nobody pressed", listOf(0), system.drawn)

            press(text(R.string.materials_reopen))
            assertEquals(leftOut.description, shows().description)
            leaveAndReturn()
            assertEquals(leftOut.description, shows().description)
            it.recreate()
            assertEquals(leftOut.description, shows().description)
            assertEquals(1, system.drawn.count { page -> page == 0 })
        }
    }

    /** Other materials were open before it, so in the next process it is not the open it was in this one. */
    @Test
    fun `nor in the next process, whether or not it was opened again before`() {
        val system = theSystem()
        fun activity() = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java))
        for ((again, then) in listOf(false to died, true to leftOut)) {
            system.drawn.clear()
            val first = activity().setup()
            compose.goTo(Destination.CAPTURE)
            press(named(R.string.lectures_listen_named, "특강.m4a"))
            press(text(R.string.materials_close))
            press(named(R.string.materials_open_named, "과제.pdf"))
            shows()
            if (again) press(text(R.string.materials_reopen))
            assertEquals(then.description, shows().description)
            val saved = Bundle().also { first.pause().stop().saveInstanceState(it).destroy() }

            begin()
            val next = activity().setup(saved)

            assertEquals(then.description, shows().description)
            assertEquals(1, system.drawn.count { it == 0 })
            press(text(R.string.materials_close))
            next.pause().stop().destroy()
        }
    }

    @Test
    fun `an original that went as the process died is called by no time`() {
        original(TEXT, "동아리 회칙".toByteArray())
        val (_, saved) = showing(app.graph.unnamed) { model ->
            launch { model.stock.collect {} }
            model.evidence.onThing().open(runBlocking { withTimeout(TIMEOUT) { model.stock.first { it != null } } }!!.things.single())
        }
        assertTrue(File(app.filesDir, "${AppGraph.BLOBS}/$TEXT").delete())

        begin()
        val scope = CoroutineScope(Dispatchers.IO)
        val model = app.graph.unnamed.also { it.restore(saved) }
        scope.launch { model.stock.collect {} }

        val open = runBlocking { withTimeout(TIMEOUT) { model.evidence.material.first { it?.step is Step.Unavailable } } }!!
        assertEquals(TEXT.take(8), open.subject.name)
        scope.cancel()
    }

    /** As of a recording of a lecture (#179 decision 4). */
    @Test
    fun `what plays on the capture tab, and in the settings, stops as the tab is left`() {
        original(UNNAMED, mpeg4("soun"))
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.goTo(Destination.CAPTURE)
            press(named(R.string.lectures_listen_named, "특강.m4a"))
            stops(app.graph.stock)

            compose.goTo(Destination.SETTINGS)
            press(text(R.string.settings_unnamed_open))
            press(text(R.string.lectures_listen))
            stops(app.graph.unnamed)
        }
    }

    private fun stops(model: StockModel) {
        compose.waitUntil(TIMEOUT) { model.evidence.heard.value?.playing == Playing.Sounding }
        compose.goTo(Destination.HOME)
        compose.waitUntil(TIMEOUT) { model.evidence.heard.value?.playing == Playing.Paused(Stop.AWAY) }
        assertNull(sounds.sounding())
    }

    @Test
    fun `what was bound can be taken back on both tabs that bind, and no more once they are left`() {
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.goTo(Destination.CAPTURE)
            press(named(R.string.bind_named, "과제.pdf"))
            press(hasText("월요일 강의", substring = true))
            waitFor(text(R.string.agenda_undo))

            compose.goTo(Destination.LECTURES)
            press(hasText("월요일 강의", substring = true))
            waitFor(text(R.string.agenda_undo))
            compose.goTo(Destination.HOME)
            compose.waitForIdle()

            // At once: it goes by itself after ten seconds too.
            assertNull(app.graph.binding.state.value.undo)
        }
    }

    /** Each way a kind of file opens (D55): in the viewer's title, to another app, where it is saved, and as the process is gone. */
    @Test
    fun `a file renamed is called so wherever it goes`() {
        original(TEXT, "회칙".toByteArray())
        runBlocking(Dispatchers.IO) {
            for (row in listOf(
                HubRows.attachment(11, 10, PDF, "file", "과제.pdf", "application/pdf", more = ""","title":"새 이름""""),
                HubRows.attachment(13, 10, SOUND, "file", "특강.m4a", "audio/mp4", more = ""","title":"새 이름""""),
                HubRows.attachment(17, 10, TEXT, "file", "회칙.txt", "text/plain", more = ""","title":"새 이름""""),
                HubRows.attachment(18, 10, PHOTO, "file", "칠판.jpg", "image/jpeg", more = ""","title":"새 이름""""),
            )) app.graph.db.cache().put(row)
        }
        for (at in listOf(11, 13, 17, 18)) {
            val model = app.graph.stock
            val (leaves, saved) = showing(model) { open ->
                launch { open.stock.collect {} }
                val thing = runBlocking { withTimeout(TIMEOUT) { open.stock.first { it != null } } }!!.things.single { it.id == HubRows.id(at) }
                open.evidence.onThing().open(thing as Thing.File)
            }
            val subject = model.evidence.material.value!!.subject
            assertEquals("$at", List(4) { "새 이름" }, listOf(leaves.name, subject.name, model.open.value?.name, saved.getString("name")))
            assertEquals("$at", "새 이름", saveRequestOf(subject, "").name.removeSuffix(".pdf"))
            model.evidence.close()
        }
        app.graph.citations.cite(Locator.PdfPage(1, PDF, 1))
        compose.waitUntil(TIMEOUT) { app.graph.citations.evidence.material.value != null }
        assertEquals("새 이름", app.graph.citations.evidence.material.value?.subject?.name)
        app.graph.citations.close()
    }

    /** Only its bytes and when they were stored tell what it is: no row does, in the next process either. */
    @Test
    fun `an original with no record is called and typed the same in the next process`() {
        original(UNNAMED, mpeg4("soun"))
        original(TEXT, "동아리 회칙".toByteArray())
        for (sha256 in listOf(TEXT, UNNAMED)) {
            val (before, saved) = showing(app.graph.unnamed) { model ->
                launch { model.stock.collect {} }
                val thing = runBlocking { withTimeout(TIMEOUT) { model.stock.first { it != null } } }!!.things.single { it.id == sha256 }
                model.evidence.onThing().open(thing as Thing.File)
            }
            assertNotNull(before.name)

            begin()
            val (after, _) = showing(app.graph.unnamed) { model ->
                model.restore(saved)
                launch { model.stock.collect {} }
            }

            assertEquals(before, after)
        }
    }

    /** Where to save it was asked by the process before, of an original that one had open again. */
    @Test
    fun `an original with no record is saved under its name by the next process`() {
        val stored = original(TEXT, "동아리 회칙".toByteArray())
        stored.setLastModified(Instant.parse("2026-03-02T01:00:00Z").toEpochMilli())
        val to = Uri.parse("content://campuslife.test/documents/saved")
        shadowOf(app.contentResolver).registerOutputStream(to, ByteArrayOutputStream())

        app.graph.unnamed.evidence.chosen(Subject.Cited.keyOf(TEXT), to)

        val saved = runBlocking { withTimeout(TIMEOUT) { app.graph.unnamed.evidence.material.first { it?.step == Step.Saved } } }!!
        assertEquals("2026-03-02 10.00 ${TEXT.take(8)}.txt" to listOf("text/plain"), Original.of(saved.subject)?.let { it.name to it.types })
    }

    /** How what [open] has open would leave the app, and what is kept of it for the next process. */
    private fun showing(model: StockModel, open: CoroutineScope.(StockModel) -> Unit) = CoroutineScope(Dispatchers.IO).run {
        open(model)
        val session: Session = runBlocking { withTimeout(TIMEOUT) { model.evidence.material.first { it?.step is Step.Showing } } }!!
        (Original.of(session.subject) to model.saved()!!).also { cancel() }
    }

    private companion object {
        const val TIMEOUT = 10_000L
        val PDF = "a1".repeat(32)
        val PHOTO = "a2".repeat(32)
        val SOUND = "a3".repeat(32)
        val SECOND = "a4".repeat(32)
        val DECKS = listOf("a5", "a6").map { it.repeat(32) }
        const val PPTX = "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        val UNNAMED = "c1".repeat(32)
        val TEXT = "c2".repeat(32)
    }
}
