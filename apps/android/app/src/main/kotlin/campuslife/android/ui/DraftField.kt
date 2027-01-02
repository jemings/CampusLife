package campuslife.android.ui

import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.neverEqualPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.TextFieldValue
import campuslife.android.keys.LocalDoers

/**
 * The app's text field. Its text [value] is its owner's and may outlive it, so it keeps the cursor as the window changes,
 * and begins at the end of a text already there: a field given a String alone begins before it, and typing goes there.
 * [onValueChange] is told each text the user makes, and never one the owner made: not as the cursor moves, nor as the
 * field loses focus or leaves the screen. One that had the focus as it was turned off, while its form is stored, has it again
 * with a keyboard there ([keepsFocus]).
 */
@Composable
fun DraftField(
    value: String,
    onValueChange: (String) -> Unit,
    label: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    supportingText: @Composable (() -> Unit)? = null,
    trailingIcon: @Composable (() -> Unit)? = null,
    singleLine: Boolean = false,
    minLines: Int = 1,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
) {
    // Drawn again after each change, the same one twice included: an owner that refuses it leaves [value] as it was, and
    // only a draw sets [last] back to that.
    var typed by rememberSaveable(stateSaver = cursorIn(value)) {
        mutableStateOf(TextFieldValue(value, TextRange(value.length)), neverEqualPolicy())
    }
    // The last text the owner has: the one drawn, or one it was told since.
    var last by remember { mutableStateOf(value) }
    SideEffect { last = value }
    OutlinedTextField(
        value = typed.copy(annotatedString = remember(value) { drawn(value) }),
        onValueChange = { next ->
            typed = next
            if (next.text != last) {
                last = next.text
                onValueChange(next.text)
            }
        },
        modifier = modifier.keepsFocus(enabled).tellsTyping(),
        enabled = enabled,
        label = label,
        supportingText = supportingText,
        trailingIcon = trailingIcon,
        singleLine = singleLine,
        minLines = minLines,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
    )
}

/** While this text field has the focus, what writes in it is its own and no act's. */
@Composable
internal fun Modifier.tellsTyping(): Modifier {
    val doers = LocalDoers.current
    val field = remember { Any() }
    return onFocusChanged { if (it.isFocused) doers.typesIn(field) else doers.leaves(field) }
}

/** Saves where the cursor is and not the text, which its owner has: a long one is more than the system keeps, and the app dies. */
private fun cursorIn(value: String) = listSaver<TextFieldValue, Int>(
    save = { listOf(it.selection.start, it.selection.end) },
    restore = { (start, end) -> TextFieldValue(value, TextRange(start, end)) },
)

/**
 * [text] with a mark that nothing typed has. The library's field passes over a change that equals what it was given, and a
 * letter typed and deleted before it is drawn again ends in one.
 */
private fun drawn(text: String): AnnotatedString = buildAnnotatedString {
    append(text)
    addStringAnnotation(tag = "drawn", annotation = "", start = 0, end = text.length)
}
