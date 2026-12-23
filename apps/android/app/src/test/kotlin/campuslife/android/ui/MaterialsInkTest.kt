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
import campuslife.android.sync.MaterialFiles.Overlay
import campuslife.android.sync.MaterialFiles.Reason
import campuslife.android.sync.Route
import campuslife.android.ui.Ink.Missing
import campuslife.android.ui.MaterialsModel.Step
import campuslife.android.ui.MaterialsModel.Subject
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
    private val named = MutableStateFlow(true)
    private val routes = MutableStateFlow(WIFI)
    private var opened: Opened? = null
    private var clears = 0L

    /** The overlays asked for, in turn, and those of them that were asked for ahead; what comes of each is a copy of it if not set. */
    private val asked = mutableListOf<String>()
    private val ahead = mutableListOf<String>()
    private val answers = mutableMapOf<String, suspend (ahead: Boolean) -> Overlay>()

    /** The overlays told to be on the screen, in turn. */
    private val seen = mutableListOf<String>()

    @Before
    fun open() {
        store = ModelStore(Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), CampusLifeDatabase::class.java).build())
        val document = folder.newFile("document.pdf")
        model = MaterialsModel(
            MutableStateFlow(emptyList()),
            open = { _, _ -> flowOf(opened ?: Opened.Ready(document)) },
            save = { _, _ -> },
            discard = {},
            scope = store.scope(),
            named = { MaterialShelf.Named(null, null) },
            held = { named },
            moves = MutableStateFlow(0),
            feed = feed,
            ink = InkSource(
                { pdf -> if (pdf == PDF) written else flowOf(emptyList()) },
                held::get,
                seen::add,
                ::fetch,
                clears = { clears },
                routes,
            ),
        )
    }

    /** As MaterialFiles.overlay: after a clear nothing is fetched for a document opened before it, but for a page on the screen. */
    private suspend fun fetch(sha256: String, pdf: String, aheadSince: Long?): Overlay {
        assertEquals(PDF, pdf)
        if (aheadSince != null && aheadSince != clears) return Overlay.Unavailable(Reason.CLEARED)
        asked += sha256
        if (aheadSince != null) ahead += sha256
        return answers[sha256]?.invoke(aheadSince != null) ?: Overlay.Here(file(sha256))
    }

    @After
    fun close() = store.close()

    private fun file(sha256: String) = File(folder.root, sha256)

    /** Page [page] with a layer for each of [overlays], named after it. */
    private fun page(page: Int, vararg overlays: String?, conflict: Boolean = false) =
        WrittenPage(page, overlays.mapIndexed { at, overlay -> WrittenLayer("$page-$at", overlay) }, conflict)

    private fun view(page: Int = 0) = model.view(Subject.Cited(PDF, "3주차.pdf"), page)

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
        answers["p0"] = {
            first.await()
            Overlay.Here(file("p0"))
        }
        written.value = listOf(page(0, "p0"), page(1, "p1"), page(20, "p20"), page(30, "p30"))
        view()
        assertEquals(listOf("p0"), asked)

        model.turned(attempt(), 20)
        first.complete(Unit)

        assertEquals(listOf("p0", "p20", "p30", "p1"), asked)
        assertEquals(listOf("p30", "p1"), ahead)
    }

    @Test
    fun `over a metered network only what is on screen comes, and the rest as it is turned to`() {
        routes.value = MOBILE
        written.value = listOf(page(0, "p0"), page(20, "p20"), page(30, "p30"))
        view()
        assertEquals(listOf("p0"), asked)
        assertEquals(Missing.Coming, layer(20).missing)

        model.turned(attempt(), 20)

        assertEquals(listOf("p0", "p20"), asked)
        assertEquals(emptyList<String>(), ahead)
    }

    @Test
    fun `over a metered network the three pages after the first on screen come too, and no more`() {
        routes.value = MOBILE
        written.value = (0..5).map { page(it, "p$it") }

        view()

        assertEquals(listOf("p0", "p1", "p2", "p3"), asked)
    }

    @Test
    fun `once the network is not metered the rest comes by itself`() {
        routes.value = MOBILE
        written.value = listOf(page(0, "p0"), page(20, "p20"))
        view()
        assertEquals(listOf("p0"), asked)

        routes.value = WIFI

        assertEquals(listOf("p0", "p20"), asked)
        assertEquals(file("p20"), layer(20).drawn?.file)
    }

    @Test
    fun `what found no way to the Hub over a metered network is tried again over the next that is not`() {
        routes.value = MOBILE
        answers["p0"] = { Overlay.Unavailable(Reason.OFFLINE) }
        written.value = listOf(page(0, "p0"))
        view()
        assertEquals(Missing.Unavailable(Reason.OFFLINE), layer().missing)

        answers.clear()
        routes.value = WIFI

        assertEquals(file("p0"), layer().drawn?.file)
    }

    /** The network the fetch began over is gone, whether the next one costs or not, and whether that is told before the failure. */
    @Test
    fun `a fetch cut as the network becomes another keeps no page from coming`() {
        answers["p20"] = {
            routes.value = MOBILE
            Overlay.Unavailable(Reason.OFFLINE)
        }
        written.value = listOf(page(0, "p0"), page(20, "p20"), page(30, "p30"))
        view()
        assertEquals(Missing.Coming, layer(30).missing)

        model.turned(attempt(), 30)

        assertEquals(file("p30"), layer(30).drawn?.file)
    }

    @Test
    fun `a metered network that comes back is tried again, for the page on screen alone`() {
        routes.value = Route(null, metered = true)
        answers["p0"] = { Overlay.Unavailable(Reason.OFFLINE) }
        written.value = listOf(page(0, "p0"), page(20, "p20"))
        view()
        assertEquals(Missing.Unavailable(Reason.OFFLINE), layer(20).missing)

        answers.clear()
        routes.value = MOBILE

        assertEquals(listOf("p0", "p0"), asked)
        assertEquals(file("p0"), layer(0).drawn?.file)
        assertEquals(Missing.Coming, layer(20).missing)
    }

    /** A request to a Hub asleep ends with its timeout, not as its document is closed. */
    @Test
    fun `handwriting on this phone shows though a fetch for the showing before has not ended, and no two run at once`() {
        val ended = CompletableDeferred<Unit>()
        answers["p0"] = {
            withContext(NonCancellable) { ended.await() }
            Overlay.Unavailable(Reason.OFFLINE)
        }
        held["p7"] = file("p7")
        written.value = listOf(page(0, "p0"), page(7, "p7"))
        view()

        view(page = 7)
        try {
            assertEquals(file("p7"), ink().pages[7]?.layers?.single()?.drawn?.file)
            assertEquals(listOf("p0"), asked)
            answers.clear()
        } finally {
            ended.complete(Unit)
        }

        assertEquals(listOf("p0", "p0"), asked)
        assertEquals(file("p0"), layer(0).drawn?.file)
    }

    /** More short pages may show than are counted as on screen, and the last ones cannot be turned to. */
    @Test
    fun `a page whose handwriting is not on its way says why, and comes when the user asks`() {
        routes.value = MOBILE
        written.value = (0..5).map { page(it, "p$it") }
        view()

        assertEquals(Ink.Said(Ink.Extent.NONE, Missing.NotAhead(Ink.Stop.METERED)), ink().told(4, at = 0)?.said())
        assertTrue(ink().told(4, at = 0)!!.fetchable())

        model.fetchInk(4)

        assertEquals(file("p4"), layer(4).drawn?.file)
        assertEquals(listOf("p0", "p1", "p2", "p3", "p4"), asked)
    }

    @Test
    fun `a page the user asked for is told to be coming until it is here`() {
        val sent = CompletableDeferred<Unit>()
        routes.value = MOBILE
        answers["p4"] = {
            sent.await()
            Overlay.Here(file("p4"))
        }
        written.value = (0..5).map { page(it, "p$it") }
        view()

        model.fetchInk(4)

        assertEquals(Missing.Coming, ink().told(4, at = 0)?.said()?.why)
        sent.complete(Unit)
        assertEquals(null, ink().told(4, at = 0)?.said())
    }

    /** A request to a Hub asleep ends with its timeout, not as its document is closed. */
    @Test
    fun `a document opened while the fetch of the one before has not ended knows that the network is metered`() {
        val ended = CompletableDeferred<Unit>()
        answers["p0"] = {
            withContext(NonCancellable) { ended.await() }
            Overlay.Unavailable(Reason.OFFLINE)
        }
        routes.value = MOBILE
        written.value = (0..5).map { page(it, "p$it") }
        view()
        model.close()

        view()
        try {
            assertEquals(Missing.NotAhead(Ink.Stop.METERED), ink().told(4, at = 0)?.said()?.why)
        } finally {
            ended.complete(Unit)
        }
    }

    /** With the pages on the screen here nothing is asked for, so no failure tells that there is no network. */
    @Test
    fun `without a network no page says that the network is metered`() {
        for (page in 0..3) held["p$page"] = file("p$page")
        routes.value = Route(null, metered = true)
        written.value = (0..5).map { page(it, "p$it") }

        view()

        assertEquals(emptyList<String>(), asked)
        assertNotEquals(Missing.NotAhead(Ink.Stop.METERED), ink().told(4, at = 0)?.said()?.why)
        assertNotEquals(Missing.Coming, ink().told(4, at = 0)?.said()?.why)
    }

    @Test
    fun `what the user asked for once is fetched ahead no more when it changes`() {
        routes.value = MOBILE
        written.value = listOf(page(0, "p0"), page(10, "p10"))
        view()
        model.fetchInk(10)
        assertEquals(listOf("p0", "p10"), asked)

        written.value = listOf(page(0, "p0"), page(10, "p10"), page(20, "p20"))
        written.value = listOf(page(0, "p0"), page(10, "new"), page(20, "p20"))

        assertEquals(listOf("p0", "p10"), asked)
    }

    @Test
    fun `what did not come is fetched again as the handwriting changes`() {
        answers["p0"] = { Overlay.Unavailable(Reason.OFFLINE) }
        written.value = listOf(page(0, "p0"))
        view()

        answers.clear()
        written.value = listOf(page(0, "p0"), page(20, "p20"))

        assertEquals(file("p0"), layer(0).drawn?.file)
    }

    /** Its copy goes before all that was opened until then. */
    @Test
    fun `handwriting fetched ahead is told to be seen once its page is on the screen`() {
        written.value = listOf(page(0, "p0"), page(20, "p20"))
        view()
        assertEquals(listOf("p0", "p20"), asked)
        assertEquals(listOf("p0"), seen)

        model.turned(attempt(), 20)

        assertEquals(listOf("p0", "p20"), seen)
    }

    @Test
    fun `fetching starts from the page that is opened`() {
        written.value = listOf(page(0, "p0"), page(20, "p20"), page(30, "p30"))

        view(page = 20)

        assertEquals(listOf("p20", "p30", "p0"), asked)
    }

    /** A page nobody looks at yet takes no other material's place: it says so once it is opened, or fetches its own. */
    @Test
    fun `with no place for more, what is off the screen waits until its page is turned to`() {
        answers["p20"] = { ahead -> if (ahead) Overlay.Unavailable(Reason.NO_ROOM) else Overlay.Here(file("p20")) }
        written.value = listOf(page(0, "p0"), page(20, "p20"), page(30, "p30"))
        view()
        assertEquals(listOf("p0", "p20"), asked)
        assertEquals(listOf(Missing.Coming, Missing.Coming), listOf(layer(20).missing, layer(30).missing))

        model.turned(attempt(), 20)

        assertEquals(listOf("p0", "p20", "p20"), asked)
        assertEquals(listOf("p20"), ahead)
        assertEquals(file("p20"), layer(20).drawn?.file)
    }

    @Test
    fun `what the user cleared does not come back by itself, but for a page turned to`() {
        answers["p0"] = {
            clears++
            Overlay.Unavailable(Reason.CLEARED)
        }
        written.value = listOf(page(0, "p0"), page(1, "p1"), page(20, "p20"), page(30, "p30"))
        view()
        assertEquals(listOf("p0"), asked)
        assertEquals(Missing.Unavailable(Reason.CLEARED), layer(1).missing)

        model.turned(attempt(), 20)

        assertEquals(listOf("p0", "p20"), asked)
        assertEquals(Missing.Coming, layer(30).missing)
    }

    @Test
    fun `after a clear nothing more is fetched ahead for the document, its file fetched again or another page cited too`() {
        written.value = listOf(page(0, "p0"))
        view()

        clears++
        written.value = listOf(page(0, "p0"), page(20, "p20"))
        model.lost()
        view(page = 1)
        assertEquals(emptyList<String>(), ahead)

        model.close()
        view()
        assertEquals(listOf("p20"), ahead)
    }

    /** The clear took nothing of a document that never came. */
    @Test
    fun `a document the user says yes to after a clear has its handwriting fetched ahead`() {
        opened = Opened.Large(60_000_000)
        written.value = listOf(page(0, "p0"), page(20, "p20"))
        view()

        clears++
        opened = null
        model.fetchLarge()

        assertEquals(listOf("p20"), ahead)
        assertEquals(file("p20"), layer(20).drawn?.file)
    }

    @Test
    fun `a document cleared as it showed has nothing fetched ahead, also when it is asked for again`() {
        written.value = listOf(page(0, "p0"))
        view()

        clears++
        opened = Opened.Large(60_000_000)
        model.lost()
        opened = null
        written.value = listOf(page(0, "p0"), page(20, "p20"))
        model.fetchLarge()

        assertTrue(model.session.value?.step is Step.Showing)
        assertEquals(emptyList<String>(), ahead)
    }

    @Test
    fun `with no way to the Hub one is asked for and all that wait say so, until the user asks again`() {
        answers["p0"] = { Overlay.Unavailable(Reason.OFFLINE) }
        written.value = listOf(page(0, "p0"), page(1, "p1"))
        view()
        assertEquals(listOf("p0"), asked)
        assertEquals(listOf(Missing.Unavailable(Reason.OFFLINE), Missing.Unavailable(Reason.OFFLINE)), listOf(layer(0).missing, layer(1).missing))

        answers.clear()
        model.fetchInk(1)

        assertEquals(listOf(file("p0"), file("p1")), listOf(layer(0).drawn?.file, layer(1).drawn?.file))
    }

    /** Short pages may show further down than the pages counted as on screen, and their button is there to press. */
    @Test
    fun `the page the user asks for comes though it is far from the first on screen`() {
        routes.value = MOBILE
        answers["p0"] = { Overlay.Unavailable(Reason.OFFLINE) }
        written.value = listOf(page(0, "p0"), page(9, "p9"), page(10, "p10"))
        view()

        model.fetchInk(10)

        assertEquals(listOf("p0", "p0"), asked)
        answers.clear()
        model.fetchInk(10)
        assertEquals(listOf("p0", "p0", "p0", "p10"), asked)
        assertEquals(Missing.Coming, layer(9).missing)
    }

    @Test
    fun `an overlay the Hub no longer has keeps no other from coming`() {
        answers["p0"] = { Overlay.Unavailable(Reason.NOT_ON_HUB) }
        written.value = listOf(page(0, "p0"), page(1, "p1"))

        view()

        assertEquals(Missing.Unavailable(Reason.NOT_ON_HUB), layer(0).missing)
        assertEquals(file("p1"), layer(1).drawn?.file)
    }

    @Test
    fun `an overlay that is too much for this phone is asked for once, and the page stays as it was`() {
        written.value = listOf(page(0, "old"))
        view()

        answers["huge"] = { Overlay.TooMuch }
        written.value = listOf(page(0, "huge"))
        written.value = listOf(page(0, "huge"), page(1, "p1"))
        model.fetchInk(0)

        assertEquals(listOf("old", "huge", "p1"), asked)
        assertEquals(Missing.TooMuch, layer(0).missing)
        assertEquals(file("old"), layer(0).drawn?.file)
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

    /** A layer's row comes before what the Hub drew of it, as it was written first. */
    @Test
    fun `while the feed is read again, an overlay that is not here yet is no change of the handwriting`() {
        written.value = listOf(page(0, "a"))
        view()

        feed.value = FeedRead.AGAIN
        written.value = listOf(page(0, null))
        assertEquals(null, layer().missing)
        assertEquals(file("a"), layer().drawn?.file)

        feed.value = FeedRead.WHOLE
        assertEquals(Missing.NotDrawn, layer().missing)
        assertEquals(file("a"), layer().drawn?.file)
    }

    @Test
    fun `a document opened while the feed is read again says that its handwriting is not all known`() {
        feed.value = FeedRead.AGAIN
        view()
        assertEquals(FeedRead.AGAIN, ink().read)

        written.value = listOf(page(0, null))
        assertEquals(Missing.Coming, layer().missing)
        assertEquals(emptyList<String>(), asked)

        written.value = listOf(page(0, "a"))
        feed.value = FeedRead.WHOLE
        assertEquals(FeedRead.WHOLE, ink().read)
        assertEquals(file("a"), layer().drawn?.file)
    }

    @Test
    fun `an overlay gone before it was drawn is fetched again once, and drawn again`() {
        written.value = listOf(page(0, "a"))
        view()
        val before = layer().drawn

        model.inkLost(file("a"))
        assertEquals(listOf("a", "a"), asked)
        assertEquals(file("a"), layer().drawn?.file)
        assertFalse("the page would not draw it again", before == layer().drawn)

        model.inkLost(file("a"))
        assertEquals(Missing.Unavailable(Reason.CLEARED), layer().missing)
        assertEquals(listOf("a", "a"), asked)
    }

    @Test
    fun `once the user asked again, a loss is made good by itself once more`() {
        written.value = listOf(page(0, "a"))
        view()
        repeat(2) { model.inkLost(file("a")) }

        model.fetchInk(0)
        model.inkLost(file("a"))

        assertEquals(listOf("a", "a", "a", "a"), asked)
        assertEquals(file("a"), layer().drawn?.file)
    }

    @Test
    fun `of handwriting that changed, the file as it was before is not fetched again once it is gone`() {
        written.value = listOf(page(0, "old"))
        view()
        written.value = listOf(page(0, null))

        model.inkLost(file("old"))

        assertEquals(null, layer().drawn)
        assertEquals(Missing.NotDrawn, layer().missing)
        assertEquals(listOf("old"), asked)
    }

    @Test
    fun `hidden handwriting stays hidden while the document is open, another page of it cited too, and not in the next`() {
        written.value = listOf(page(0, "a"))
        view()

        model.showInk(false)
        model.lost()
        assertTrue(model.session.value?.step is Step.Showing)
        assertFalse(ink().shown)
        assertEquals(file("a"), layer().drawn?.file)

        view(page = 7)
        assertFalse(ink().shown)
        assertEquals(file("a"), layer().drawn?.file)

        model.view(Subject.Cited("another", "4주차.pdf"))
        assertTrue(ink().shown)

        view()
        model.showInk(false)
        model.close()
        view()
        assertTrue(ink().shown)
    }

    @Test
    fun `a document the Hub purged was closed, and shows its handwriting when it is opened again`() {
        view()
        model.showInk(false)
        named.value = false
        assertEquals(Step.Purged, model.session.value?.step)

        named.value = true
        view()

        assertTrue(ink().shown)
    }

    @Test
    fun `a document that could not open and is opened again has its handwriting fetched ahead, and hidden as it was`() {
        written.value = listOf(page(0, "p0"))
        view()
        model.showInk(false)
        clears++
        opened = Opened.Unavailable(Reason.CLEARED)
        model.lost()
        assertEquals(Step.Unavailable(Reason.CLEARED), model.session.value?.step)

        opened = null
        written.value = listOf(page(0, "p0"), page(20, "p20"))
        model.retry()

        assertEquals(listOf("p20"), ahead)
        assertFalse(ink().shown)
    }

    private companion object {
        const val PDF = "document"
        val WIFI = Route("wifi", metered = false)
        val MOBILE = Route("mobile", metered = true)
    }
}
