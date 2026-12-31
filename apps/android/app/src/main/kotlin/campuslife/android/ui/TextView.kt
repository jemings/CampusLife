package campuslife.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import campuslife.android.R
import campuslife.android.data.piecesOf
import campuslife.owner.textOf
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val TEXT_TAG = "text"

/** What reading a text came to. */
internal sealed interface ReadText {
    /** The text in the [pieces] laid out at once, or as much of it as is read when it is [cut]. */
    class Shown(val pieces: List<String>, val cut: Boolean) : ReadText

    /** Its file is not there to read. */
    data object Gone : ReadText

    data object Unreadable : ReadText
}

/** The text [file] holds, no more than its first [most] bytes: a file may be larger than the memory there is. */
internal fun readTextOf(file: File, most: Int = MOST_READ): ReadText = try {
    val bytes = FileInputStream(file).use { from ->
        ByteArray(minOf(from.channel.size(), most.toLong()).toInt()).also { DataInputStream(from).readFully(it) }
    }
    ReadText.Shown(piecesOf(textOf(bytes), PIECE), cut = file.length() > bytes.size)
} catch (gone: FileNotFoundException) {
    ReadText.Gone
} catch (unreadable: IOException) {
    ReadText.Unreadable
}

/**
 * The text of [file] from the piece [at] on, each piece laid out only where it is scrolled to, and [onPiece] hears of each the
 * reader comes to. A file that is gone calls [onLost]; of one too long the beginning shows, and it says so and offers [onSave].
 */
@Composable
internal fun TextView(file: File, at: Int, onPiece: (Int) -> Unit, onLost: () -> Unit, onSave: (() -> Unit)?, modifier: Modifier = Modifier) = key(file) {
    val lost by rememberUpdatedState(onLost)
    val written by produceState<ReadText?>(null, file) { value = withContext(Dispatchers.IO) { readTextOf(file) } }
    when (val now = written) {
        null -> Waiting(modifier, R.string.text_opening)
        ReadText.Gone -> {
            LaunchedEffect(file) { lost() }
            Waiting(modifier, R.string.text_opening)
        }
        ReadText.Unreadable -> Unopened(stringResource(R.string.materials_reason_unread), onSave, modifier)
        is ReadText.Shown -> Pieces(now, at, onPiece, onSave, modifier)
    }
}

@Composable
private fun Pieces(written: ReadText.Shown, at: Int, onPiece: (Int) -> Unit, onSave: (() -> Unit)?, modifier: Modifier) {
    val list = rememberLazyListState(at.coerceIn(0, maxOf(0, written.pieces.size - 1)))
    val told by rememberUpdatedState(onPiece)
    LaunchedEffect(list) { snapshotFlow { list.firstVisibleItemIndex }.collect { told(it) } }
    Column(modifier) {
        if (written.cut) {
            Text(stringResource(R.string.text_cut), color = MaterialTheme.colorScheme.error)
            if (onSave != null) OutlinedButton(onSave) { Text(stringResource(R.string.materials_save)) }
        }
        if (written.pieces.isEmpty()) Text(stringResource(R.string.text_empty))
        LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag(TEXT_TAG), list) { items(written.pieces) { Text(it.removeSuffix("\n")) } }
    }
}

private const val PIECE = 1_000

/** Some hundreds of pages; more of it is for an app made for that. */
private const val MOST_READ = 2 * 1024 * 1024
