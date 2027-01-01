package campuslife.android.ui

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.HubRows.id
import campuslife.android.data.UserData
import campuslife.android.data.memoryDatabase
import campuslife.android.lectures.Playing
import campuslife.android.lectures.Stop
import campuslife.android.search.Hit
import campuslife.android.ui.MaterialsModel.Step
import campuslife.android.ui.MaterialsModel.Subject
import campuslife.wire.ItemKind
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** What is open in the search while its file is read, or its original saved. */
@RunWith(AndroidJUnit4::class)
class SearchDetailsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val store = ModelStore(memoryDatabase())
    private val rig by lazy { LecturesRig(store.db, folder.root) }
    private val details by lazy {
        val scope = store.scope(Dispatchers.Default)
        val player = rig.onePlayer(scope)
        SearchDetails(AgendaModel(UserData(store.db), TestClock { rig.now }, scope), rig.model(scope, player), rig.stock(scope, player), scope)
    }
    private val evidence get() = details.stock.evidence

    @After
    fun close() = store.close()

    private fun <T> eventually(of: Flow<T>, holds: (T) -> Boolean): T = runBlocking { withTimeout(10_000) { of.first(holds) } }

    private fun step(holds: (Step?) -> Boolean) = eventually(evidence.material) { holds(it?.step) }

    private fun file(at: Int, sha256: String, name: String, type: String = "text/plain") {
        rig.here(sha256, "내용 $at")
        store.db.cache().put(HubRows.captured(at, "2026-03-02T01:00:00.000Z", origin = "import"))
        store.db.cache().put(HubRows.attachment(at + 1, at, sha256, "file", name, type))
    }

    private fun recording(at: Int, sha256: String) = file(at, sha256, "특강 $at.m4a", "audio/mp4")

    private fun open(at: Int): Boolean = details.open(Hit.keyOf(Hit.What.FILE, id(at)), null)

    private fun showing(sha256: String) = step { (it as? Step.Showing)?.file?.name == sha256 }

    @Test
    fun `a file left before it was read is not opened as it is`() {
        open(21)
        details.close()
        file(20, FIRST, "하나.txt")
        file(30, SECOND, "둘.txt")
        runBlocking { assertNull("nothing is open", withTimeoutOrNull(500) { evidence.material.first { it != null } }) }

        open(31)

        showing(SECOND)
        assertFalse(FIRST in rig.asked)
    }

    @Test
    fun `a recording looked for as the app is left opens and rests, and the next one pressed sounds`() {
        open(21)
        details.hush()
        recording(20, FIRST)
        recording(30, SECOND)

        eventually(evidence.heard) { it?.playing is Playing.Silent }
        assertEquals(Playing.Paused(Stop.AWAY), evidence.heard.value?.playing)
        assertNull(rig.sounds.sounding())

        open(31)
        eventually(evidence.heard) { it?.playing == Playing.Sounding }
    }

    @Test
    fun `while the user is asked where to save an original nothing takes its place, and the search left ends it`() {
        file(20, FIRST, "하나.txt")
        file(30, SECOND, "둘.txt")
        open(21)
        evidence.export(showing(FIRST)!!.subject)
        step { it == Step.Choosing }

        assertFalse(open(31))
        assertEquals(Step.Choosing, evidence.material.value?.step)

        details.close()
        assertNull(evidence.material.value)
        assertTrue(open(31))
        showing(SECOND)
    }

    @Test
    fun `an original that is being written is written to its end, whatever is pressed`() {
        file(20, FIRST, "하나.txt")
        file(30, SECOND, "둘.txt")
        open(21)
        evidence.export(showing(FIRST)!!.subject)
        val subject = step { it == Step.Choosing }!!.subject.key
        val written = CountDownLatch(1)
        rig.beforeSave = { written.await(10, TimeUnit.SECONDS) }
        evidence.chosen(subject, Uri.parse("content://saved"))
        step { it == Step.Saving }

        assertTrue("back goes nowhere", details.back())
        assertFalse(open(31))
        details.close()
        assertEquals(Step.Saving, evidence.material.value?.step)

        written.countDown()
        step { it == Step.Saved }
        assertEquals(1, rig.saved.size)
        assertTrue(open(31))
        showing(SECOND)
    }

    /** The lecture that the file is of, open, and the user asked where to save the original. */
    private fun openLecture(): LecturesModel {
        store.db.cache().put(HubRows.lecture(1, "3강"))
        store.db.cache().put(HubRows.relation("attachment:${id(21)}", "about", "item:${id(1)}"))
        val lectures = details.lectures
        store.scope(Dispatchers.Default).launch { lectures.detail.collect {} }
        val lecture = Hit(Hit.What.ITEM, id(1), ItemKind.LECTURE_SESSION, "3강", course = null, day = null, progress = null, others = emptyList())
        assertTrue(details.open(lecture.key, lecture))
        lectures.export(Subject.Shelved(eventually(lectures.detail) { it?.files?.size == 1 }!!.files.single()))
        return lectures
    }

    @Test
    fun `while the user is asked where to save an original of a lecture, the search left ends it`() {
        file(20, FIRST, "하나.txt")
        val lectures = openLecture()
        eventually(lectures.material) { it?.step == Step.Choosing }

        details.close()

        assertNull(lectures.material.value)
        assertNull(lectures.open.value)
    }

    @Test
    fun `an original of a lecture that is being written is written to its end, though the search is left`() {
        file(20, FIRST, "하나.txt")
        val lectures = openLecture()
        val written = CountDownLatch(1)
        rig.beforeSave = { written.await(10, TimeUnit.SECONDS) }
        lectures.chosen(eventually(lectures.material) { it?.step == Step.Choosing }!!.subject.key, Uri.parse("content://saved"))
        eventually(lectures.material) { it?.step == Step.Saving }

        assertTrue("back goes nowhere", details.back())
        details.close()
        assertEquals(Step.Saving, lectures.material.value?.step)

        written.countDown()
        eventually(lectures.material) { it?.step == Step.Saved }
        assertEquals(1, rig.saved.size)
    }

    private companion object {
        val FIRST = "21".repeat(32)
        val SECOND = "22".repeat(32)
    }
}
