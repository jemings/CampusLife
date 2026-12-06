package campuslife.android.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import campuslife.android.R
import java.io.Closeable
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * A PDF as a column of its pages (#76 decision 6, the platform fallback): the file is opened once and its descriptor
 * held while the pages show, so a copy deleted meanwhile still reads. A file gone before it opens calls [onLost]; one
 * PdfRenderer cannot read says so. [page] is the page shown first, from 0. Pages render at the column's width, one at
 * a time, and only while on screen.
 */
@Composable
fun PdfView(file: File, modifier: Modifier = Modifier, page: Int = 0, onLost: () -> Unit) {
    val lost by rememberUpdatedState(onLost)
    val opened by produceState<Opening>(Opening.Pending, file) {
        value = withContext(Dispatchers.IO) { Pages.open(file) }
    }
    DisposableEffect(opened) {
        onDispose { (opened as? Opening.Open)?.pages?.close() }
    }
    when (val now = opened) {
        Opening.Pending -> Unit
        Opening.Gone -> LaunchedEffect(file) { lost() }
        Opening.Unreadable -> Text(stringResource(R.string.pdf_unreadable), modifier)
        is Opening.Open -> PageColumn(now.pages, page, modifier)
    }
}

@Composable
private fun PageColumn(pages: Pages, first: Int, modifier: Modifier) {
    val list = rememberLazyListState(initialFirstVisibleItemIndex = first.coerceIn(0, maxOf(0, pages.count - 1)))
    BoxWithConstraints(modifier) {
        val width = with(LocalDensity.current) { maxWidth.roundToPx() }
        LazyColumn(state = list, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(pages.count) { index -> PageImage(pages, index, width) }
        }
    }
}

@Composable
private fun PageImage(pages: Pages, index: Int, width: Int) {
    val description = stringResource(R.string.pdf_page, index + 1)
    val bitmap by produceState<Bitmap?>(null, pages, index, width) {
        value = pages.render(index, width)
    }
    DisposableEffect(bitmap) {
        onDispose { bitmap?.recycle() }
    }
    val shown = bitmap
    if (shown == null) {
        Box(Modifier.fillMaxWidth().aspectRatio(PLACEHOLDER_RATIO))
    } else {
        Image(shown.asImageBitmap(), description, Modifier.fillMaxWidth().aspectRatio(shown.width.toFloat() / shown.height))
    }
}

/** Width over height of a page not drawn yet: A4 upright, the usual lecture handout. */
private const val PLACEHOLDER_RATIO = 210f / 297f

private sealed interface Opening {
    data object Pending : Opening

    data object Gone : Opening

    data object Unreadable : Opening

    data class Open(val pages: Pages) : Opening
}

/** An open PDF: PdfRenderer reads one page at a time, so every use goes through [lock] on one IO thread. */
private class Pages(private val descriptor: ParcelFileDescriptor, private val renderer: PdfRenderer) : Closeable {
    private val lock = Any()
    private var closed = false

    val count: Int = renderer.pageCount

    /** Page [index] drawn [width] pixels wide on white; null once closed. */
    suspend fun render(index: Int, width: Int): Bitmap? = withContext(Dispatchers.IO) {
        synchronized(lock) {
            if (closed || width <= 0) return@synchronized null
            renderer.openPage(index).use { page ->
                val height = maxOf(1, (width.toLong() * page.height / page.width).toInt())
                Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { bitmap ->
                    bitmap.eraseColor(Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                }
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            renderer.close()
            descriptor.close()
        }
    }

    companion object {
        fun open(file: File): Opening {
            val descriptor = try {
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            } catch (gone: FileNotFoundException) {
                return Opening.Gone
            }
            return try {
                Opening.Open(Pages(descriptor, PdfRenderer(descriptor)))
            } catch (unreadable: IOException) {
                descriptor.close()
                Opening.Unreadable
            } catch (locked: SecurityException) {
                descriptor.close()
                Opening.Unreadable
            }
        }
    }
}
