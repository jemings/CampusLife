package campuslife.android.ui

import android.view.KeyEvent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import campuslife.android.R
import campuslife.android.keys.Act
import campuslife.android.keys.AsksForKey
import campuslife.android.keys.KeyDraft
import campuslife.android.keys.KeyTable
import campuslife.android.keys.LocalDoers
import campuslife.android.keys.Pressed
import campuslife.android.keys.chordOf
import campuslife.android.keys.readOf
import campuslife.android.keys.writtenOf

const val SHORTCUT_SAID = "shortcut-said"

/**
 * Asks for the keys of [act] until they are stored or given up (#310 decision 13): a key pressed takes the place of the one chosen
 * here, and every other part of it is a button. No key does an act meanwhile.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ShortcutDialog(act: Act, onClose: () -> Unit) {
    val shortcuts = LocalDoers.current.shortcuts
    val table by shortcuts.table.collectAsStateWithLifecycle()
    var draft by rememberSaveable(stateSaver = DRAFT) { mutableStateOf(KeyDraft(act, table.keysOf(act))) }
    var hasFailed by remember { mutableStateOf(false) }
    var taken by remember { mutableIntStateOf(0) }
    val save = remember { FocusRequester() }
    fun to(next: KeyDraft) {
        draft = next
        hasFailed = false
    }
    AppDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(act.label)) },
        text = {
            AsksForKey { event ->
                val pressed = Pressed.of(event)
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    if (pressed == Pressed.LEAVES) onClose()
                    if (pressed == Pressed.CHOICE) {
                        to(draft.pressed(chordOf(event)))
                        if (draft.told == null) taken++
                    }
                }
                pressed != Pressed.GOES_ON
            }
            val mode = LocalInputModeManager.current
            LaunchedEffect(taken) {
                // The next key is Enter, which stores it.
                if (taken > 0 && mode.requestInputMode(InputMode.Keyboard)) save.requestFocus()
            }
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val isTyped = hasKeyboard()
                Text(stringResource(if (isTyped) R.string.key_press else R.string.key_press_no_keyboard))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((at, key) in draft.keys.withIndex()) FilterChip(at == draft.at, { to(draft.at(at)) }, { Text(key.name) })
                    if (draft.canAdd) FilterChip(draft.at == draft.keys.size, { to(draft.at(draft.keys.size)) }, { Text(stringResource(R.string.key_add)) })
                }
                Said(draft, table, hasFailed)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton({ to(draft.withoutKey()) }, enabled = draft.at < draft.keys.size) { Text(stringResource(R.string.key_take_away)) }
                    TextButton({ to(draft.back()) }, enabled = draft.keys != act.defaults) { Text(stringResource(R.string.key_back)) }
                }
                if (isTyped) Text(stringResource(R.string.key_never_comes), style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(
                { if (shortcuts.change(act, draft.keys)) onClose() else hasFailed = true },
                Modifier.focusRequester(save),
                enabled = draft.keys != table.keysOf(act),
            ) { Text(stringResource(R.string.item_save)) }
        },
        dismissButton = { TextButton(onClose) { Text(stringResource(R.string.item_cancel)) } },
    )
}

/** What [draft] comes to, which a screen reader tells as it changes. */
@Composable
private fun Said(draft: KeyDraft, table: KeyTable, hasFailed: Boolean) {
    Column(Modifier.testTag(SHORTCUT_SAID).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(if (draft.keys.isEmpty()) stringResource(R.string.key_none_left) else stringResource(R.string.key_now, draft.keys.joinToString { it.name }))
        draft.told?.let { key ->
            val refusal = draft.refusal
            when {
                refusal != null -> Text(stringResource(R.string.key_refused, key.name, stringResource(refusal.why)))
                // One only chosen so far is not the act's yet.
                key in table.keysOf(draft.act) -> Text(stringResource(R.string.key_already, key.name))
            }
        }
        for ((other, left) in table.leftBy(draft.act, draft.keys)) {
            val name = stringResource(other.label)
            Text(stringResource(R.string.key_of_another, (table.keysOf(other) - left.toSet()).joinToString { it.name }, name))
            Text(if (left.isEmpty()) stringResource(R.string.key_other_none, name) else stringResource(R.string.key_other_left, name, left.joinToString { it.name }))
        }
        if (hasFailed) Text(stringResource(R.string.keyboard_shortcuts_not_stored), color = MaterialTheme.colorScheme.error)
    }
}

private val DRAFT = listSaver<KeyDraft, Any>(
    save = { listOf(it.act.name, writtenOf(it.keys), it.at) },
    restore = { (act, keys, at) -> Act.valueOf(act as String).let { KeyDraft(it, readOf(mapOf(act to keys)).getValue(it), at as Int) } },
)
