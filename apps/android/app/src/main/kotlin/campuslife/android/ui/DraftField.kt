package campuslife.android.ui

import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.TextFieldValue

/**
 * The app's text field. Its text [value] is its owner's and may outlive it, so it keeps the cursor as the window changes,
 * and begins at the end of a text already there: a field given a String alone begins before it, and typing goes there.
 * [onValueChange] is told each text the user makes, and never one the owner made: not as the cursor moves, nor as the
 * field loses focus or leaves the screen.
 */
@Composable
fun DraftField(
    value: String,
    onValueChange: (String) -> Unit,
    label: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    supportingText: @Composable (() -> Unit)? = null,
    singleLine: Boolean = false,
    minLines: Int = 1,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
) {
    var typed by remember { mutableStateOf(TextFieldValue(value)) }
    // The last text the owner has: the one drawn, or one it was told since.
    var last by remember { mutableStateOf(value) }
    OutlinedTextField(
        value = typed.copy(text = value),
        onValueChange = { next ->
            typed = if (next.text != last) next.copy(composition = null) else next
            if (next.text != last || !next.selection.collapsed) {
                last = next.text
                onValueChange(next.text)
            }
        },
        modifier = modifier,
        enabled = enabled,
        label = label,
        supportingText = supportingText,
        singleLine = singleLine,
        minLines = minLines,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
    )
}
