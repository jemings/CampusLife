package campuslife.android.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContract
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import campuslife.android.R
import campuslife.android.data.MaterialShelf
import campuslife.android.sync.MaterialFiles.Reason
import campuslife.android.ui.MaterialsModel.Purpose
import campuslife.android.ui.MaterialsModel.Session
import campuslife.android.ui.MaterialsModel.Step
import campuslife.android.ui.MaterialsModel.Subject
import campuslife.wire.Material
import java.io.File

/**
 * What the viewer is given: the copy [file], the [page] to show first, or by [first] the one of the pages the document
 * turns out to have, and where it reports the page it moves to
 * ([onPage]), a file gone before it could be read ([onLost]), and the user's wish to save the original ([onSave]). [ink] is
 * the handwriting on its pages.
 */
class Viewing(
    val file: File,
    val page: Int,
    val onPage: (Int) -> Unit,
    val onLost: () -> Unit,
    val first: (pages: Int) -> Int = { page },
    val ink: InkView = InkView(),
    val onSave: () -> Unit,
)

/** The PDF viewer seam. */
typealias MaterialViewer = @Composable (Viewing, Modifier) -> Unit

/** The platform viewer (#76 decision 6 fallback): [PdfView] over android.graphics.pdf.PdfRenderer. */
val PlatformViewer: MaterialViewer = { viewing, modifier ->
    PdfView(viewing.file, modifier, onLost = viewing.onLost, onPage = viewing.onPage, onSave = viewing.onSave, first = viewing.first, ink = viewing.ink)
}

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

/**
 * What a save of [subject] is called and typed as, when the Hub gave no name or type: a shelf file as its original; a
 * cited Blob as the type the cache knows it as, a PDF named after its file with .pdf, and one of no known type as bytes
 * under its name as it is.
 */
internal fun saveRequestOf(subject: Subject, unnamed: String): SaveAs.Request = when (subject) {
    is Subject.Shelved -> SaveAs.Request(
        subject.entry.attachment.originalFilename ?: unnamed,
        subject.entry.attachment.detectedMime ?: subject.entry.attachment.declaredMime ?: OCTETS,
    )
    is Subject.Cited -> when (val type = subject.mediaType) {
        Material.PDF -> SaveAs.Request(asPdf(subject.name ?: unnamed), Material.PDF)
        null -> SaveAs.Request(subject.name ?: unnamed, OCTETS)
        else -> SaveAs.Request(subject.name ?: unnamed, type)
    }
}

/** [name] with the extension .pdf in place of its own. */
private fun asPdf(name: String): String =
    if (name.endsWith(PDF_EXTENSION, ignoreCase = true)) name else name.substringBeforeLast('.') + PDF_EXTENSION

private const val PDF_EXTENSION = ".pdf"

private const val OCTETS = "application/octet-stream"

/**
 * The system's "save as" for an export (#76 decision 6), asked once the original is here: when [session] is choosing.
 * It sits where the screen always composes it, so the answer comes back to it after the process was killed meanwhile,
 * and [MaterialActions.chosen] then writes it: a shelf file's original found on the shelf, a cited Blob by its sha256.
 * The document chosen stays in saved state until its write ends, so a write the process lost with it is written again
 * ("wt") when the screen comes back, rather than leaving a truncated file under its real name.
 */
@Composable
fun MaterialExport(actions: MaterialActions, session: Session?) {
    var exporting by rememberSaveable { mutableStateOf<String?>(null) }
    var writing by rememberSaveable { mutableStateOf<String?>(null) }
    var seen by remember { mutableStateOf(false) }
    var resumed by remember { mutableStateOf(false) }
    val unnamed = stringResource(R.string.materials_unnamed)
    val saveAs = rememberLauncherForActivityResult(SaveAs()) { to ->
        val subject = exporting ?: return@rememberLauncherForActivityResult
        exporting = null
        if (to != null) {
            writing = pendingWrite(subject, to)
            seen = false
            resumed = true
        }
        actions.chosen(subject, to)
    }
    val choosing = session?.takeIf { it.step == Step.Choosing }
    LaunchedEffect(choosing) {
        if (choosing != null && exporting == null) {
            exporting = choosing.subject.key
            saveAs.launch(saveRequestOf(choosing.subject, unnamed))
        }
    }
    val pending = writing
    val ours = session?.takeIf { pending != null && it.purpose == Purpose.Export && it.subject.key == pending.substringBefore('\n') }
    LaunchedEffect(pending, ours?.step) {
        if (pending == null) return@LaunchedEffect
        when {
            ours != null -> {
                seen = true
                if (ours.step !is Step.Fetching && ours.step != Step.Saving) writing = null
            }
            seen -> writing = null
            !resumed -> {
                resumed = true
                actions.chosen(pending.substringBefore('\n'), Uri.parse(pending.substringAfter('\n')))
            }
        }
    }
}

/** The document [to] chosen for the subject whose key is [subject], as saved state holds it until its write ends. */
private fun pendingWrite(subject: String, to: Uri): String = "$subject\n$to"

/**
 * An open (#76 decision 2), beside the list it was opened from or in its place: Back closes it, except while an original is
 * being written, which a close would leave unsaid. [removed] tells that its file is no longer among the Hub's. [onPair] and
 * [onSettings] go to the tabs a reason asks the user to visit.
 */
@Composable
fun MaterialOpen(
    session: Session,
    actions: MaterialActions,
    onPair: () -> Unit,
    onSettings: () -> Unit,
    modifier: Modifier = Modifier,
    viewer: MaterialViewer = PlatformViewer,
    removed: Boolean = false,
    title: String = titleOf(session),
) {
    BackHandler(enabled = session.step != Step.Saving, onBack = actions::close)
    MaterialSessionView(session, actions, onPair, onSettings, modifier, viewer, removed, title)
}

/** What an open is called: its file's name. */
@Composable
private fun titleOf(session: Session): String = session.subject.name ?: stringResource(R.string.materials_unnamed)

/**
 * Each file the Hub has, newest first, with what can be done with it: any original can be saved. The one [open] shows as
 * selected, and while its original is being saved no other takes its place.
 */
@Composable
fun MaterialList(
    entries: List<MaterialShelf.Entry>,
    onView: (MaterialShelf.Entry) -> Unit,
    onSave: (MaterialShelf.Entry) -> Unit,
    modifier: Modifier = Modifier,
    state: LazyListState = rememberLazyListState(),
    open: Session? = null,
) {
    if (entries.isEmpty()) {
        Text(stringResource(R.string.materials_none), modifier)
        return
    }
    LazyColumn(modifier, state, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(entries, key = { it.attachment.id }) { entry -> MaterialRow(entry, entry.material is Material.Opens, onView, onSave, open) }
    }
}

/** A row of [MaterialList]; the app opens it where it is listed when it [opens], with the words [view] and [viewNamed]. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MaterialRow(
    entry: MaterialShelf.Entry,
    opens: Boolean,
    onView: (MaterialShelf.Entry) -> Unit,
    onSave: (MaterialShelf.Entry) -> Unit,
    open: Session?,
    @StringRes view: Int = R.string.materials_open,
    @StringRes viewNamed: Int = R.string.materials_open_named,
) {
    val free = open?.exporting != true
    val name = entry.attachment.originalFilename ?: stringResource(R.string.materials_unnamed)
    val shown = if (entry.attachment.id == open?.subject?.key) {
        Modifier.background(MaterialTheme.colorScheme.secondaryContainer).semantics { selected = true }
    } else {
        Modifier
    }
    Column(Modifier.fillMaxWidth().then(shown), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(name, style = MaterialTheme.typography.bodyLarge)
        val said = if (opens) null else when (entry.material) {
            is Material.Opens -> null
            Material.NoRendition -> R.string.materials_no_rendition
            Material.Unsupported -> R.string.materials_unsupported
            Material.Identifying -> R.string.materials_identifying
        }
        if (said != null) Text(stringResource(said))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (opens) {
                val named = stringResource(viewNamed, name)
                Button(onClick = { onView(entry) }, modifier = Modifier.semantics { contentDescription = named }, enabled = free) {
                    Text(stringResource(view))
                }
            }
            val save = stringResource(R.string.materials_save_named, name)
            OutlinedButton(onClick = { onSave(entry) }, modifier = Modifier.semantics { contentDescription = save }, enabled = free) {
                Text(stringResource(R.string.materials_save))
            }
        }
    }
}

/** One open: how far the Blob came, the viewer, an export's write, or why nothing opened and what to do about it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MaterialSessionView(
    session: Session,
    actions: MaterialActions,
    onPair: () -> Unit,
    onSettings: () -> Unit,
    modifier: Modifier = Modifier,
    viewer: MaterialViewer = PlatformViewer,
    removed: Boolean = false,
    title: String = titleOf(session),
) {
    val context = LocalContext.current
    // The viewer scrolls its own pages in the room there is; what is said instead of it may need more.
    val said = rememberScrollState()
    val room = if (session.step is Step.Showing) Modifier else Modifier.verticalScroll(said)
    Column(modifier.fillMaxSize().then(room).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleSmall)
            if (session.step !is Step.Fetching && session.step !is Step.Large && session.step != Step.Saving) {
                OutlinedButton(onClick = actions::close) { Text(stringResource(R.string.materials_close)) }
            }
        }
        if (removed && session.step != Step.Purged) Text(stringResource(R.string.materials_removed), color = MaterialTheme.colorScheme.error)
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
            is Step.Showing -> key(step.attempt) {
                viewer(
                    Viewing(
                        step.file,
                        session.page,
                        { page -> actions.turned(step.attempt, page) },
                        actions::lost,
                        ink = InkView(session.ink, actions::showInk, actions::inkLost, actions::fetchInk, session.page),
                    ) { actions.export(session.subject) },
                    Modifier.weight(1f).fillMaxWidth(),
                )
            }
            is Step.Unavailable -> Unavailable(step.reason, actions::retry, actions::close, onPair, onSettings)
            is Step.Large -> {
                Text(stringResource(R.string.materials_large, size(context, step.bytes)))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = actions::fetchLarge) { Text(stringResource(R.string.materials_large_fetch)) }
                    OutlinedButton(onClick = actions::close) { Text(stringResource(R.string.materials_cancel)) }
                }
            }
            Step.Choosing -> {
                Text(stringResource(R.string.materials_choosing))
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            Step.Saving -> {
                Text(stringResource(R.string.materials_saving))
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            Step.Saved -> Text(stringResource(R.string.materials_saved))
            Step.Purged -> Text(stringResource(R.string.materials_purged), color = MaterialTheme.colorScheme.error)
            Step.NotSaved -> {
                Text(stringResource(R.string.materials_not_saved), color = MaterialTheme.colorScheme.error)
                Button(onClick = actions::retry) { Text(stringResource(R.string.materials_retry)) }
            }
        }
    }
}

/**
 * What the user can do about [reason]: a fetch their own clearing stopped is not an error. [onClose] leaves what did not
 * open; null where there is nothing to leave it for.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun Unavailable(reason: Reason, onRetry: () -> Unit, onClose: (() -> Unit)?, onPair: () -> Unit, onSettings: () -> Unit) {
    if (reason == Reason.CLEARED) {
        Text(stringResource(R.string.materials_reason_cleared))
        Button(onClick = onRetry) { Text(stringResource(R.string.materials_reopen)) }
        return
    }
    Text(stringResource(R.string.materials_trouble), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.titleSmall)
    Text(stringResource(reasonText(reason)))
    val (label, act) = when (reason) {
        Reason.NOT_PAIRED, Reason.UNAUTHORIZED, Reason.OTHER_HUB -> R.string.materials_to_pairing to onPair
        Reason.OFFLINE, Reason.DAMAGED -> R.string.materials_retry to onRetry
        Reason.NOT_ON_HUB -> R.string.materials_back to onClose
        Reason.NO_ROOM -> R.string.materials_to_settings to onSettings
        Reason.CLEARED -> R.string.materials_reopen to onRetry
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (act != null) Button(onClick = act) { Text(stringResource(label)) }
        if (reason in FIXED_ELSEWHERE) OutlinedButton(onClick = onRetry) { Text(stringResource(R.string.materials_retry)) }
    }
}

/** Reasons the user fixes on another tab: back here, the open can be tried again. */
private val FIXED_ELSEWHERE = setOf(Reason.NOT_PAIRED, Reason.UNAUTHORIZED, Reason.OTHER_HUB, Reason.NO_ROOM)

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
