package campuslife.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private enum class SettingsPage { SETTINGS, UNNAMED, BACKUP }

/**
 * "설정", and over it the originals no row names, [unnamed], or "데이터 백업", [backup], once their line there is pressed. Coming back
 * from GitHub opens the latter too.
 */
@Composable
internal fun SettingsPages(
    layout: AppLayout,
    model: SettingsModel,
    unnamed: StockModel,
    backup: BackupModel?,
    modifier: Modifier = Modifier,
    viewer: MaterialViewer = PlatformViewer,
) {
    var page by rememberSaveable { mutableStateOf(SettingsPage.SETTINGS) }
    if (backup != null) {
        val arrived by backup.arrived.collectAsStateWithLifecycle()
        LaunchedEffect(arrived) {
            if (arrived) {
                page = SettingsPage.BACKUP
                backup.shown()
            }
        }
    }
    val alone = modifier.besideHinge(layout.hinge)
    val toSettings = { page = SettingsPage.SETTINGS }
    when {
        page == SettingsPage.UNNAMED -> UnnamedList(layout, unnamed, viewer, toSettings)
        page == SettingsPage.BACKUP && backup != null -> BackupScreen(backup, toSettings, alone)
        else -> SettingsScreen(model, alone, backup?.copies?.collectAsStateWithLifecycle()?.value, backup?.let { { page = SettingsPage.BACKUP } }) { page = SettingsPage.UNNAMED }
    }
}
