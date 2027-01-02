package campuslife.android.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.KeyEvent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import campuslife.android.R
import campuslife.android.keys.Act
import campuslife.android.keys.KeyChord
import campuslife.android.keys.KeyTable
import campuslife.android.keys.LocalDoers

/**
 * What a hardware keyboard does in the app, which the user may change, and where the phone has it switch between Hangul and English
 * (#310 decisions 7 and 13).
 */
@Composable
internal fun KeyboardSettings() {
    var isOpen by rememberSaveable { mutableStateOf(false) }
    Heading(R.string.keyboard_shortcuts)
    Text(stringResource(R.string.keyboard_shortcuts_about))
    TextButton({ isOpen = !isOpen }) { Text(stringResource(if (isOpen) R.string.keyboard_shortcuts_hide else R.string.keyboard_shortcuts_show)) }
    if (isOpen) ShortcutRows()
    Language()
}

/** Every act with its keys as they are now; a press on one changes them. */
@Composable
private fun ShortcutRows() {
    val table by LocalDoers.current.shortcuts.table.collectAsStateWithLifecycle()
    var asked by rememberSaveable { mutableStateOf<Act?>(null) }
    Text(stringResource(R.string.keyboard_shortcuts_how))
    val change = stringResource(R.string.keyboard_shortcuts_change)
    for (act in Act.entries) {
        val pressed = if (act.isFixed) Modifier.semantics(mergeDescendants = true) {} else Modifier.clickable(onClickLabel = change) { asked = act }
        Row(Modifier.fillMaxWidth().then(pressed).heightIn(min = 48.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            Text(stringResource(act.label), Modifier.weight(1f))
            Text(table.keysOf(act).joinToString { it.name }.ifEmpty { stringResource(R.string.keyboard_shortcuts_none) }, Modifier.weight(1f))
        }
    }
    if (table.changes.isNotEmpty()) AllBack(table)
    asked?.let { act -> ShortcutDialog(act) { asked = null } }
}

/** Has every act have its first keys again, in place of those of [table]; a failure is told until this is tried again or anything is stored. */
@Composable
private fun AllBack(table: KeyTable) {
    val shortcuts = LocalDoers.current.shortcuts
    var isAsked by rememberSaveable { mutableStateOf(false) }
    var hasFailed by remember(table) { mutableStateOf(false) }
    OutlinedButton({
        isAsked = true
        hasFailed = false
    }) { Text(stringResource(R.string.keyboard_shortcuts_all_back)) }
    if (hasFailed) Text(stringResource(R.string.keyboard_shortcuts_not_stored), color = MaterialTheme.colorScheme.error)
    if (!isAsked) return
    AppDialog(
        onDismissRequest = { isAsked = false },
        title = { Text(stringResource(R.string.keyboard_shortcuts_all_back)) },
        text = { Text(stringResource(R.string.keyboard_shortcuts_all_back_ask)) },
        confirmButton = {
            TextButton({
                isAsked = false
                hasFailed = !shortcuts.changeBack()
            }) { Text(stringResource(R.string.key_back)) }
        },
        dismissButton = { TextButton({ isAsked = false }) { Text(stringResource(R.string.item_cancel)) } },
    )
}

/** One UI's own shortcut that it names, which the app takes for nothing. */
private val LANGUAGE = KeyChord(KeyEvent.KEYCODE_SPACE, shift = true)

@Composable
private fun Language() {
    val context = LocalContext.current
    var isTold by rememberSaveable { mutableStateOf(false) }
    Heading(R.string.keyboard_language)
    Text(stringResource(R.string.keyboard_language_about, LANGUAGE.name))
    OutlinedButton({
        if (!context.opens(Settings.ACTION_HARD_KEYBOARD_SETTINGS)) {
            isTold = true
            context.opens(Settings.ACTION_SETTINGS)
        }
    }) { Text(stringResource(R.string.keyboard_language_open)) }
    if (isTold) Text(stringResource(R.string.keyboard_language_path))
}

/** Whether the phone has the screen of its settings that [action] names, which then opens. */
private fun Context.opens(action: String): Boolean = try {
    startActivity(Intent(action))
    true
} catch (_: ActivityNotFoundException) {
    false
}

@Composable
private fun Heading(text: Int) = Text(stringResource(text), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
