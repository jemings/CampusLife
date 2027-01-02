package campuslife.android.ui

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import campuslife.android.R
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val PHOTO_TAG = "photo"

/** What reading a photo came to. */
internal sealed interface Photo {
    /** [cut] when the file ends before the picture does, and what follows is blank. */
    class Shown(val bitmap: Bitmap, val cut: Boolean = false) : Photo

    /** Its file is not there to read. */
    data object Gone : Photo

    data object Unreadable : Photo
}

/**
 * The photo [file] holds, upright as its EXIF says, its size bounded as a page's is before a pixel of it is read: a file
 * may say any size, and 200 MP is one a phone's camera takes.
 */
internal fun photoOf(file: File): Photo = try {
    FileInputStream(file).close()
    var cut = false
    val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
        // A bitmap of the GPU's has a side of its own that it cannot pass, and that is not known here.
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        decoder.setOnPartialImageListener { why ->
            cut = why.error != ImageDecoder.DecodeException.SOURCE_EXCEPTION
            cut
        }
        bitmapSize(PageSize(info.size.width, info.size.height), info.size.width)?.let { (width, height) -> decoder.setTargetSize(width, height) }
    }
    Photo.Shown(bitmap, cut)
} catch (gone: FileNotFoundException) {
    Photo.Gone
} catch (unreadable: IOException) {
    Photo.Unreadable
} catch (unreadable: RuntimeException) {
    Photo.Unreadable
} catch (full: OutOfMemoryError) {
    Photo.Unreadable
}

/**
 * All of a photo in the room there is, named [named], with the zoom of [PdfView] (#179 decisions 6 and 11). A file that is
 * gone calls [onLost]; one that is no picture the phone reads says so and offers another app its [original], and [onSave]. The bitmap is the collector's
 * once nothing shows it, as a frame may still draw it when this leaves.
 */
@Composable
fun PhotoView(file: File, named: String, onLost: () -> Unit, onSave: (() -> Unit)?, modifier: Modifier = Modifier, original: Original? = null) = key(file) {
    val lost by rememberUpdatedState(onLost)
    val photo by produceState<Photo?>(null, file) { value = withContext(Dispatchers.IO) { photoOf(file) } }
    when (val now = photo) {
        null -> Waiting(modifier, R.string.photo_opening)
        Photo.Gone -> {
            LaunchedEffect(file) { lost() }
            Waiting(modifier, R.string.photo_opening)
        }
        Photo.Unreadable -> Unopened(stringResource(R.string.photo_unreadable), onSave, modifier, original)
        is Photo.Shown -> Column(modifier) {
            if (now.cut) Text(stringResource(R.string.photo_cut), color = MaterialTheme.colorScheme.error)
            Whole(now.bitmap, named, Modifier.weight(1f).fillMaxWidth())
        }
    }
}

@Composable
private fun Whole(bitmap: Bitmap, named: String, modifier: Modifier) {
    var zoom by rememberSaveable { mutableFloatStateOf(MIN_ZOOM) }
    val zoomSaid = stringResource(R.string.pdf_zoom, (zoom * 100).roundToInt())
    val sideways = rememberScrollState()
    val onZoom = { change: (Float) -> Float -> zoom = change(zoom) }
    ZoomActs(onZoom)
    BoxWithConstraints(modifier.testTag(PHOTO_TAG).semantics { stateDescription = zoomSaid }.zooms(onZoom).wheels(sideways, onZoom)) {
        val room = Modifier.size(maxWidth * zoom, maxHeight * zoom)
        Box(Modifier.fillMaxSize().horizontalScroll(sideways).verticalScroll(rememberScrollState())) {
            Image(bitmap.asImageBitmap(), named, room, Alignment.Center, ContentScale.Fit)
        }
    }
}
