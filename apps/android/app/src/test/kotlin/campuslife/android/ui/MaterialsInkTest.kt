package campuslife.android.ui

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.FeedRead
import campuslife.android.data.MaterialShelf
import campuslife.android.data.WrittenLayer
import campuslife.android.data.WrittenPage
import campuslife.android.sync.MaterialFiles.Opened
import campuslife.android.sync.MaterialFiles.Reason
import campuslife.android.ui.Ink.Missing
import campuslife.android.ui.MaterialsModel.Step
import campuslife.android.ui.MaterialsModel.Subject
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** The handwriting of the document in the viewer (#17): what is fetched and when, and what the viewer is given meanwhile. */
@RunWith(AndroidJUnit4::class)
class MaterialsInkTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var store: ModelStore
    private lateinit var model: MaterialsModel

    private val written = MutableStateFlow<List<WrittenPage>>(emptyList())
    private val feed = MutableStateFlow(FeedRead.WHOLE)
    private val held = mutableMapOf<String, File>()
    private var metered = false

    /** The overlays asked for, in turn, each with the yes to a large one; and what comes of each, a copy of it if not set. */
    private val asked = mutableListOf<Pair<String, Boolean>>()
    private val answers = mutableMapOf<String, Flow<Opened>>()

    @Before
    fun open() {
        store = ModelStore(Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), CampusLifeDatabase::class.java).build())
        val document = folder.newFile("document.pdf")
        model = MaterialsModel(
            MutableStateFlow(emptyList()),
            open = { sha256, large ->
                if (sha256 == PDF) {
                    flowOf(Opened.Ready(document))
                } else {
                    asked += sha256 to large
                    answers[sha256] ?: flowOf(Opened.Ready(file(sha256)))
                }
            },
            save = { _, _ -> },
            discard = {},
            scope = store.scope(),
            named = { MaterialShelf.Named(null, null) },
            held = { flowOf(true) },
            moves = MutableStateFlow(0),
            feed = feed,
            ink = InkSource({ pdf -> if (pdf == PDF) written else flowOf(emptyList()) }, held::get) { metered },
        )
    }

    @After
    fun close() = store.close()

    private fun file(sha256: String) = File(folder.root, sha256)

    /** Page [page] with a layer for each of [overlays], named after it. */
    private fun page(page: Int, vararg overlays: String?, conflict: Boolean = false) =
        WrittenPage(page, overlays.mapIndexed { at, overlay -> WrittenLayer("$page-$at", overlay) }, conflict)

    private fun view() = model.view(Subject.Cited(PDF, "3주차.pdf"))

    private fun ink() = model.session.value!!.ink

    private fun layer(page: Int = 0) = ink().pages.getValue(page).layers.single()

    private fun attempt() = (model.session.value!!.step as Step.Showing).attempt

    @Test
    fun `the overlays of a page come in the order they lie on it`() {
        written.value = listOf(page(2, "a", "b", conflict = true))

        view()

        assertEquals(listOf(file("a"), file("b")), ink().pages.getValue(2).layers.map { it.drawn?.file })
        assertTrue(ink().pages.getValue(2).conflict)
        assertTrue(ink().pages.getValue(2).layers.all { it.missing == null })
    }

    /** "공간 확보" and a purge drop copies; what is still here needs no Hub. */
    @Test
    fun `an overlay on this phone is drawn without asking for it`() {
        held["a"] = file("a")
        written.value = listOf(page(0, "a"))

        view()

        assertEquals(file("a"), layer().drawn?.file)
        assertEquals(emptyList<Any>(), asked)
    }

    @Test
    fun `the page turned to comes before the rest of the document, and that before what is behind`() {
        val first = CompletableDeferred<Unit>()
        answers["p0"] = flow {
            first.await()
            emit(Opened.Ready(file("p0")))
        }
        written.value = listOf(page(0, "p0"), page(1, "p1"), page(20, "p20"), page(30, "p30"))
        view()
        assertEquals(listOf("p0"), asked.map { it.first })

        model.turned(attempt(), 20)
        first.complete(Unit)

        assertEquals(listOf("p0", "p20", "p30", "p1"), asked.map { it.first })
    }

    @Test
    fun `over a metered network only what is on screen comes, and the rest as it is turned to`() {
        metered = true
        written.value = listOf(page(0, "p0"), page(20, "p20"), page(30, "p30"))
        view()
        assertEquals(listOf("p0"), asked.map { it.first })
        assertEquals(Missing.Coming(), layer(20).missing)

        model.turned(attempt(), 20)

        assertEquals(listOf("p0", "p20"), asked.map { it.first })
    }

    @Test
    fun `with no way to the Hub one is asked for and all that wait say so, until the user asks again`() {
        answers["p0"] = flowOf(Opened.Unavailable(Reason.OFFLINE))
        written.value = listOf(page(0, "p0"), page(1, "p1"))
        view()
        assertEquals(listOf("p0"), asked.map { it.first })
        assertEquals(listOf(Missing.Unavailable(Reason.OFFLINE), Missing.Unavailable(Reason.OFFLINE)), listOf(layer(0).missing, layer(1).missing))

        answers.clear()
        model.fetchInk(1)

        assertEquals(listOf(file("p0"), file("p1")), listOf(layer(0).drawn?.file, layer(1).drawn?.file))
    }

    @Test
    fun `an overlay the Hub no longer has keeps no other from coming`() {
        answers["p0"] = flowOf(Opened.Unavailable(Reason.NOT_ON_HUB))
        written.value = listOf(page(0, "p0"), page(1, "p1"))

        view()

        assertEquals(Missing.Unavailable(Reason.NOT_ON_HUB), layer(0).missing)
        assertEquals(file("p1"), layer(1).drawn?.file)
    }

    @Test
    fun `a large overlay over a metered network waits for the user's yes to its page`() {
        for (overlay in listOf("p0", "p1")) answers[overlay] = flowOf(Opened.Large(60_000_000))
        written.value = listOf(page(0, "p0"), page(1, "p1"))
        view()
        assertEquals(Missing.Large(60_000_000), layer(1).missing)

        answers.clear()
        model.fetchInk(1)

        assertEquals("p1" to true, asked.last())
        assertEquals(file("p1"), layer(1).drawn?.file)
        assertEquals(Missing.Large(60_000_000), layer(0).missing)
    }

    @Test
    fun `handwriting that changes while the page is open shows as it was until the Hub drew it anew`() {
        written.value = listOf(page(0, "old"))
        view()

        written.value = listOf(page(0, null))
        assertEquals(file("old"), layer().drawn?.file)
        assertEquals(Missing.NotDrawn, layer().missing)

        written.value = listOf(page(0, "new"))
        assertEquals(file("new"), layer().drawn?.file)
        assertEquals(null, layer().missing)
    }

    @Test
    fun `handwriting purged or erased goes from the page at once, but not while the feed is read again`() {
        written.value = listOf(page(0, "a"))
        view()

        feed.value = FeedRead.AGAIN
        written.value = emptyList()
        assertEquals(file("a"), layer().drawn?.file)

        feed.value = FeedRead.WHOLE
        assertEquals(emptyMap<Int, Ink.Page>(), ink().pages)
    }

    @Test
    fun `an overlay gone before it was drawn is fetched again once, and drawn again`() {
        written.value = listOf(page(0, "a"))
        view()
        val before = layer().drawn

        model.inkLost(file("a"))
        assertEquals(listOf("a", "a"), asked.map { it.first })
        assertEquals(file("a"), layer().drawn?.file)
        assertFalse("the page would not draw it again", before == layer().drawn)

        model.inkLost(file("a"))
        assertEquals(Missing.Unavailable(Reason.CLEARED), layer().missing)
        assertEquals(listOf("a", "a"), asked.map { it.first })
    }

    @Test
    fun `hidden handwriting stays hidden while the document is open, its file fetched again too, and not in the next`() {
        written.value = listOf(page(0, "a"))
        view()

        model.showInk(false)
        model.lost()
        assertTrue(model.session.value?.step is Step.Showing)
        assertFalse(ink().shown)
        assertEquals(file("a"), layer().drawn?.file)

        view()
        assertTrue(ink().shown)
    }

    private companion object {
        const val PDF = "document"
    }
}
