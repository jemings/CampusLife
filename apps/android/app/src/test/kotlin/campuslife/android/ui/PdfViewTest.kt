package campuslife.android.ui

import android.content.Context
import android.graphics.Bitmap
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ScrollWheel
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onChildren
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.pan
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performMultiModalInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.performTrackpadInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.scale
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.R
import campuslife.android.data.FeedRead
import campuslife.android.data.MaterialFiles.Reason
import campuslife.android.keys.Act
import campuslife.android.keys.LocalDoers
import campuslife.android.keys.doers
import campuslife.android.keys.press
import campuslife.android.lectures.Drawing
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** The PDF viewer around its document (#76 PR2): what it does with a file gone, a page it cannot draw, and its fd. */
@RunWith(AndroidJUnit4::class)
class PdfViewTest {
    @get:Rule
    val compose = createComposeRule()

    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val opens = AtomicInteger()
    private val gate = CountDownLatch(1)

    @After
    fun release() = gate.countDown()

    private fun text(id: Int, vararg args: Any): String = context.getString(id, *args)

    private fun pdf(): File = folder.newFile("slides.pdf").apply { writeText("%PDF-1.7") }

    /** A document of [pages], each [PageSize] in points; drawing a page in [failing] throws. */
    private class Document(private val pages: List<PageSize>, private val failing: Set<Int> = emptySet()) : PdfDocument {
        val drawn = CopyOnWriteArrayList<Pair<Int, Pair<Int, Int>>>()
        val closes = AtomicInteger()

        override val pageCount: Int get() = pages.size

        override fun pageSize(index: Int): PageSize = pages[index]

        override fun render(index: Int, bitmap: Bitmap) {
            if (index in failing) throw IllegalStateException("page $index cannot be drawn")
            drawn += index to (bitmap.width to bitmap.height)
        }

        override fun close() {
            closes.incrementAndGet()
        }
    }

    private fun slides(count: Int) = Document(List(count) { PageSize(720, 405) })

    private fun opening(document: Document, held: Boolean = false): (File) -> PdfDocument = {
        opens.incrementAndGet()
        if (held) gate.await(10, TimeUnit.SECONDS)
        document
    }

    @Test
    fun `a file gone before the viewer opens it asks to open again`() {
        var lost = 0
        compose.setContent { PdfView(File(folder.root, "gone.pdf"), onLost = { lost++ }) }

        eventually { lost == 1 }
    }

    @Test
    fun `the pages show, and leaving closes the document once`() {
        val document = slides(3)
        var shown by mutableStateOf(true)
        val file = pdf()
        compose.setContent { if (shown) PdfView(file, onLost = {}, open = opening(document)) }

        eventually { compose.onAllNodesWithContentDescription(text(R.string.pdf_page, 1)).fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { shown = false }

        awaitClose(document)
        assertEquals(1, document.closes.get())
        assertEquals(1, opens.get())
    }

    @Test
    fun `leaving while the document still opens closes it once it has opened`() {
        val document = slides(3)
        var shown by mutableStateOf(true)
        val file = pdf()
        compose.setContent { if (shown) PdfView(file, onLost = {}, open = opening(document, held = true)) }
        eventually { opens.get() == 1 }

        compose.runOnIdle { shown = false }
        gate.countDown()

        awaitClose(document)
        assertEquals(1, document.closes.get())
    }

    @Test
    fun `while the document opens, the viewer says so`() {
        val file = pdf()
        compose.setContent { PdfView(file, onLost = {}, open = opening(slides(1), held = true)) }

        compose.onNodeWithText(text(R.string.pdf_opening)).assertIsDisplayed()
    }

    @Test
    fun `a page with no width says it cannot be drawn, and the others still show`() {
        val document = Document(listOf(PageSize(0, 400), PageSize(720, 405)))
        val file = pdf()
        compose.setContent { PdfView(file, onLost = {}, open = opening(document)) }

        eventually { compose.onAllNodesWithText(text(R.string.pdf_page_unreadable, 1)).fetchSemanticsNodes().isNotEmpty() }
        eventually { compose.onAllNodesWithContentDescription(text(R.string.pdf_page, 2)).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun `a page that fails to draw says so, and the others still show`() {
        val document = Document(listOf(PageSize(720, 405), PageSize(720, 405)), failing = setOf(0))
        val file = pdf()
        compose.setContent { PdfView(file, onLost = {}, open = opening(document)) }

        eventually { compose.onAllNodesWithText(text(R.string.pdf_page_unreadable, 1)).fetchSemanticsNodes().isNotEmpty() }
        eventually { compose.onAllNodesWithContentDescription(text(R.string.pdf_page, 2)).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun `a page far taller than wide is drawn within the bitmap bounds`() {
        val document = Document(listOf(PageSize(100, 100_000)))
        val file = pdf()
        compose.setContent { PdfView(file, onLost = {}, open = opening(document)) }

        eventually { document.drawn.isNotEmpty() }
        val (width, height) = document.drawn.single().second
        assertTrue("$width x $height", maxOf(width, height) <= MAX_PAGE_SIDE)
        assertTrue("$width x $height", width.toLong() * height <= MAX_PAGE_PIXELS)
    }

    @Test
    fun `a PDF locked by a password says so, and its original can be saved`() {
        var saved = 0
        val file = pdf()
        compose.setContent { PdfView(file, onLost = {}, onSave = { saved++ }, original = Original("31".repeat(32), "시험.pdf", listOf("application/pdf")), open = { throw SecurityException("password") }) }

        eventually { compose.onAllNodesWithText(text(R.string.pdf_locked)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(text(R.string.pdf_locked)).assertIsDisplayed()
        compose.onNodeWithContentDescription(text(R.string.other_app_named, "시험.pdf")).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.materials_save)).performClick()

        assertEquals(1, saved)
    }

    @Test
    fun `a PDF the renderer cannot read says so, and its original can be saved`() {
        var saved = 0
        val file = pdf()
        compose.setContent { PdfView(file, onLost = {}, onSave = { saved++ }, open = { throw IOException("not a PDF") }) }

        eventually { compose.onAllNodesWithText(text(R.string.pdf_unreadable)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(text(R.string.pdf_unreadable)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.materials_save)).performClick()

        assertEquals(1, saved)
    }

    private var drawing by mutableStateOf(Drawing())

    /** The viewer with its [drawing] kept outside it, as the open material keeps it. */
    @Composable
    private fun Kept(file: File, modifier: Modifier = Modifier, open: (File) -> PdfDocument) = PdfView(
        file,
        modifier,
        onLost = {},
        drawing = drawing,
        onEnded = { drawing = drawing.after(Drawing.End(it)) },
        onAgain = { drawing = drawing.again() },
        open = open,
    )

    /** Tried again by itself, a file that ends what draws it would do so over and over. */
    @Test
    fun `a PDF that ends what draws it says so, and is opened again only when asked`() {
        val file = pdf()
        val dying = object : PdfDocument by slides(3) {
            override fun render(index: Int, bitmap: Bitmap) = throw RendererDied()
        }
        val answers = ArrayDeque(listOf({ throw RendererDied() }, { dying }, { slides(3) }))
        val told = listOf(text(R.string.pdf_died), text(R.string.pdf_died_at, 1))
        compose.setContent { Kept(file, open = { opens.incrementAndGet(); answers.removeFirst()() }) }

        for (opened in 1..2) {
            eventually { opens.get() == opened && compose.onAllNodesWithText(told[opened - 1]).fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
            assertEquals(opened, opens.get())
            compose.onNodeWithText(text(R.string.materials_reopen)).performClick()
        }

        eventually { compose.onAllNodesWithContentDescription(text(R.string.pdf_page, 2)).fetchSemanticsNodes().isNotEmpty() }
    }

    /** What the system ended, and did not open again, was ended by no page. */
    @Test
    fun `a page asked for as nothing draws any more is not left out of the PDF opened again`() {
        val file = pdf()
        val gone = object : PdfDocument by slides(3) {
            override fun render(index: Int, bitmap: Bitmap) = throw RendererDied(ofPage = false)
        }
        val answers = ArrayDeque(listOf(gone, slides(3)))
        compose.setContent { Kept(file, open = { answers.removeFirst() }) }
        eventually { compose.onAllNodesWithText(text(R.string.pdf_died)).fetchSemanticsNodes().isNotEmpty() }

        compose.onNodeWithText(text(R.string.materials_reopen)).performClick()

        eventually { compose.onAllNodesWithContentDescription(text(R.string.pdf_page, 1)).fetchSemanticsNodes().isNotEmpty() }
    }

    /** The pages on the screen with it wait their turn, and find nothing that draws them. */
    @Test
    fun `the page that ended what draws the PDF is the one named, not those asked for after it`() {
        val file = pdf()
        val ended = CountDownLatch(1)
        val asked = AtomicInteger()
        val dying = object : PdfDocument by slides(4) {
            override fun render(index: Int, bitmap: Bitmap) {
                asked.incrementAndGet()
                if (ended.count > 0) Thread.sleep(500)
                ended.countDown()
                throw RendererDied()
            }
        }
        val answers = ArrayDeque(listOf(dying, slides(4)))
        // So narrow that several pages are on the screen before any has its size.
        compose.setContent { Kept(file, Modifier.width(100.dp), open = { answers.removeFirst() }) }
        eventually { ended.count == 0L && compose.onAllNodesWithText(text(R.string.materials_reopen)).fetchSemanticsNodes().isNotEmpty() }
        assertTrue("one page alone was asked for", asked.get() > 1)

        compose.onNodeWithText(text(R.string.pdf_died_at, 1)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.materials_reopen)).performClick()

        eventually { compose.onAllNodesWithContentDescription(text(R.string.pdf_page, 2)).fetchSemanticsNodes().isNotEmpty() }
    }

    /** Pages 1 and 3 each end what draws them: opened again as the screen offers, the document is without them and not lost. */
    @Test
    fun `a page that ends what draws it is left out as the PDF is opened again, and the others are read`() {
        val file = pdf()
        val again = StateRestorationTester(compose)
        again.setContent {
            Kept(file, open = {
                opens.incrementAndGet()
                object : PdfDocument by slides(4) {
                    override fun render(index: Int, bitmap: Bitmap) {
                        if (index == 0 || index == 2) throw RendererDied()
                    }
                }
            })
        }

        for (page in listOf(1, 3)) {
            eventually { compose.onAllNodesWithText(text(R.string.pdf_died_at, page)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(text(R.string.materials_reopen)).performClick()
        }

        fun left() {
            eventually { compose.onAllNodesWithContentDescription(text(R.string.pdf_page, 2)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag(PDF_PAGES_TAG).assertIsDisplayed()
            compose.onNodeWithText(text(R.string.pdf_page_unreadable, 1)).assertExists()
        }
        left()
        assertEquals(3, opens.get())
        again.emulateSavedInstanceStateRestore()
        left()
    }

    /** Whoever comes back to it did not ask for it again. */
    @Test
    fun `a PDF whose drawing ended opens nothing until the user asks, and then without the page that ended it`() {
        val file = pdf()
        drawing = Drawing().after(Drawing.End(0))
        compose.setContent { Kept(file, open = opening(slides(3))) }

        compose.onNodeWithText(text(R.string.pdf_died_at, 1)).assertIsDisplayed()
        compose.waitForIdle()
        assertEquals(0, opens.get())
        compose.onNodeWithText(text(R.string.materials_reopen)).performClick()

        eventually { compose.onAllNodesWithText(text(R.string.pdf_page_unreadable, 1)).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, opens.get())
    }

    @Test
    fun `a file the renderer is told is gone asks to open again`() {
        var lost = 0
        val file = pdf()
        compose.setContent { PdfView(file, onLost = { lost++ }, open = { throw FileNotFoundException("gone") }) }

        eventually { lost == 1 }
    }

    @Test
    fun `a pinch zooms the pages`() {
        val file = pdf()
        compose.setContent { PdfView(file, onLost = {}, open = opening(slides(3))) }
        eventually { compose.onAllNodesWithContentDescription(text(R.string.pdf_page, 1)).fetchSemanticsNodes().isNotEmpty() }
        val before = zoom()

        compose.onNodeWithTag(PDF_PAGES_TAG).performTouchInput {
            pinch(center - Offset(10f, 0f), center - Offset(120f, 0f), center + Offset(10f, 0f), center + Offset(120f, 0f))
        }

        compose.waitForIdle()
        assertNotEquals(before, zoom())
    }

    /** As by a fold, which makes the activity anew. */
    @Test
    fun `the zoom stays as the screen is made again`() {
        val file = pdf()
        val again = StateRestorationTester(compose)
        again.setContent { PdfView(file, onLost = {}, open = opening(slides(3))) }
        eventually { compose.onAllNodesWithContentDescription(text(R.string.pdf_page, 1)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(PDF_PAGES_TAG).performTouchInput { doubleClick() }
        compose.waitForIdle()

        again.emulateSavedInstanceStateRestore()

        eventually { compose.onAllNodesWithTag(PDF_PAGES_TAG).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(text(R.string.pdf_zoom, 200), zoom())
    }

    @Test
    fun `the slider moves to a page, and the viewer reports it`() {
        val turned = mutableListOf<Int>()
        val file = pdf()
        compose.setContent { PdfView(file, onLost = {}, onPage = { turned += it }, open = opening(slides(10))) }
        eventually { compose.onAllNodesWithText(text(R.string.pdf_position, 1, 10)).fetchSemanticsNodes().isNotEmpty() }

        compose.onNodeWithTag(PDF_SLIDER_TAG).performSemanticsAction(SemanticsActions.SetProgress) { it(4f) }

        eventually { compose.onAllNodesWithText(text(R.string.pdf_position, 5, 10)).fetchSemanticsNodes().isNotEmpty() }
        eventually { turned.lastOrNull() == 4 }
    }

    @Test
    fun `the viewer starts at the page it is given`() {
        val file = pdf()
        compose.setContent { PdfView(file, page = 3, onLost = {}, open = opening(slides(10))) }

        eventually { compose.onAllNodesWithText(text(R.string.pdf_position, 4, 10)).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun `the viewer starts at the page that is told of as many as there are`() {
        val file = pdf()
        compose.setContent { PdfView(file, onLost = {}, first = { pages -> pages - 3 }, open = opening(slides(10))) }

        eventually { compose.onAllNodesWithText(text(R.string.pdf_position, 8, 10)).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun `a page bitmap is scaled down to both bounds, and never up`() {
        assertEquals(320 to 180, bitmapSize(PageSize(720, 405), 320))

        val (w, h) = bitmapSize(PageSize(595, 842), 4_320)!!
        assertTrue("$w x $h", w.toLong() * h <= MAX_PAGE_PIXELS)
        assertTrue("$w x $h", maxOf(w, h) <= MAX_PAGE_SIDE)
        assertTrue("$w x $h scaled down further than the pixel bound needs", w.toLong() * h > MAX_PAGE_PIXELS * 99 / 100)

        val (tw, th) = bitmapSize(PageSize(100, 100_000), 320)!!
        assertTrue("$tw x $th", maxOf(tw, th) <= MAX_PAGE_SIDE)

        assertNull(bitmapSize(PageSize(0, 400), 320))
        assertNull(bitmapSize(PageSize(400, 0), 320))
    }

    @Test
    fun `pages draw one at a time, and the document closes off the main thread, never during a draw`() {
        val inside = AtomicInteger()
        val overlapped = AtomicBoolean(false)
        val drawing = AtomicBoolean(false)
        val closedWhileDrawing = AtomicBoolean(false)
        val closedOn = AtomicReference<Thread?>(null)
        val document = object : PdfDocument {
            override val pageCount = 6

            override fun pageSize(index: Int) = PageSize(720, 405)

            override fun render(index: Int, bitmap: Bitmap) {
                if (inside.incrementAndGet() > 1) overlapped.set(true)
                drawing.set(true)
                Thread.sleep(50)
                drawing.set(false)
                inside.decrementAndGet()
            }

            override fun close() {
                if (drawing.get()) closedWhileDrawing.set(true)
                closedOn.set(Thread.currentThread())
            }
        }
        var shown by mutableStateOf(true)
        val file = pdf()
        compose.setContent { if (shown) PdfView(file, onLost = {}, open = { document }) }
        eventually { compose.onAllNodesWithContentDescription(text(R.string.pdf_page, 1)).fetchSemanticsNodes().isNotEmpty() }
        val main = Thread.currentThread()

        compose.runOnIdle { shown = false }

        eventually { closedOn.get() != null }
        assertFalse("two pages drew at once", overlapped.get())
        assertFalse("the document closed during a draw", closedWhileDrawing.get())
        assertNotEquals(main, closedOn.get())
    }

    @Test
    fun `one finger scrolls the pages, and a double tap zooms`() {
        val file = pdf()
        compose.setContent { PdfView(file, onLost = {}, open = opening(slides(10))) }
        eventually { compose.onAllNodesWithText(text(R.string.pdf_position, 1, 10)).fetchSemanticsNodes().isNotEmpty() }

        compose.onNodeWithTag(PDF_PAGES_TAG).performTouchInput { swipeUp() }
        eventually { compose.onAllNodesWithText(text(R.string.pdf_position, 1, 10)).fetchSemanticsNodes().isEmpty() }

        val before = zoom()
        compose.onNodeWithTag(PDF_PAGES_TAG).performTouchInput { doubleClick() }
        compose.waitForIdle()
        assertNotEquals(before, zoom())
    }

    @Test
    fun `the page slider tells TalkBack the page, not a percentage`() {
        val file = pdf()
        compose.setContent { PdfView(file, page = 12, onLost = {}, open = opening(slides(300))) }
        eventually { compose.onAllNodesWithText(text(R.string.pdf_position, 13, 300)).fetchSemanticsNodes().isNotEmpty() }

        val config = compose.onNodeWithTag(PDF_SLIDER_TAG).fetchSemanticsNode().config

        assertEquals(text(R.string.pdf_position, 13, 300), config.getOrNull(SemanticsProperties.StateDescription))
        assertEquals(listOf(text(R.string.pdf_slider)), config.getOrNull(SemanticsProperties.ContentDescription))
    }

    @Test
    fun `a new file in the same viewer shows its own opening, not the old document`() {
        val first = slides(3)
        val second = slides(3)
        val a = folder.newFile("a.pdf")
        val b = folder.newFile("b.pdf")
        var file by mutableStateOf(a)
        compose.setContent {
            PdfView(file, onLost = {}, open = {
                if (it == b) {
                    gate.await(10, TimeUnit.SECONDS)
                    second
                } else {
                    first
                }
            })
        }
        eventually { compose.onAllNodesWithContentDescription(text(R.string.pdf_page, 1)).fetchSemanticsNodes().isNotEmpty() }

        compose.runOnIdle { file = b }

        eventually { first.closes.get() == 1 }
        compose.onNodeWithText(text(R.string.pdf_opening)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.pdf_position, 1, 3)).assertDoesNotExist()
    }

    /** What was drawn, in turn: the name of each file, and the bitmap it was drawn on. */
    private val drawings = CopyOnWriteArrayList<Pair<String, Bitmap>>()

    /** A file of one page, whose drawing is told in [drawings]. */
    private fun told(name: String): PdfDocument = object : PdfDocument {
        override val pageCount = 1

        override fun pageSize(index: Int) = PageSize(720, 405)

        override fun render(index: Int, bitmap: Bitmap) {
            drawings += name to bitmap
        }

        override fun close() = Unit
    }

    private fun overlay(name: String) = Ink.Layer(name, name, Ink.Copy(File(folder.root, name)), null)

    private fun inkOf(vararg layers: Ink.Layer, conflict: Boolean = false) = Ink(mapOf(0 to Ink.Page(layers.toList(), conflict)))

    /** Shows one page with [ink], whatever [view] does with the switch, a loss and an ask; [open] opens an overlay by its name. */
    private fun showInk(ink: () -> Ink, view: (Ink) -> InkView = { InkView(it) }, open: (String) -> PdfDocument = { told(it) }) {
        val file = pdf()
        compose.setContent { PdfView(file, onLost = {}, ink = view(ink()), open = { if (it == file) told("page") else open(it.name) }) }
    }

    private fun described(id: Int) = compose.onAllNodesWithContentDescription(text(id, 1)).fetchSemanticsNodes().isNotEmpty()

    /** PdfRenderer draws an overlay as the Hub means it only over the page's own pixels (measured on Android 12, 14, 15 and 16). */
    @Test
    fun `handwriting is drawn on the page's own bitmap, after it, the last layer on top`() {
        showInk({ inkOf(overlay("a"), overlay("b")) })
        eventually { described(R.string.pdf_page_ink) }

        assertEquals(listOf("page", "a", "b"), drawings.map { it.first })
        assertEquals(1, drawings.map { System.identityHashCode(it.second) }.toSet().size)
    }

    @Test
    fun `a zoom draws the handwriting anew at the size the page has then`() {
        showInk({ inkOf(overlay("a")) })
        eventually { drawings.size == 2 }

        compose.onNodeWithTag(PDF_PAGES_TAG).performTouchInput { doubleClick() }
        eventually { drawings.size == 4 }

        assertEquals("a", drawings[3].first)
        assertEquals(drawings[2].second.width, drawings[3].second.width)
        assertTrue(drawings[3].second.width > drawings[1].second.width)
    }

    @Test
    fun `the switch leaves the page alone, and TalkBack still hears that it has handwriting`() {
        var ink by mutableStateOf(inkOf(overlay("a")))
        showInk({ ink }, { InkView(it, onShow = { shown -> ink = ink.copy(shown = shown) }) })
        eventually { drawings.size == 2 }

        compose.onNodeWithText(text(R.string.pdf_ink_show, 1)).performClick()

        eventually { described(R.string.pdf_page_ink_hidden) && drawings.size == 3 }
        assertEquals("page", drawings.last().first)
    }

    @Test
    fun `an overlay gone is told of and one that cannot be read is said to be, and the page shows with the rest`() {
        val lost = CopyOnWriteArrayList<File>()
        showInk({ inkOf(overlay("gone"), overlay("broken"), overlay("c")) }, { InkView(it, onLost = { file -> lost += file }) }) {
            when (it) {
                "gone" -> throw FileNotFoundException(it)
                "broken" -> throw IOException(it)
                else -> told(it)
            }
        }

        eventually { compose.onAllNodesWithText(text(R.string.pdf_ink_part_unreadable)).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(listOf(File(folder.root, "gone")), lost.toList())
        assertEquals(listOf("page", "c"), drawings.map { it.first })
        assertTrue(described(R.string.pdf_page_ink))
    }

    @Test
    fun `handwriting that is not on the page is told of, and why`() {
        var layer by mutableStateOf(Ink.Layer("a", null, null, Ink.Missing.NotDrawn))
        val fetched = CopyOnWriteArrayList<Int>()
        showInk({ inkOf(layer) }, { InkView(it, onFetch = { page -> fetched += page }) })
        fun says(said: String) = eventually { compose.onAllNodesWithText(said).fetchSemanticsNodes().isNotEmpty() }

        says(text(R.string.pdf_ink_not_drawn))
        assertTrue(described(R.string.pdf_page_ink))

        compose.runOnIdle { layer = layer.copy(drawn = Ink.Copy(File(folder.root, "before"))) }
        says(text(R.string.pdf_ink_before))

        compose.runOnIdle { layer = Ink.Layer("a", "a", null, Ink.Missing.Coming) }
        says(text(R.string.pdf_ink_coming))

        compose.runOnIdle { layer = layer.copy(missing = Ink.Missing.Unavailable(Reason.NOT_HERE)) }
        says(text(R.string.pdf_ink_unavailable, text(R.string.materials_reason_not_here)))
        compose.onNodeWithText(text(R.string.pdf_ink_fetch, 1)).performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(listOf(0), fetched.toList())

        compose.runOnIdle { layer = layer.copy(missing = Ink.Missing.Unavailable(Reason.CLEARED)) }
        says(text(R.string.pdf_ink_unavailable, text(R.string.pdf_ink_cleared)))

        compose.runOnIdle { layer = layer.copy(missing = Ink.Missing.TooMuch) }
        says(text(R.string.pdf_ink_too_much))
        compose.onNodeWithText(text(R.string.pdf_ink_fetch, 1)).assertDoesNotExist()
    }

    @Test
    fun `a page says one sentence of its handwriting, whatever its layers lack`() {
        val offline = Ink.Missing.Unavailable(Reason.NOT_HERE)
        val reason = text(R.string.materials_reason_not_here)
        fun out(why: Ink.Missing) = Ink.Layer("out", "out", null, why)
        fun old(why: Ink.Missing) = Ink.Layer("old", "new", Ink.Copy(File(folder.root, "old")), why)
        val table = listOf(
            listOf(old(Ink.Missing.NotDrawn)) to text(R.string.pdf_ink_before),
            listOf(old(Ink.Missing.Coming), overlay("a")) to text(R.string.pdf_ink_before),
            listOf(old(offline)) to text(R.string.pdf_ink_before_unavailable, reason),
            listOf(old(Ink.Missing.TooMuch)) to text(R.string.pdf_ink_before_too_much),
            listOf(overlay("a"), out(Ink.Missing.NotDrawn)) to text(R.string.pdf_ink_part_not_drawn),
            listOf(overlay("a"), out(Ink.Missing.Coming)) to text(R.string.pdf_ink_part_coming),
            listOf(old(Ink.Missing.NotDrawn), out(offline)) to text(R.string.pdf_ink_part_unavailable, reason),
            listOf(overlay("a"), out(Ink.Missing.TooMuch)) to text(R.string.pdf_ink_part_too_much),
            listOf(out(Ink.Missing.Coming), out(Ink.Missing.NotDrawn)) to text(R.string.pdf_ink_not_drawn),
            listOf(overlay("broken")) to text(R.string.pdf_ink_unreadable),
        )
        var layers by mutableStateOf(listOf(overlay("a")))
        showInk({ inkOf(*layers.toTypedArray()) }) { if (it == "broken") throw IOException(it) else told(it) }

        for ((state, sentence) in table) {
            compose.runOnIdle { layers = state }
            eventually { compose.onAllNodesWithText(sentence).fetchSemanticsNodes().isNotEmpty() }
            val said = listOf("이 쪽의 필기", "이 쪽에 필기").sumOf { compose.onAllNodesWithText(it, substring = true).fetchSemanticsNodes().size }
            assertEquals("$state", 1, said)
        }
    }

    @Test
    fun `handwriting lies on its own page, and the page beside it says nothing of it`() {
        val file = pdf()
        val pages = slides(3)
        val ink = Ink(mapOf(1 to Ink.Page(listOf(overlay("a")), conflict = false)))
        compose.setContent { PdfView(file, onLost = {}, ink = InkView(ink), open = { if (it == file) pages else told(it.name) }) }
        fun has(id: Int, page: Int) = compose.onAllNodesWithContentDescription(text(id, page)).fetchSemanticsNodes().isNotEmpty()

        eventually { has(R.string.pdf_page, 1) && has(R.string.pdf_page_ink, 2) }
        assertEquals(listOf("a"), drawings.map { it.first })
    }

    @Test
    fun `while the feed is read again the document says that its handwriting is not all known`() {
        var ink by mutableStateOf(Ink(read = FeedRead.AGAIN))
        showInk({ ink })
        eventually { compose.onAllNodesWithText(text(R.string.pdf_ink_again)).fetchSemanticsNodes().isNotEmpty() }

        compose.runOnIdle { ink = Ink() }

        eventually { compose.onAllNodesWithText(text(R.string.pdf_ink_again)).fetchSemanticsNodes().isEmpty() }
    }

    /** A process before may have ended as it read the feed from its start. */
    @Test
    fun `before the feed was read, a document without handwriting here is not taken for one without any`() {
        var ink by mutableStateOf(Ink(read = FeedRead.UNKNOWN))
        showInk({ ink })
        fun told() = compose.onAllNodesWithText(text(R.string.pdf_ink_none_here)).fetchSemanticsNodes().isNotEmpty()
        eventually { told() }

        compose.runOnIdle { ink = inkOf(overlay("a")).copy(read = FeedRead.UNKNOWN) }

        eventually { !told() }
    }

    @Test
    fun `before the feed was read, a document with some handwriting here says that more may come`() {
        var ink by mutableStateOf(inkOf(overlay("a")).copy(read = FeedRead.UNKNOWN))
        showInk({ ink })
        fun told() = compose.onAllNodesWithText(text(R.string.pdf_ink_some_here)).fetchSemanticsNodes().isNotEmpty()
        eventually { told() }

        compose.runOnIdle { ink = ink.copy(read = FeedRead.WHOLE) }

        eventually { !told() }
    }

    @Test
    fun `a page whose handwriting is not fetched ahead says why, with a button for it`() {
        val waiting = inkOf(Ink.Layer("a", "a", null, Ink.Missing.Coming))
        var ink by mutableStateOf(waiting)
        showInk({ ink }, { InkView(it, at = 10) })

        for ((state, why) in listOf(
            waiting.copy(unreached = Ink.Stop.METERED) to R.string.pdf_ink_metered,
            waiting.copy(unreached = Ink.Stop.NO_NETWORK) to R.string.pdf_ink_no_network,
            waiting.copy(ended = Ink.Stop.NO_ROOM) to R.string.pdf_ink_no_place,
            waiting.copy(ended = Ink.Stop.CLEARED) to R.string.pdf_ink_cleared,
        )) {
            compose.runOnIdle { ink = state }
            eventually { compose.onAllNodesWithText(text(R.string.pdf_ink_unavailable, text(why))).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(text(R.string.pdf_ink_fetch, 1)).assertExists()
        }
    }

    @Test
    fun `two versions of a page are said to be on it, and to be chosen on the iPad`() {
        showInk({ inkOf(overlay("a"), overlay("b"), conflict = true) })

        eventually { compose.onAllNodesWithText(text(R.string.pdf_ink_conflict)).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun `a page without handwriting says nothing of it`() {
        val file = pdf()
        compose.setContent { PdfView(file, onLost = {}, open = opening(slides(1))) }

        eventually { described(R.string.pdf_page) }
        compose.onNodeWithText(text(R.string.pdf_ink_show, 0)).assertDoesNotExist()
    }

    private val doers = doers()
    private lateinit var window: View

    /** A PDF of [pages] pages in a window whose keys [doers] has. */
    private fun keyed(pages: Int, page: Int = 0) {
        val file = pdf()
        compose.setContent {
            window = LocalView.current
            CompositionLocalProvider(LocalDoers provides doers) { PdfView(file, page = page, onLost = {}, open = opening(slides(pages))) }
        }
        at(page + 1, pages)
    }

    private fun at(page: Int, of: Int) = eventually { compose.onAllNodesWithText(text(R.string.pdf_position, page, of)).fetchSemanticsNodes().isNotEmpty() }

    private fun press(vararg acts: Act) = acts.forEach { act ->
        compose.runOnIdle { assertTrue(doers.press(act)) }
        compose.waitForIdle()
    }

    @Test
    fun `keys turn the pages one by one, and no further than the first and the last`() {
        keyed(pages = 10)

        press(Act.PAGE_NEXT, Act.PAGE_NEXT)
        at(3, of = 10)
        press(Act.PAGE_PREVIOUS)
        at(2, of = 10)
        press(Act.PAGE_PREVIOUS, Act.PAGE_PREVIOUS)
        at(1, of = 10)
        repeat(12) { press(Act.PAGE_NEXT) }
        compose.onNodeWithContentDescription(text(R.string.pdf_page, 10)).assertExists()
    }

    @Test
    fun `keys zoom in to 400 and out to 100, and back to the size at first`() {
        keyed(pages = 3)

        press(Act.ZOOM_IN)
        assertEquals(text(R.string.pdf_zoom, 125), zoom())
        repeat(9) { press(Act.ZOOM_IN) }
        assertEquals(text(R.string.pdf_zoom, 400), zoom())
        press(Act.ZOOM_OUT)
        assertEquals(text(R.string.pdf_zoom, 320), zoom())
        press(Act.ZOOM_RESET)
        assertEquals(text(R.string.pdf_zoom, 100), zoom())
        press(Act.ZOOM_OUT)
        assertEquals(text(R.string.pdf_zoom, 100), zoom())
    }

    @Test
    fun `a wheel moves the pages, and with Ctrl zooms them within the same bounds`() {
        keyed(pages = 10)

        compose.onNodeWithTag(PDF_PAGES_TAG).performMouseInput {
            moveTo(center)
            scroll(40f)
        }
        compose.waitForIdle()
        eventually { compose.onAllNodesWithText(text(R.string.pdf_position, 1, 10)).fetchSemanticsNodes().isEmpty() }
        assertEquals(text(R.string.pdf_zoom, 100), zoom())
        val before = compose.onNodeWithTag(PDF_PAGES_TAG).onChildren().fetchSemanticsNodes().map { it.boundsInRoot }

        ctrlWheel(-1f)
        val once = zoom()
        assertNotEquals(text(R.string.pdf_zoom, 100), once)
        ctrlWheel(-40f)
        assertEquals(text(R.string.pdf_zoom, 400), zoom())
        ctrlWheel(40f)
        assertEquals(text(R.string.pdf_zoom, 100), zoom())
        assertEquals("the pages stay", before, compose.onNodeWithTag(PDF_PAGES_TAG).onChildren().fetchSemanticsNodes().map { it.boundsInRoot })
    }

    private fun ctrlWheel(ticks: Float) {
        compose.onNodeWithTag(PDF_PAGES_TAG).performMultiModalInput {
            key { keyDown(Key.CtrlLeft) }
            mouse { scroll(ticks) }
            key { keyUp(Key.CtrlLeft) }
        }
        compose.waitForIdle()
    }

    /** How far the pages are to the left of where they begin. */
    private fun aside(): Float = compose.onNodeWithTag(PDF_PAGES_TAG).fetchSemanticsNode().children.first { SemanticsProperties.HorizontalScrollAxisRange in it.config }
        .config[SemanticsProperties.HorizontalScrollAxisRange].value()

    @Test
    fun `zoomed, the pages move sideways by a wheel that turns so and by Shift`() {
        keyed(pages = 3)
        press(Act.ZOOM_IN, Act.ZOOM_IN, Act.ZOOM_IN)
        assertEquals(0f, aside())

        compose.onNodeWithTag(PDF_PAGES_TAG).performMouseInput {
            moveTo(center)
            scroll(1f, ScrollWheel.Horizontal)
        }
        compose.waitForIdle()
        val one = aside()
        assertTrue("$one", one > 0f)
        compose.onNodeWithTag(PDF_PAGES_TAG).performMultiModalInput {
            key { keyDown(Key.ShiftLeft) }
            mouse { scroll(1f) }
            key { keyUp(Key.ShiftLeft) }
        }
        compose.waitForIdle()
        val two = aside()
        assertTrue("$two", two > one)
        at(1, of = 3)
    }

    @Test
    fun `two fingers on a touchpad move the pages on, and sideways when they are zoomed`() {
        keyed(pages = 10)
        press(Act.ZOOM_IN, Act.ZOOM_IN, Act.ZOOM_IN)

        for (by in listOf(Offset(-40f, 0f), Offset(0f, -900f))) {
            compose.onNodeWithTag(PDF_PAGES_TAG).performTrackpadInput {
                moveTo(center)
                pan(by)
            }
            compose.waitForIdle()
        }

        assertTrue("${aside()}", aside() > 0f)
        eventually { compose.onAllNodesWithText(text(R.string.pdf_position, 1, 10)).fetchSemanticsNodes().isEmpty() }
    }

    @Test
    fun `two fingers spread on a touchpad zoom`() {
        keyed(pages = 3)

        compose.onNodeWithTag(PDF_PAGES_TAG).performTrackpadInput {
            moveTo(center)
            scale(1.5f)
        }
        compose.waitForIdle()
        assertEquals(text(R.string.pdf_zoom, 150), zoom())
    }

    /** The system hands on in one event what came since the last frame: each step is how far the fingers spread since the one before. */
    @Test
    fun `steps of two fingers that come in one event zoom by all of them`() {
        keyed(pages = 3)
        val at = compose.onNodeWithTag(PDF_PAGES_TAG).fetchSemanticsNode().boundsInRoot.center
        fun fingers(spread: Float) = Array(2) { finger ->
            MotionEvent.PointerCoords().apply {
                x = at.x + finger * 10
                y = at.y
                pressure = 1f
                if (finger == 0) setAxisValue(MotionEvent.AXIS_GESTURE_PINCH_SCALE_FACTOR, spread)
            }
        }
        val ids = Array(2) { MotionEvent.PointerProperties().apply { id = it; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        fun event(time: Long, action: Int, count: Int, spread: Float) = MotionEvent.obtain(
            0, time, action, count, ids, fingers(spread), 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0, 0, MotionEvent.CLASSIFICATION_PINCH,
        )!!
        val second = MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        val batched = event(20, MotionEvent.ACTION_MOVE, 2, spread = 1.2f).apply { addBatch(28, fingers(spread = 1.25f), 0) }
        assertEquals(1, batched.historySize)

        compose.runOnUiThread {
            for (each in listOf(event(0, MotionEvent.ACTION_DOWN, 1, 1f), event(10, second, 2, 1f), batched)) window.dispatchTouchEvent(each)
        }
        compose.waitForIdle()

        assertEquals(text(R.string.pdf_zoom, 150), zoom())
    }

    @Test
    fun `a double click of a mouse zooms as a double tap does`() {
        keyed(pages = 3)

        compose.onNodeWithTag(PDF_PAGES_TAG).performMouseInput { doubleClick() }
        compose.waitForIdle()
        assertEquals(text(R.string.pdf_zoom, 200), zoom())
    }

    /**
     * Waits up to 10 s by the wall clock for [condition], letting the composition run between looks. The viewer opens,
     * draws and closes on threads of its own, which neither the compose clock nor its idling waits for.
     */
    private fun eventually(condition: () -> Boolean) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition() && System.nanoTime() < until) {
            compose.waitForIdle()
            Thread.sleep(10)
        }
        assertTrue("not within 10 s", condition())
    }

    private fun awaitClose(document: Document) = eventually { document.closes.get() > 0 }

    private fun zoom(): String? = compose.onNodeWithTag(PDF_PAGES_TAG).fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription)
}
