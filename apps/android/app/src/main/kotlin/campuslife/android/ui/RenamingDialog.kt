package campuslife.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import campuslife.android.R
import campuslife.android.data.EntityRef
import campuslife.android.data.isTooLong
import campuslife.android.keys.Act
import campuslife.android.keys.Does

const val RENAME_FIELD = "rename-field"
const val RENAME_SAVE = "rename-save"

/** What names a lecture or a file; null where nothing is named. The question shows over any screen. */
val LocalRenaming = staticCompositionLocalOf<RenamingModel?> { null }

/** The button that names [of], called [name] now; beside it, that a name half typed waits there. */
@Composable
internal fun Renames(name: String, of: EntityRef, enabled: Boolean = true) {
    val renaming = LocalRenaming.current ?: return
    val asked by renaming.asked.collectAsStateWithLifecycle()
    val named = stringResource(R.string.rename_named, name)
    TextButton({ renaming.ask(of) }, Modifier.semantics { contentDescription = named }, enabled) { Text(stringResource(R.string.rename)) }
    if (asked?.let { it.of == of && !it.isOpen } == true) Waits()
}

/** What [model] asks, over whatever screen shows. */
@Composable
internal fun RenamingDialog(model: RenamingModel) {
    val now by model.asked.collectAsStateWithLifecycle()
    val asked = now?.takeIf { it.isOpen } ?: return
    OfDialog { keys ->
        AlertDialog(
            onDismissRequest = model::setAside,
            modifier = keys,
            title = { Text(stringResource(R.string.rename)) },
            text = {
                Does(Act.SAVE, enabled = asked.isSavable, does = model::save)
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        DraftField(
                            value = asked.typed,
                            onValueChange = model::type,
                            label = { Text(stringResource(R.string.rename_field)) },
                            modifier = Modifier.weight(1f).firstFocus().testTag(RENAME_FIELD),
                            supportingText = if (isTooLong(asked.typed)) ({ Text(stringResource(R.string.words_too_long)) }) else null,
                            singleLine = true,
                        )
                        if (asked.ending.isNotEmpty()) Text(asked.ending)
                    }
                    asked.received?.let { Text(stringResource(R.string.rename_received, it), style = MaterialTheme.typography.bodySmall) }
                    if (asked.failed) {
                        Text(stringResource(R.string.item_failed), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = { TextButton(model::save, Modifier.testTag(RENAME_SAVE), enabled = asked.isSavable) { Text(stringResource(R.string.item_save)) } },
            dismissButton = { TextButton(model::close) { Text(stringResource(R.string.item_cancel)) } },
        )
    }
}
