package campuslife.android.ui

import android.content.Context
import androidx.activity.ComponentDialog
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.R
import campuslife.android.data.Lectures
import campuslife.android.data.MaterialShelf
import campuslife.android.data.UserData
import campuslife.android.data.applied
import campuslife.android.data.memoryDatabase
import campuslife.android.lectures.Stock
import campuslife.android.lectures.Thing
import campuslife.android.ui.MaterialsModel.Purpose
import campuslife.android.ui.MaterialsModel.Step
import campuslife.android.ui.MaterialsModel.Subject
import campuslife.wire.Patch
import campuslife.wire.Seen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowDialog

/** A file and a lecture given another name (D55), over the store. */
@RunWith(AndroidJUnit4::class)
class RenamingTest {
    @get:Rule
    val compose = createComposeRule()

    private val store = ModelStore(memoryDatabase())
    private val db get() = store.db
    private val lectures by lazy { Lectures(db, UserData(db)) }
    private val model by lazy { RenamingModel(UserData(db), store.scope()) }

    @Before
    fun put() {
        for (row in listOf(
            HubRows.lecture(1, "강의 3", course = 5),
            HubRows.captured(10, "2026-03-02T01:00:00.000Z", "import"),
            HubRows.attachment(11, 10, "11".repeat(32), "file", "week3.pdf", "application/pdf"),
            HubRows.attachment(12, 10, "12".repeat(32), "file"),
        )) db.cache().put(row)
    }

    @After
    fun close() = store.close()

    @Test
    fun `a file is renamed from its row, its ending kept, and what it was called as it came stays`() {
        shown()
        rename("week3.pdf")
        compose.onNodeWithText(".pdf").assertExists()
        compose.onNodeWithText(text(R.string.rename_received, "week3.pdf")).assertExists()
        compose.onNodeWithTag(RENAME_FIELD).assertTextContains("week3")
        compose.onNodeWithTag(RENAME_FIELD).performTextReplacement(" 3주차 트리.PDF ")
        compose.onNodeWithTag(RENAME_SAVE).performClick()

        waitForText("3주차 트리.pdf")
        compose.onNodeWithTag(RENAME_FIELD).assertDoesNotExist()
        assertEquals(listOf("week3.pdf", "3주차 트리.pdf"), file(11).run { listOf(originalFilename, title) })
        assertEquals("3주차 트리.pdf", MaterialShelf(db).named("11".repeat(32)).name)
        assertEquals(listOf(setOf("title")), db.applied().map { (it as Patch).set.keys })
    }

    /** The dot of a number is a part of the name, and what the bytes are is not told by it. */
    @Test
    fun `an ending is what a type is written as, and any other name is changed whole`() {
        val endings = mapOf(
            "3. 트리와 그래프" to "", "트리.보고서" to "", "week3" to "", ".hidden" to "", "a." to "", "a.b c" to "", "a.123456789" to "",
            "week3.pdf" to ".pdf", "3. 트리.tar.gz" to ".gz", "노래.MP3" to ".MP3", "a.12345678" to ".12345678",
        )
        for ((at, entry) in endings.entries.withIndex()) {
            val (name, ending) = entry
            db.cache().put(HubRows.attachment(20 + at, 10, "%02x".format(0x20 + at).repeat(32), "file", name, "application/pdf"))
            model.file(HubRows.id(20 + at))
            assertEquals(name to ending, asked().run { typed + this.ending to this.ending })
            model.close()
        }

        named(20, "4. 해시")
        assertEquals("4. 해시" to "application/pdf", MaterialShelf(db).named("20".repeat(32)).run { name to mediaType })
        assertEquals("application/pdf", file(20).detectedMime)
    }

    /** It keeps the name it was opened under until it is closed. */
    @Test
    fun `the file that is open is not renamed`() {
        db.cache().put(HubRows.attachment(13, 10, "13".repeat(32), "file", "week4.pdf", "application/pdf"))
        val stock = runBlocking { lectures.observeStock().first() }
        val open = stock.things.filterIsInstance<Thing.File>().single { it.id == HubRows.id(11) }
        compose.setContent {
            CompositionLocalProvider(LocalRenaming provides model) {
                ThingList(stock, OnThing({}, {}), open = MaterialsModel.Session(Subject.Shelved(open.entry), Purpose.View, Step.Fetching(null)))
            }
        }

        compose.onNodeWithContentDescription(text(R.string.rename_named, "week3.pdf")).assertIsNotEnabled()
        compose.onNodeWithContentDescription(text(R.string.rename_named, "week4.pdf")).assertIsEnabled()
    }

    @Test
    fun `what was made of a file is called after the name it was given`() {
        val rendition = "ab".repeat(32)
        db.cache().put(HubRows.artifact(41, "rendition", "blob:${"11".repeat(32)}", rendition))

        named(11, "트리")

        assertEquals("트리.pdf", MaterialShelf(db).named(rendition).name)
    }

    @Test
    fun `a file renamed twice goes over the first, and emptied or typed as it came it has that name again`() {
        named(11, "트리")
        named(11, "그래프")
        assertEquals("그래프.pdf", file(11).title)
        assertEquals(listOf("null", "\"트리.pdf\""), db.applied().map { "${((it as Patch).set.getValue("title").seen as Seen.Value).from}" })

        named(11, " ")
        assertNull(file(11).title)
        named(11, "트리")
        named(11, "week3")
        assertNull(file(11).title)
    }

    @Test
    fun `a file that came with no name takes one as it is typed, and none is not saved`() {
        shown()
        rename(text(R.string.materials_unnamed))
        compose.onNodeWithTag(RENAME_SAVE).assertIsNotEnabled()
        compose.onNodeWithTag(RENAME_FIELD).performTextReplacement("받은 자료")
        compose.onNodeWithTag(RENAME_SAVE).performClick()

        waitForText("받은 자료")
        assertEquals(listOf(null, "받은 자료"), file(12).run { listOf(originalFilename, title) })
    }

    @Test
    fun `a lecture is renamed, and not to nothing or to more than a row holds`() {
        model.lecture(HubRows.id(1))
        assertEquals("강의 3", asked().typed)
        for (no in listOf(" ", "가".repeat(100_001))) {
            model.type(no)
            assertEquals(false, model.asked.value?.isSavable)
            model.save()
        }
        assertEquals(emptyList<Any>(), db.applied())

        model.type(" 트리 순회 ")
        model.save()
        ended()
        assertEquals("트리 순회", UserData(db).item(HubRows.id(1))?.title)
    }

    @Test
    fun `a name the store fails stays as typed and says so, and the next press stores it`() {
        shown()
        rename("week3.pdf")
        compose.onNodeWithTag(RENAME_FIELD).performTextReplacement("트리")
        store.fillDisk()
        compose.onNodeWithTag(RENAME_SAVE).performClick()

        waitForText(text(R.string.item_failed))
        compose.onNodeWithTag(RENAME_FIELD).assertTextContains("트리")

        store.freeDisk()
        compose.onNodeWithTag(RENAME_SAVE).performClick()
        waitForText("트리.pdf")
    }

    /** What was typed comes back over the row as it is now, and nothing of one that is gone. */
    @Test
    fun `a name half typed comes back after the process is gone`() {
        model.file(HubRows.id(11))
        asked()
        model.type("3주차 트")
        val saved = model.saved()!!
        val gone = RenamingModel(UserData(db), store.scope())

        gone.restore(saved)
        val back = runBlocking { withTimeout(TIMEOUT) { gone.asked.first { it != null } } }!!
        assertEquals(listOf("3주차 트", ".pdf", "week3.pdf"), listOf(back.typed, back.ending, back.received))
        gone.close()
        assertNull(gone.saved())
    }

    /** What is longer than the system keeps is left out, or the app would die as it is put away. */
    @Test
    fun `a name longer than the system keeps is not saved`() {
        model.file(HubRows.id(11))
        asked()

        assertEquals(listOf(true, false), listOf(9_000, 11_000).map { model.type("a".repeat(it)); model.saved() != null })
    }

    /** The back of the phone, which the window of the dialog has while it shows. */
    private fun pressBack() = compose.runOnUiThread { (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed() }

    /** Back, or a press beside the dialog, may be made by mistake (D55). */
    @Test
    fun `back keeps a name half typed for the same file, which says so, and cancel ends it`() {
        db.cache().put(HubRows.attachment(13, 10, "13".repeat(32), "file", "week4.pdf", "application/pdf"))
        shown()
        rename("week3.pdf")
        compose.onNodeWithTag(RENAME_FIELD).assertTextContains("week3")
        pressBack()
        compose.onNodeWithTag(RENAME_FIELD).assertDoesNotExist()
        assertNull("nothing typed", model.asked.value)

        rename("week3.pdf")
        compose.onNodeWithTag(RENAME_FIELD).performTextReplacement("3주차 트")
        pressBack()
        compose.onNodeWithTag(RENAME_FIELD).assertDoesNotExist()
        compose.onAllNodesWithText(text(R.string.campus_edit_kept)).assertCountEquals(1)

        val saved = model.saved()!!
        rename("week4.pdf")
        compose.onNodeWithTag(RENAME_FIELD).assertTextContains("week4")
        compose.runOnIdle { model.close() }
        model.restore(saved)
        assertEquals(false to "3주차 트", asked().run { isOpen to typed })
        compose.onNodeWithTag(RENAME_FIELD).assertDoesNotExist()

        model.file(HubRows.id(11))
        waitForText("3주차 트")
        compose.onNodeWithText(text(R.string.campus_edit_kept)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.item_cancel)).performClick()
        compose.onNodeWithTag(RENAME_FIELD).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.campus_edit_kept)).assertDoesNotExist()
        rename("week3.pdf")
        compose.onNodeWithTag(RENAME_FIELD).assertTextContains("week3")
    }

    @Test
    fun `a name being stored as it is set aside ends once it is, and waits if the store fails`() {
        val work = Held()
        val slow = RenamingModel(UserData(db), CoroutineScope(SupervisorJob() + work))
        fun saveAside() {
            slow.file(HubRows.id(11))
            work.runAll()
            slow.type("3주차 트리")
            slow.save()
            slow.setAside()
        }
        saveAside()
        work.runAll()
        assertNull(slow.asked.value)
        assertEquals("3주차 트리.pdf", file(11).title)

        slow.file(HubRows.id(12))
        work.runAll()
        slow.type("표지")
        slow.save()
        slow.setAside()
        store.close()
        work.runAll()
        assertEquals(Triple("표지", false, true), slow.asked.value?.run { Triple(typed, isOpen, failed) })
    }

    private fun named(at: Int, name: String) {
        model.file(HubRows.id(at))
        asked()
        model.type(name)
        model.save()
        ended()
    }

    private fun asked() = runBlocking { withTimeout(TIMEOUT) { model.asked.first { it != null } } }!!

    private fun ended() = runBlocking { withTimeout(TIMEOUT) { model.asked.first { it == null } } }

    private fun file(at: Int) = runBlocking { MaterialShelf(db).observe().first() }.single { it.attachment.id == HubRows.id(at) }.attachment

    private fun shown() {
        val stocks = lectures.observeStock().stateIn<Stock?>(store.scope(), SharingStarted.Eagerly, null)
        compose.setContent {
            val stock by stocks.collectAsState()
            CompositionLocalProvider(LocalRenaming provides model) {
                Column { ThingList(stock, OnThing({}, {})) }
            }
            RenamingDialog(model)
        }
    }

    private fun rename(name: String) {
        val named = text(R.string.rename_named, name)
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithContentDescription(named).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription(named).performClick()
        compose.waitUntil(TIMEOUT) { model.asked.value != null }
    }

    private fun waitForText(text: String) = compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    private fun text(id: Int, vararg args: Any): String = ApplicationProvider.getApplicationContext<Context>().getString(id, *args)

    private companion object {
        const val TIMEOUT = 10_000L
    }
}
