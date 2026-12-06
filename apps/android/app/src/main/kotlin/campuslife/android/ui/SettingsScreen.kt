package campuslife.android.ui

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import campuslife.android.R
import campuslife.android.data.LocalCleanup
import campuslife.android.settings.LocalSettings

/** Local copies, large uploads, and the screen-lock warning (decisions 8 and 12). */
@Composable
fun SettingsScreen(model: SettingsModel, modifier: Modifier = Modifier) {
    val state by model.state.collectAsState()
    var days by rememberSaveable { mutableStateOf(state.retentionDays.toString()) }
    var editing by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    LaunchedEffect(state.retentionDays) {
        if (days.toIntOrNull() != state.retentionDays) days = state.retentionDays.toString()
    }

    // Kept once the user confirms or leaves the field, not as each digit comes: on the way to 14, a pass must not take
    // 1 for the retention. Less than a day is not taken (#3 PR8 review).
    fun keepDays() {
        val typed = days.toIntOrNull()
        if (typed != null && typed in LocalSettings.MIN_RETENTION_DAYS..LocalSettings.MAX_RETENTION_DAYS) {
            model.setRetentionDays(typed)
        } else {
            days = state.retentionDays.toString()
        }
    }
    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (!state.deviceSecure) DeviceNotSecure()
        OutlinedTextField(
            value = days,
            onValueChange = { days = it },
            modifier = Modifier.fillMaxWidth().onFocusChanged {
                if (editing && !it.isFocused) keepDays()
                editing = it.isFocused
            },
            label = { Text(stringResource(R.string.settings_retention_days)) },
            supportingText = { Text(stringResource(R.string.settings_retention_hint)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(
                onDone = {
                    keepDays()
                    focus.clearFocus()
                },
            ),
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.settings_large_on_metered), Modifier.weight(1f))
            Switch(checked = state.largeBlobsOnMetered, onCheckedChange = model::setLargeBlobsOnMetered)
        }
        if (state.waitingForBackup > 0) Text(stringResource(R.string.settings_waiting_for_backup, state.waitingForBackup))
        OutlinedButton(onClick = model::askToFree) { Text(stringResource(R.string.settings_free)) }
        state.freed?.let { Text(stringResource(R.string.settings_freed, it)) }
        if (state.copiesCleared) Text(stringResource(R.string.settings_copies_cleared))
        OutlinedButton(onClick = model::clearDownloaded) { Text(stringResource(R.string.settings_clear_copies)) }
    }
    state.freeing?.let { FreeDialog(it, model) }
}

/** Decision 12: without a screen lock, file-based encryption does not hold the app's data under the user's credential. */
@Composable
fun DeviceNotSecure(modifier: Modifier = Modifier) {
    Text(
        stringResource(R.string.device_not_secure),
        modifier,
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodyMedium,
    )
}

/** D14: what goes, and that some of it is only on the laptop or only on the previous Hub, before anything goes. */
@Composable
private fun FreeDialog(plan: LocalCleanup.Plan, model: SettingsModel) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = model::cancelFree,
        title = { Text(stringResource(R.string.settings_free)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (plan.files == 0) {
                    Text(stringResource(R.string.settings_free_nothing))
                } else {
                    Text(stringResource(R.string.settings_free_summary, plan.files, Formatter.formatShortFileSize(context, plan.bytes)))
                    if (plan.notBackedUp > 0) Text(stringResource(R.string.settings_free_not_backed_up, plan.notBackedUp))
                    if (plan.previousHubOnly > 0) Text(stringResource(R.string.settings_free_previous_hub, plan.previousHubOnly))
                }
            }
        },
        confirmButton = {
            if (plan.files > 0) TextButton(onClick = model::confirmFree) { Text(stringResource(R.string.settings_free_confirm)) }
        },
        dismissButton = { TextButton(onClick = model::cancelFree) { Text(stringResource(R.string.settings_free_cancel)) } },
    )
}
