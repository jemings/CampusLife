package campuslife.android.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import campuslife.android.R
import campuslife.android.lectures.Drawing
import java.io.Closeable
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A page's size in PDF points, as its document says it; a broken document may say 0. */
data class PageSize(val width: Int, val height: Int)

/** An open PDF the viewer reads, a document or an overlay. Not safe for two threads at once: [PdfView] calls it from one at a time. */
interface PdfDocument : Closeable {
    val pageCount: Int

    fun pageSize(index: Int): PageSize

    /** Draws page [index] over what [bitmap] holds, scaled to the bitmap's size: the page fills no ground of its own. */
    fun render(index: Int, bitmap: Bitmap)
}

/** The platform's renderer over a file opened read-only; its descriptor stays open until [close]. */
class PlatformPdf private constructor(private val descriptor: ParcelFileDescriptor, private val renderer: PdfRenderer) : PdfDocument {
    override val pageCount: Int get() = renderer.pageCount

    override fun pageSize(index: Int): PageSize = renderer.openPage(index).use { PageSize(it.width, it.height) }

    override fun render(index: Int, bitmap: Bitmap) {
        renderer.openPage(index).use { it.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) }
    }

    override fun close() {
        try {
            renderer.close()
        } finally {
            descriptor.close()
        }
    }

    companion object {
        /**
         * The document [descriptor] is open to, which it closes, also when it throws: SecurityException when a password locks it,
         * and IOException when PdfRenderer cannot read it.
         */
        fun of(descriptor: ParcelFileDescriptor): PdfDocument = try {
            PlatformPdf(descriptor, PdfRenderer(descriptor))
        } catch (unread: Exception) {
            descriptor.close()
            throw unread
        }
    }
}

/** The longest side of a page's bitmap, in pixels. Not measured on a device: #53 looks at a tall page on the Fold8. */
internal const val MAX_PAGE_SIDE = 8_192

/** The most pixels of a page's bitmap: 64 MiB at 4 bytes a pixel, under the 100 MB a Canvas draws. */
internal const val MAX_PAGE_PIXELS = 16_777_216L

internal const val PDF_PAGES_TAG = "pdf-pages"
internal const val PDF_SLIDER_TAG = "pdf-slider"

private const val DOUBLE_TAP_ZOOM = 2f

/** The tallest a page shows, in pixels, so a page far taller than wide still fits a layout's bounds. */
private const val MAX_SHOWN_HEIGHT = 32_000L

/** Width over height of a page not drawn yet: A4 upright, the usual lecture handout. */
private const val PLACEHOLDER_RATIO = 210f / 297f

/**
 * The size of [page]'s bitmap at [width] pixels wide: scaled down, never up, so its longest side is at most
 * [MAX_PAGE_SIDE] and its pixels at most [MAX_PAGE_PIXELS]. Null for a page with no width or height.
 */
internal fun bitmapSize(page: PageSize, width: Int): Pair<Int, Int>? {
    if (page.width <= 0 || page.height <= 0 || width <= 0) return null
    val w = width.toDouble()
    val h = w * page.height / page.width
    val scale = minOf(1.0, MAX_PAGE_SIDE / maxOf(w, h), sqrt(MAX_PAGE_PIXELS / (w * h)))
    return maxOf(1, (w * scale).toInt()) to maxOf(1, (h * scale).toInt())
}

/**
 * A PDF as a column of its pages (#76 decision 6, the platform fallback), with pinch and double-tap zoom, the page it
 * shows of how many, and a slider to move to a page. [open] opens the document; the descriptor it holds stays open
 * while the pages show, so a copy deleted meanwhile still reads, and it is closed whichever way the view goes, even
 * while it still opens. A file that cannot be opened calls [onLost]; one locked by a password, or one the renderer
 * cannot read, says so and offers another app its [original], and [onSave]. [page] is the page shown first, from 0, or [first] of as many pages as there are, and [onPage] hears each page the
 * column moves to. Pages draw one at a time on the document's own dispatcher, only those still on screen when their
 * turn comes, each within [MAX_PAGE_SIDE] and [MAX_PAGE_PIXELS]; a page that cannot be drawn says so and the rest show, and so
 * does one [drawing] is without. When what draws them ends, [onEnded] hears with which page, or null when with none that is known.
 * Nothing is opened for a document whose [drawing] ended, until the user asks for that ([onAgain]).
 * The handwriting [ink] has for a page is drawn over it at the size the page has, so a zoom draws both anew, and what of it is
 * not here is told under the page; its switch leaves the pages alone.
 * Another [file] is another document: it shows its own opening and starts at its [first], never the pages of the one before.
 */
@Composable
fun PdfView(
    file: File,
    modifier: Modifier = Modifier,
    page: Int = 0,
    onLost: () -> Unit,
    onPage: (Int) -> Unit = {},
    onSave: (() -> Unit)? = null,
    first: (pages: Int) -> Int = { page },
    ink: InkView = InkView(),
    original: Original? = null,
    drawing: Drawing = Drawing(),
    onEnded: (page: Int?) -> Unit = {},
    onAgain: () -> Unit = {},
    open: (File) -> PdfDocument = pdfsApart(),
) = key(file) {
    val ended = drawing.ended
    if (ended != null) Died(ended, onSave, modifier, original, onAgain) else DocumentView(file, modifier, first, onLost, onPage, onSave, ink, original, drawing.without, onEnded, onAgain, open)
}

/** Opens each PDF in a process of its own ([RemotePdf]). */
@Composable
private fun pdfsApart(): (File) -> PdfDocument {
    val context = LocalContext.current.applicationContext
    return remember(context) { { file -> RemotePdf.open(context, file) } }
}

@Composable
private fun DocumentView(
    file: File,
    modifier: Modifier,
    first: (pages: Int) -> Int,
    onLost: () -> Unit,
    onPage: (Int) -> Unit,
    onSave: (() -> Unit)?,
    ink: InkView,
    original: Original?,
    without: Set<Int>,
    onEnded: (page: Int?) -> Unit,
    onAgain: () -> Unit,
    open: (File) -> PdfDocument,
) {
    val lost by rememberUpdatedState(onLost)
    val opener by rememberUpdatedState(open)
    val opened by produceState<Opening>(Opening.Pending, file) {
        val held = AtomicReference<Pages?>(null)
        value = Opening.Pending
        try {
            value = withContext(Dispatchers.IO) { opening(file, opener, held, without) }
            awaitCancellation()
        } finally {
            held.get()?.close()
        }
    }
    when (val now = opened) {
        Opening.Pending -> Waiting(modifier)
        Opening.Gone -> {
            LaunchedEffect(file) { lost() }
            Waiting(modifier)
        }
        Opening.Locked -> Unopened(stringResource(R.string.pdf_locked), onSave, modifier, original)
        Opening.Unreadable -> Unopened(stringResource(R.string.pdf_unreadable), onSave, modifier, original)
        Opening.Died -> Ended(Drawing.End(null), onSave, modifier, original, onEnded, onAgain)
        is Opening.Open -> {
            val died by now.pages.died.collectAsState()
            when (val end = died) {
                null -> PageColumn(now, first(now.count), onPage, ink, modifier)
                else -> Ended(end, onSave, modifier, original, onEnded, onAgain)
            }
        }
    }
}

/** Opens [file], to draw it [without] some pages; its [Pages] go into [held] before this returns, so a caller that stops waiting still closes them. */
private fun opening(file: File, open: (File) -> PdfDocument, held: AtomicReference<Pages?>, without: Set<Int>): Opening {
    val document = try {
        open(file)
    } catch (gone: FileNotFoundException) {
        return Opening.Gone
    } catch (locked: SecurityException) {
        return Opening.Locked
    } catch (unreadable: IOException) {
        return Opening.Unreadable
    } catch (died: RendererDied) {
        return Opening.Died
    }
    val pages = Pages(document, open, without)
    held.set(pages)
    return try {
        Opening.Open(pages, document.pageCount)
    } catch (unreadable: RuntimeException) {
        Opening.Unreadable
    }
}

@Composable
internal fun Waiting(modifier: Modifier, said: Int = R.string.pdf_opening) {
    Column(modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        CircularProgressIndicator()
        Text(stringResource(said))
    }
}

@Composable
internal fun Unopened(said: String, onSave: (() -> Unit)?, modifier: Modifier, original: Original? = null) {
    Column(modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(said)
        if (original != null) OpensElsewhere(original)
        if (onSave != null) OutlinedButton(onClick = onSave) { Text(stringResource(R.string.materials_save)) }
    }
}

/** What drew the PDF just came to its [end], and [onEnded] hears it. */
@Composable
private fun Ended(end: Drawing.End, onSave: (() -> Unit)?, modifier: Modifier, original: Original?, onEnded: (page: Int?) -> Unit, onAgain: () -> Unit) {
    val hears by rememberUpdatedState(onEnded)
    LaunchedEffect(end) { hears(end.page) }
    Died(end, onSave, modifier, original, onAgain)
}

/** What drew the PDF ended with it, or with a page. It is tried again only as the user asks, as the file may be what ends it. */
@Composable
private fun Died(end: Drawing.End, onSave: (() -> Unit)?, modifier: Modifier, original: Original?, onAgain: () -> Unit) = Column(modifier) {
    Unopened(if (end.page == null) stringResource(R.string.pdf_died) else stringResource(R.string.pdf_died_at, end.page + 1), onSave, Modifier, original)
    TextButton(onAgain, Modifier.padding(horizontal = 16.dp)) { Text(stringResource(R.string.materials_reopen)) }
}

@Composable
private fun PageColumn(open: Opening.Open, first: Int, onPage: (Int) -> Unit, ink: InkView, modifier: Modifier) {
    val count = open.count
    val list = rememberLazyListState(initialFirstVisibleItemIndex = first.coerceIn(0, maxOf(0, count - 1)))
    val turned by rememberUpdatedState(onPage)
    LaunchedEffect(list) { snapshotFlow { list.firstVisibleItemIndex }.collect { turned(it) } }
    var zoom by rememberSaveable { mutableFloatStateOf(MIN_ZOOM) }
    val zoomSaid = stringResource(R.string.pdf_zoom, (zoom * 100).roundToInt())
    val sideways = rememberScrollState()
    PageActs(list, count)
    val onZoom = { change: (Float) -> Float -> zoom = change(zoom) }
    ZoomActs(onZoom)
    Column(modifier) {
        Position(list, count)
        unknownText(ink.ink)?.let { Text(stringResource(it), Modifier.padding(horizontal = 8.dp)) }
        if (ink.ink.pages.isNotEmpty()) InkSwitch(ink)
        BoxWithConstraints(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .testTag(PDF_PAGES_TAG)
                .semantics { stateDescription = zoomSaid }
                .zooms(onZoom)
                .wheels(sideways, onZoom),
        ) {
            val zoomed = maxWidth * zoom
            val width = with(LocalDensity.current) { zoomed.roundToPx() }
            Box(Modifier.fillMaxSize().horizontalScroll(sideways)) {
                LazyColumn(Modifier.width(zoomed).fillMaxSize(), state = list, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(count) { index -> PageImage(open.pages, index, width, ink) }
                }
            }
        }
    }
}

/** Pinch, of two fingers on the screen or on a touchpad, and double tap: [onZoom] is told how each changes the zoom there is, from 1, all of it shown, to 4. */
internal fun Modifier.zooms(onZoom: ((Float) -> Float) -> Unit): Modifier = this
    .pointerInput(Unit) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val by = event.spread()
                if (by != null) {
                    onZoom { within(it * by) }
                    event.changes.forEach { it.consume() }
                }
            } while (event.changes.any { it.pressed })
        }
    }
    .pointerInput(Unit) { detectTapGestures(onDoubleTap = { onZoom { if (it > MIN_ZOOM) MIN_ZOOM else DOUBLE_TAP_ZOOM } }) }

/**
 * How far two fingers spread; null for one. A touchpad says it itself, where its two fingers are made up, and one that Android takes
 * for a mouse has only the made up ones.
 */
private fun PointerEvent.spread(): Float? = when {
    type == PointerEventType.ScaleStart || type == PointerEventType.ScaleChange || type == PointerEventType.ScaleEnd ->
        changes.fold(1f) { all, each -> each.historical.fold(all * each.scaleFactor) { so, it -> so * it.scaleFactor } }
    changes.count { it.pressed } >= 2 -> calculateZoom()
    else -> null
}

/** "N / M" and, past one page, a slider that moves the column to a page. */
@Composable
private fun Position(list: LazyListState, count: Int) {
    val scope = rememberCoroutineScope()
    val at = list.firstVisibleItemIndex
    val position = stringResource(R.string.pdf_position, at + 1, count)
    val name = stringResource(R.string.pdf_slider)
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(position)
        if (count > 1) {
            Slider(
                value = at.toFloat(),
                onValueChange = { to -> scope.launch { list.scrollToItem(to.roundToInt().coerceIn(0, count - 1)) } },
                valueRange = 0f..(count - 1).toFloat(),
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 8.dp)
                    .testTag(PDF_SLIDER_TAG)
                    .semantics {
                        contentDescription = name
                        stateDescription = position
                    },
            )
        }
    }
}

@Composable
private fun PageImage(pages: Pages, index: Int, width: Int, ink: InkView) {
    val written = ink.ink.told(index, ink.at)
    val description = stringResource(
        when {
            written == null -> R.string.pdf_page
            ink.ink.shown -> R.string.pdf_page_ink
            else -> R.string.pdf_page_ink_hidden
        },
        index + 1,
    )
    val copies = if (ink.ink.shown) written?.layers.orEmpty().mapNotNull { it.drawn } else emptyList()
    val lost by rememberUpdatedState(ink.onLost)
    val drawn by produceState<Drawn>(Drawn.Pending, pages, index, width, copies) {
        val now = pages.render(index, width, copies.map { it.file })
        value = now
        (now as? Drawn.Page)?.gone?.forEach { lost(it) }
    }
    val bitmap = (drawn as? Drawn.Page)?.bitmap
    DisposableEffect(bitmap) {
        onDispose { bitmap?.recycle() }
    }
    val density = LocalDensity.current
    val widthDp = with(density) { width.toDp() }
    when (val now = drawn) {
        Drawn.Pending -> Box(Modifier.width(widthDp).height(widthDp / PLACEHOLDER_RATIO))
        Drawn.Failed -> Text(stringResource(R.string.pdf_page_unreadable, index + 1), Modifier.width(widthDp).padding(16.dp))
        is Drawn.Page -> {
            val shown = (width.toLong() * now.bitmap.height / now.bitmap.width).coerceIn(1L, MAX_SHOWN_HEIGHT).toInt()
            Column(Modifier.width(widthDp)) {
                Image(
                    now.bitmap.asImageBitmap(),
                    description,
                    Modifier.width(widthDp).height(with(density) { shown.toDp() }),
                    contentScale = ContentScale.Fit,
                )
                if (written != null && ink.ink.shown) InkNotes(index, written, now.unread, ink.onFetch)
            }
        }
    }
}

private sealed interface Opening {
    data object Pending : Opening

    data object Gone : Opening

    data object Locked : Opening

    data object Unreadable : Opening

    data object Died : Opening

    class Open(val pages: Pages, val count: Int) : Opening
}

private sealed interface Drawn {
    data object Pending : Drawn

    data object Failed : Drawn

    /** A page with the handwriting there was for it, but for the files [gone] and those that could not be read ([unread]). */
    class Page(val bitmap: Bitmap, val gone: List<File>, val unread: Set<File>) : Drawn
}

/**
 * An open document and the one dispatcher that uses it: renders and the close queue there one at a time, so no thread
 * waits on a lock, a render whose page left the screen is dropped when its turn comes, and [close] returns at once. None of the
 * pages it is [without] is asked for.
 */
private class Pages(private val document: PdfDocument, private val open: (File) -> PdfDocument, private val without: Set<Int>) {
    private val thread = Dispatchers.IO.limitedParallelism(1)
    private val closing = CoroutineScope(SupervisorJob() + thread)

    @Volatile
    private var closed = false

    private val ended = MutableStateFlow<Drawing.End?>(null)

    /** How what draws the document ended, when it did: no page of it draws any more. */
    val died: StateFlow<Drawing.End?> = ended.asStateFlow()

    /**
     * Page [index] drawn [width] pixels wide, within the bitmap bounds, and over it the first page of each of [overlays],
     * the last on top; failed when the page has no size or cannot draw. An overlay is drawn on the page's own bitmap and
     * never on one laid over it: PdfRenderer writes colors a transparent Bitmap reads as brighter than they are, and a
     * highlight would hide the text under it.
     */
    suspend fun render(index: Int, width: Int, overlays: List<File>): Drawn = withContext(thread) {
        try {
            draw(index, width, overlays)
        } catch (gone: RendererDied) {
            // The pages asked for after it fail for the first one's sake.
            ended.compareAndSet(null, Drawing.End(index.takeIf { gone.ofPage }))
            Drawn.Failed
        }
    }

    private suspend fun draw(index: Int, width: Int, overlays: List<File>): Drawn = coroutineScope {
        ensureActive()
        if (closed || index in without) return@coroutineScope Drawn.Failed
        val size = try {
            bitmapSize(document.pageSize(index), width)
        } catch (died: RendererDied) {
            throw died
        } catch (unread: RuntimeException) {
            null
        }
        val (w, h) = size ?: return@coroutineScope Drawn.Failed
        val bitmap = try {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        } catch (full: OutOfMemoryError) {
            return@coroutineScope Drawn.Failed
        }
        try {
            bitmap.eraseColor(Color.WHITE)
            document.render(index, bitmap)
            val gone = mutableListOf<File>()
            val unread = mutableSetOf<File>()
            for (overlay in overlays) {
                ensureActive()
                when (over(overlay, bitmap)) {
                    Over.DRAWN -> Unit
                    Over.GONE -> gone += overlay
                    Over.UNREAD -> unread += overlay
                }
            }
            Drawn.Page(bitmap, gone, unread)
        } catch (died: RendererDied) {
            bitmap.recycle()
            throw died
        } catch (unread: RuntimeException) {
            bitmap.recycle()
            Drawn.Failed
        } catch (full: OutOfMemoryError) {
            bitmap.recycle()
            Drawn.Failed
        }
    }

    private enum class Over { DRAWN, GONE, UNREAD }

    private fun over(overlay: File, bitmap: Bitmap): Over = try {
        open(overlay).use { it.render(0, bitmap) }
        Over.DRAWN
    } catch (gone: FileNotFoundException) {
        Over.GONE
    } catch (unread: IOException) {
        Over.UNREAD
    } catch (unread: RuntimeException) {
        Over.UNREAD
    } catch (full: OutOfMemoryError) {
        Over.UNREAD
    }

    /** Closes the document after the render running now, off the caller's thread. */
    fun close() {
        closing.launch {
            if (closed) return@launch
            closed = true
            document.close()
        }
    }
}
