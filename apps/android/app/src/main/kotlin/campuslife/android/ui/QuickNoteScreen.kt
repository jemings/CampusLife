package campuslife.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import campuslife.android.R
import campuslife.android.keys.Act
import campuslife.android.keys.Does

/** The form of "빠른 기록" (#15 decision 6), over home: ready to type in, and kept with one press. */
@Composable
fun QuickNoteScreen(
    state: QuickNoteModel.State,
    onType: (String) -> Unit,
    onSave: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val field = remember { FocusRequester() }
    LaunchedEffect(Unit) { field.requestFocus() }
    Does(Act.SAVE, enabled = state.savable, does = onSave)
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(stringResource(R.string.home_note), style = MaterialTheme.typography.titleMedium)
        DraftField(
            value = state.text,
            onValueChange = onType,
            modifier = Modifier.fillMaxWidth().focusRequester(field).testTag(QUICK_NOTE_TEXT),
            enabled = !state.saving,
            label = { Text(stringResource(R.string.home_note_text)) },
            supportingText = if (state.tooLong) ({ Text(stringResource(R.string.words_too_long)) }) else null,
            minLines = 3,
        )
        if (state.kept == false) Text(stringResource(R.string.capture_failed), color = MaterialTheme.colorScheme.error)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onSave, enabled = state.savable) { Text(stringResource(R.string.item_save)) }
            TextButton(onClick = onClose) { Text(stringResource(R.string.capture_close)) }
        }
    }
}

const val QUICK_NOTE_TEXT = "quick-note-text"
