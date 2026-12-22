package campuslife.android.ui

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.swipeUp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.R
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
        compose.setContent { PdfView(file, onLost = {}, onSave = { saved++ }, open = { throw SecurityException("password") }) }

        eventually { compose.onAllNodesWithText(text(R.string.pdf_locked)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(text(R.string.pdf_locked)).assertIsDisplayed()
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
