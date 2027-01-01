package campuslife.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import campuslife.android.R
import campuslife.android.lectures.Playing

/** "설정", and over it the originals no row names, [unnamed], once their line there is pressed. */
@Composable
internal fun SettingsPages(layout: AppLayout, model: SettingsModel, unnamed: StockModel, modifier: Modifier = Modifier, viewer: MaterialViewer = PlatformViewer) {
    var listed by rememberSaveable { mutableStateOf(false) }
    if (listed) UnnamedList(layout, unnamed, viewer) { listed = false } else SettingsScreen(model, modifier.besideHinge(layout.hinge)) { listed = true }
}

/** The originals no row names, each to open, hand to another app or save, and to delete one at a time, never all at once (D53). */
@Composable
private fun UnnamedList(layout: AppLayout, model: StockModel, viewer: MaterialViewer, onBack: () -> Unit) {
    val stock by model.stock.collectAsStateWithLifecycle()
    val open by model.open.collectAsStateWithLifecycle()
    val evidence = model.evidence
    val session by evidence.material.collectAsStateWithLifecycle()
    val heard by evidence.heard.collectAsStateWithLifecycle()
    val refused by evidence.refused.collectAsStateWithLifecycle()
    val removed by evidence.removed.collectAsStateWithLifecycle()
    KeepLit(heard?.playing == Playing.Sounding)
    MaterialExport(evidence, session)
    BackHandler(onBack = onBack)
    val shown = session
    Panes(
        layout,
        detailOpen = shown != null || open != null,
        detailTitle = shown?.let { titleOf(it, open) },
        list = {
            Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onBack) { Text(stringResource(R.string.settings_back)) }
                Text(stringResource(R.string.settings_unnamed_what))
                refused?.let { ToldLine(stringResource(whyOf(it, onLecture = false)), stringResource(R.string.settings_unnamed), evidence::dismissRefused) }
                ThingList(stock, remember(evidence) { evidence.onThing() }, open = shown)
            }
        },
        detail = {
            if (shown == null) {
                Text(stringResource(if (open == null) R.string.capture_none_open else R.string.lectures_finding), Modifier.padding(16.dp))
            } else {
                EvidencePane(shown, open, stock, evidence, viewer, if (removed) stringResource(R.string.materials_removed) else null)
            }
        },
    )
}
