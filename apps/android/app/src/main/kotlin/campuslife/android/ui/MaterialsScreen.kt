package campuslife.android.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import campuslife.android.R
import campuslife.android.data.MaterialShelf
import campuslife.android.sync.MaterialFiles.Reason
import campuslife.android.ui.MaterialsModel.Session
import campuslife.android.ui.MaterialsModel.Step
import campuslife.wire.Material
import java.io.File

/** The PDF viewer seam: shows [File], and calls the second argument when the file is gone before it could be read. */
typealias MaterialViewer = @Composable (File, () -> Unit, Modifier) -> Unit

/** The platform viewer (#76 decision 6 fallback): [PdfView] over android.graphics.pdf.PdfRenderer. */
val PlatformViewer: MaterialViewer = { file, onLost, modifier -> PdfView(file, modifier, onLost = onLost) }

/**
 * Starts a save of an original: the system's "save as" for [SaveAs.Request.name] of [SaveAs.Request.mime] (#76
 * decision 6), with no FileProvider nor storage permission.
 */
class SaveAs : ActivityResultContract<SaveAs.Request, Uri?>() {
    data class Request(val name: String, val mime: String)

    override fun createIntent(context: Context, input: Request): Intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
        .addCategory(Intent.CATEGORY_OPENABLE)
        .setType(input.mime)
        .putExtra(Intent.EXTRA_TITLE, input.name)

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? = intent?.data
}

/** What a save of [entry] is called and typed as, when the Hub gave no name or type. */
internal fun saveRequestOf(entry: MaterialShelf.Entry, unnamed: String): SaveAs.Request = SaveAs.Request(
    entry.attachment.originalFilename ?: unnamed,
    entry.attachment.detectedMime ?: entry.attachment.declaredMime ?: OCTETS,
)

private const val OCTETS = "application/octet-stream"

/**
 * "Hub의 자료" (#76 decision 2): the list, and while an open runs, that open in place of the list. [onPair] and
 * [onSettings] go to the tabs a reason asks the user to visit.
 */
@Composable
fun MaterialsSection(
    model: MaterialsModel,
    session: Session?,
    entries: List<MaterialShelf.Entry>,
    onPair: () -> Unit,
    onSettings: () -> Unit,
    modifier: Modifier = Modifier,
    viewer: MaterialViewer = PlatformViewer,
) {
    var saving by rememberSaveable { mutableStateOf<String?>(null) }
    val unnamed = stringResource(R.string.materials_unnamed)
    val saveAs = rememberLauncherForActivityResult(SaveAs()) { to ->
        val entry = entries.firstOrNull { it.attachment.id == saving }
        saving = null
        if (to != null && entry != null) model.save(entry, to)
    }
    if (session != null) {
        BackHandler(onBack = model::close)
        MaterialSessionView(session, model, onPair, onSettings, modifier, viewer)
        return
    }
    MaterialList(
        entries,
        onView = model::view,
        onSave = { entry ->
            saving = entry.attachment.id
            saveAs.launch(saveRequestOf(entry, unnamed))
        },
        modifier = modifier,
    )
}

/** Each file the Hub has, newest first, with what can be done with it. */
@Composable
fun MaterialList(
    entries: List<MaterialShelf.Entry>,
    onView: (MaterialShelf.Entry) -> Unit,
    onSave: (MaterialShelf.Entry) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (entries.isEmpty()) {
        Text(stringResource(R.string.materials_none), modifier)
        return
    }
    LazyColumn(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(entries, key = { it.attachment.id }) { entry ->
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(entry.attachment.originalFilename ?: stringResource(R.string.materials_unnamed), style = MaterialTheme.typography.bodyLarge)
                when (entry.material) {
                    is Material.Opens -> Button(onClick = { onView(entry) }) { Text(stringResource(R.string.materials_open)) }
                    Material.NoRendition -> Saveable(R.string.materials_no_rendition) { onSave(entry) }
                    Material.Unsupported -> Saveable(R.string.materials_unsupported) { onSave(entry) }
                    Material.Identifying -> Text(stringResource(R.string.materials_identifying))
                }
            }
        }
    }
}

@Composable
private fun Saveable(said: Int, onSave: () -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(said), Modifier.weight(1f))
        OutlinedButton(onClick = onSave) { Text(stringResource(R.string.materials_save)) }
    }
}

/** One open: how far the Blob came, the viewer, or why nothing opened and what the user can do about it. */
@Composable
fun MaterialSessionView(
    session: Session,
    actions: MaterialActions,
    onPair: () -> Unit,
    onSettings: () -> Unit,
    modifier: Modifier = Modifier,
    viewer: MaterialViewer = PlatformViewer,
) {
    val context = LocalContext.current
    val name = session.entry.attachment.originalFilename ?: stringResource(R.string.materials_unnamed)
    Column(modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            if (session.step !is Step.Fetching && session.step !is Step.Large) {
                OutlinedButton(onClick = actions::close) { Text(stringResource(R.string.materials_close)) }
            }
        }
        when (val step = session.step) {
            is Step.Fetching -> {
                val progress = step.progress
                if (progress == null || progress.of <= 0) {
                    Text(stringResource(R.string.materials_fetching_start))
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                } else {
                    Text(stringResource(R.string.materials_fetching, size(context, progress.bytes), size(context, progress.of)))
                    LinearProgressIndicator(progress = { progress.bytes.toFloat() / progress.of }, modifier = Modifier.fillMaxWidth())
                }
                OutlinedButton(onClick = actions::close) { Text(stringResource(R.string.materials_cancel)) }
            }
            is Step.Showing -> viewer(step.file, actions::lost, Modifier.weight(1f).fillMaxWidth())
            is Step.Unavailable -> Unavailable(step.reason, actions, onPair, onSettings)
            is Step.Large -> {
                Text(stringResource(R.string.materials_large, size(context, step.bytes)))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = actions::fetchLarge) { Text(stringResource(R.string.materials_large_fetch)) }
                    OutlinedButton(onClick = actions::close) { Text(stringResource(R.string.materials_cancel)) }
                }
            }
            Step.Saved -> Text(stringResource(R.string.materials_saved))
            Step.NotSaved -> {
                Text(stringResource(R.string.materials_not_saved), color = MaterialTheme.colorScheme.error)
                Button(onClick = actions::retry) { Text(stringResource(R.string.materials_retry)) }
            }
        }
    }
}

/** What the user can do about [reason]: a fetch their own clearing stopped is not an error. */
@Composable
private fun Unavailable(reason: Reason, actions: MaterialActions, onPair: () -> Unit, onSettings: () -> Unit) {
    if (reason == Reason.CLEARED) {
        Text(stringResource(R.string.materials_reason_cleared))
        Button(onClick = actions::retry) { Text(stringResource(R.string.materials_reopen)) }
        return
    }
    Text(stringResource(R.string.materials_trouble), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.titleSmall)
    Text(stringResource(reasonText(reason)))
    val (label, act) = when (reason) {
        Reason.NOT_PAIRED, Reason.UNAUTHORIZED, Reason.OTHER_HUB -> R.string.materials_to_pairing to onPair
        Reason.DAMAGED -> R.string.materials_retry to actions::retry
        Reason.OFFLINE, Reason.NOT_ON_HUB -> R.string.materials_back to actions::close
        Reason.NO_ROOM -> R.string.materials_to_settings to onSettings
        Reason.CLEARED -> R.string.materials_reopen to actions::retry
    }
    Button(onClick = act) { Text(stringResource(label)) }
}

/** What the screen says of [reason]. */
internal fun reasonText(reason: Reason): Int = when (reason) {
    Reason.NOT_PAIRED -> R.string.materials_reason_not_paired
    Reason.OFFLINE -> R.string.materials_reason_offline
    Reason.NOT_ON_HUB -> R.string.materials_reason_not_on_hub
    Reason.UNAUTHORIZED -> R.string.materials_reason_unauthorized
    Reason.OTHER_HUB -> R.string.materials_reason_other_hub
    Reason.DAMAGED -> R.string.materials_reason_damaged
    Reason.NO_ROOM -> R.string.materials_reason_no_room
    Reason.CLEARED -> R.string.materials_reason_cleared
}

private fun size(context: Context, bytes: Long): String = Formatter.formatShortFileSize(context, bytes)
