package campuslife.android.ui

import android.util.Log
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import campuslife.android.R
import campuslife.android.data.beginningOf
import campuslife.android.data.piecesOf
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * [text] as the user wrote or shared it: whole when it is short, and else its beginning and a button for the whole, as one line
 * of text of a hundred thousand characters takes seconds to lay out.
 */
@Composable
internal fun Words(text: String) {
    if (text.length <= AT_ONCE) return Text(text)
    Text(stringResource(R.string.words_beginning, remember(text) { beginningOf(text, AT_ONCE) }))
    WholeButton(R.string.words_whole, text)
}

/** A button named [label] that shows the whole of [text]. */
@Composable
private fun WholeButton(label: Int, text: String) {
    var open by rememberSaveable { mutableStateOf(false) }
    TextButton(onClick = { open = true }) { Text(stringResource(label)) }
    if (open) WholeText(text) { open = false }
}

/** The whole of [text] over the screen, laid out only where it is scrolled to. */
@Composable
internal fun WholeText(text: String, close: () -> Unit) {
    Dialog(close, DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column {
                TextButton(onClick = close) { Text(stringResource(R.string.capture_close)) }
                val pieces = remember(text) { piecesOf(text, AT_ONCE) }
                LazyColumn(Modifier.fillMaxWidth().testTag(WHOLE_TEXT), contentPadding = PaddingValues(16.dp)) {
                    items(pieces) { Text(it.removeSuffix("\n")) }
                }
            }
        }
    }
}

/** What [read] brings of [key], off the main thread: a text, that its original cannot be read, or that there is none. */
private sealed interface Brought {
    data class Here(val text: String?) : Brought

    data object Unreadable : Brought
}

@Composable
private fun brought(key: String, read: (String) -> String?): Brought? = produceState<Brought?>(null, key) {
    value = withContext(Dispatchers.IO) {
        try {
            Brought.Here(read(key))
        } catch (unread: IOException) {
            Log.w("Words", "the original of a text cannot be read", unread)
            Brought.Unreadable
        }
    }
}.value

/** The text another app shared whose original is [sha256], as [read] brings it. */
@Composable
internal fun SharedWords(sha256: String, read: (String) -> String) {
    when (val now = brought(sha256, read)) {
        null -> Unit
        is Brought.Here -> Words(now.text.orEmpty())
        Brought.Unreadable -> Text(stringResource(R.string.words_unreadable), color = MaterialTheme.colorScheme.error)
    }
}

/** What the Capture the Item [itemId] was made of says beyond its body, as [read] brings it; nothing when that is all. */
@Composable
internal fun BeyondBody(itemId: String, read: (String) -> String?) {
    when (val now = brought(itemId, read)) {
        null -> Unit
        is Brought.Here -> now.text?.let { WholeButton(R.string.words_original, it) }
        Brought.Unreadable -> Text(stringResource(R.string.words_unreadable), color = MaterialTheme.colorScheme.error)
    }
}

/** The tag of a whole text shown over the screen. */
const val WHOLE_TEXT = "whole-text"

/** The characters laid out at once. */
private const val AT_ONCE = 1_000
