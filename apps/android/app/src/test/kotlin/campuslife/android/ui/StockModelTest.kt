package campuslife.android.ui

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.HubRows.id
import campuslife.android.data.CachedRow
import campuslife.android.data.memoryDatabase
import campuslife.android.lectures.Drawing
import campuslife.android.lectures.Place
import campuslife.android.lectures.Playing
import campuslife.android.lectures.Stock
import campuslife.android.lectures.Thing
import campuslife.android.ui.MaterialsModel.Step
import campuslife.wire.Locator
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** What was taken in opens as what it is, wherever it came from, and is open again after the process died. */
@RunWith(AndroidJUnit4::class)
class StockModelTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val store = ModelStore(memoryDatabase())
    private val rig by lazy { LecturesRig(store.db, folder.root) }

    @After
    fun close() = store.close()

    private fun put(vararg rows: CachedRow) = rows.forEach(store.db.cache()::put)

    private fun <T> eventually(of: Flow<T>, holds: (T) -> Boolean): T = runBlocking { withTimeout(10_000) { of.first(holds) } }

    /** The model of a process, on a screen that shows it. */
    private fun shown(on: CoroutineDispatcher = Dispatchers.Unconfined): StockModel = store.scope(on).let { scope -> rig.stock(scope).also { model -> scope.launch { model.stock.collect {} } } }

    private fun StockModel.thing(at: Int): Thing = eventually(stock) { it != null }!!.things.single { it.id == id(at) }

    private fun StockModel.showing(): File = (eventually(evidence.material) { it?.step is Step.Showing }!!.step as Step.Showing).file

    /** One found again after damage is of no lecture ([campuslife.android.record.Recordings]), and its parts follow each other. */
    @Test
    fun `a recording of no lecture plays, one part after the other`() {
        put(
            HubRows.captured(10, "2026-03-02T01:00:00.000Z", timeline = HubRows.timeline(0, 60_000, end = 90_000)),
            HubRows.part(11, 10, FIRST, 0),
            HubRows.part(12, 10, SECOND, 1),
        )
        val files = listOf(FIRST, SECOND).map { rig.here(it, "소리 $it") }
        val model = shown()

        model.evidence.onThing().open(model.thing(10))

        eventually(model.evidence.heard) { it?.playing == Playing.Sounding }
        assertEquals(files.first(), rig.sounds.sounding()?.file)
    }

    @Test
    fun `what was open is open again in the next process, where the reader was`() {
        put(
            HubRows.captured(20, "2026-03-02T01:00:00.000Z", origin = "import"),
            HubRows.attachment(21, 20, FIRST, "file", "강의.pdf", "application/pdf"),
            HubRows.attachment(22, 20, SECOND, "file", "정리.md", "text/markdown"),
        )
        val (pdf, text) = listOf(FIRST, SECOND).map { rig.here(it, "내용 $it") }
        val places = listOf(Triple(21, pdf, Place.Page(3)), Triple(22, text, Place.Piece(3)))
        for ((at, file, place) in places) {
            val before = shown()
            before.evidence.onThing().open(before.thing(at))
            before.showing()
            before.evidence.turned((before.evidence.material.value!!.step as Step.Showing).attempt, 3)
            val saved = before.saved()!!

            val after = rig.stock(store.scope()).also { it.restore(saved) }
            store.scope().launch { after.stock.collect {} }

            assertEquals(file, after.showing())
            assertEquals(place, after.open.value?.place)
        }
    }

    /** A viewer leaves as another document opens, and tells late of the one it had. */
    @Test
    fun `the end of a drawing is kept for the document it was of, however it is opened while it shows`() {
        put(HubRows.captured(20, "2026-03-02T01:00:00.000Z", origin = "import"), HubRows.attachment(21, 20, FIRST, "file", "강의.pdf", "application/pdf"))
        rig.here(FIRST, "내용")
        val model = shown(Dispatchers.Default)
        fun attempt() = (model.evidence.material.value!!.step as Step.Showing).attempt
        model.evidence.onThing().open(model.thing(21))
        model.showing()
        val old = attempt()

        model.evidence.drawingEnded(old, 4)
        assertEquals(Drawing(setOf(4), Drawing.End(4)), model.open.value?.drawing)
        model.evidence.cite(Locator.PdfPage(1, FIRST, 7))
        eventually(model.open) { it?.place == Place.Page(6) }
        eventually(model.evidence.material) { it?.step is Step.Showing && attempt() != old }
        assertEquals("the page cited was pressed", Drawing(setOf(4)), model.open.value?.drawing)

        model.evidence.drawingEnded(old, 1)
        assertEquals(Drawing(setOf(4)), model.open.value?.drawing)
        model.evidence.close()
        model.evidence.onThing().open(model.thing(21))
        assertEquals(Drawing(), model.open.value?.drawing)
    }

    @Test
    fun `what was open and has no row any more is let go in the next process`() {
        put(HubRows.captured(20, "2026-03-02T01:00:00.000Z", origin = "import"), HubRows.attachment(21, 20, FIRST, "file", "강의.pdf", "application/pdf"))
        rig.here(FIRST, "내용")
        val before = shown()
        before.evidence.onThing().open(before.thing(21))
        val saved = before.saved()!!
        store.db.cache().remove("attachment", id(21))

        val after = rig.stock(store.scope()).also { it.restore(saved) }
        store.scope().launch { after.stock.collect {} }

        eventually(after.stock) { it != null }
        assertNull(eventually(after.open) { it == null })
        assertEquals(emptyList<Thing>(), after.stock.value?.let(Stock::things))
    }

    private companion object {
        val FIRST = "21".repeat(32)
        val SECOND = "22".repeat(32)
    }
}
