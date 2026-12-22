package campuslife.android.ui

import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue

/**
 * The app's text field. Its text [value] is its owner's and may outlive it, so it keeps the cursor as the window changes,
 * and begins at the end of a text already there: a field given a String alone begins before it, and typing goes there.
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
    var typed by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue(value, TextRange(value.length))) }
    OutlinedTextField(
        value = typed.copy(text = value),
        onValueChange = { next ->
            // A cursor moved is no text typed. Before the owner's text is drawn again, [typed] has the latest.
            val changed = next.text != value || next.text != typed.text
            typed = next
            if (changed) onValueChange(next.text)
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
