package campuslife.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import campuslife.android.R
import campuslife.android.backup.LastBackup
import campuslife.android.campus.Campus
import campuslife.android.data.StoreFolder
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Where the user's data is and how safe: no screen lock (decision 12), how the backup stands (#312), databases found damaged, and
 * originals that no row names, which [onUnnamed] lists. [onBackup] opens "데이터 백업", which an app that cannot connect to GitHub lacks.
 */
@Composable
fun SettingsScreen(model: SettingsModel, modifier: Modifier = Modifier, last: LastBackup? = LastBackup.None(hadOne = false), onBackup: (() -> Unit)? = null, onUnnamed: () -> Unit = {}) {
    val state by model.state.collectAsState()
    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (!state.deviceSecure) DeviceNotSecure()
        Heading(R.string.settings_backup)
        when (last) {
            is LastBackup.Made -> {
                if (last.isLate) Text(stringResource(R.string.backup_rows_late), color = MaterialTheme.colorScheme.error)
                Text(stringResource(R.string.backup_rows_last, DATE_AND_TIME.format(Instant.parse(last.backup.at)), last.backup.rows))
            }
            is LastBackup.None -> Text(stringResource(R.string.settings_backup_none))
            is LastBackup.Apart -> Text(stringResource(if (last.isCertain) R.string.settings_backup_apart else R.string.settings_backup_apart_unknown))
            is LastBackup.Unknown -> Text(stringResource(if (last.isLookedFor) R.string.backup_rows_unknown else R.string.backup_rows_unknown_still))
            null -> Unit
        }
        Text(stringResource(if (last == LastBackup.None(hadOne = false)) R.string.settings_only_here else R.string.settings_originals_only_here))
        if (onBackup != null) OutlinedButton(onBackup) { Text(stringResource(R.string.backup_open)) }
        if (state.damaged.isNotEmpty()) {
            Heading(R.string.settings_damaged)
            for (words in damagedWords(state.damaged)) Text(stringResource(words))
            for (each in state.damaged) {
                Text(stringResource(if (each.left) R.string.settings_damaged_at else R.string.settings_gone_at, FOUND_AT.format(each.at)))
            }
        }
        if (state.unnamed > 0) {
            Heading(R.string.settings_unnamed)
            Text(stringResource(R.string.settings_unnamed_count, state.unnamed))
            OutlinedButton(onUnnamed) { Text(stringResource(R.string.settings_unnamed_open)) }
        }
        KeyboardSettings()
    }
}

/** What became of the databases [found] damaged: those that are kept, and those of which nothing was left to keep. */
internal fun damagedWords(found: List<StoreFolder.Damaged>): List<Int> = listOfNotNull(
    R.string.damaged_kept.takeIf { found.any { it.left } },
    R.string.damaged_gone.takeIf { found.any { !it.left } },
)

@Composable
private fun Heading(text: Int) = Text(stringResource(text), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)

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

private val FOUND_AT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of(Campus.DISPLAY_ZONE))
