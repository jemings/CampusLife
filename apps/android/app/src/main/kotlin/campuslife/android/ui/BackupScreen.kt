package campuslife.android.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import campuslife.android.R
import campuslife.android.github.GitHubUrl
import kotlinx.coroutines.delay

/** "데이터 백업" over the settings (#312): GitHub's connection, the repository and how the backup to it stands. */
@Composable
fun BackupScreen(model: BackupModel, onBack: () -> Unit, modifier: Modifier = Modifier, onRestore: () -> Unit = {}) {
    val state by model.state.collectAsStateWithLifecycle()
    val copies by model.copies.collectAsStateWithLifecycle()
    var sought by rememberSaveable { mutableStateOf("") }
    val context = LocalContext.current
    BackHandler(onBack = onBack)
    // What the backup found of the repository is asked of GitHub for the screen too.
    LifecycleResumeEffect(model, copies?.foundUnfit) {
        model.look()
        onPauseOrDispose { model.unseen() }
    }
    // Only from the front: the app may not open a page over what the user went to meanwhile.
    LifecycleResumeEffect(state.page) {
        state.page?.let { model.opened(noBrowser = !context.openInBrowser(it)) }
        onPauseOrDispose {}
    }
    val parts = partsOf(state, copies, waitsInVain(state is BackupState.AtGitHub), sought)
    val onPress = { press: Press ->
        when (press) {
            is Press.Of -> press.does(model)
            is Press.GoOn -> model.goOnFrom(press.commit)
            is Press.Open -> model.opened(noBrowser = !context.openInBrowser(press.page))
            Press.ToRestore -> onRestore()
            is Press.Restoring, is Press.Restore, is Press.BringBack -> error("no press of this screen: $press")
        }
    }
    LazyColumn(
        modifier.fillMaxSize().testTag(BACKUP_LIST),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item("back") { TextButton(onBack) { Text(stringResource(R.string.backup_back)) } }
        item("title") { Title(R.string.backup_title) }
        items(parts, key = ::keyOf) { part ->
            when (part) {
                is Part.Title, is Part.Line, is Part.Spoken, is Part.Button, is Part.Choice, is Part.Progress -> PartRead(part, onPress)
                is Part.End -> End(part.what, model::disconnect)
                is Part.Search -> DraftField(
                    part.sought,
                    { sought = it },
                    { Text(stringResource(R.string.backup_search)) },
                    Modifier.fillMaxWidth().testTag(BACKUP_SEARCH),
                    singleLine = true,
                )
                is Part.Row -> RepositoryRow(part) { model.choose(part.found) }
                is Part.NameField -> DraftField(
                    part.name,
                    model::rename,
                    { Text(stringResource(R.string.backup_make_name)) },
                    Modifier.fillMaxWidth().testTag(BACKUP_NAME),
                    supportingText = { Text(stringResource(R.string.backup_make_name_rule)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { if (part.makes) model.make() }),
                )
            }
        }
    }
}

/** A [part] that is of no one screen. */
@Composable
internal fun PartRead(part: Part, onPress: (Press) -> Unit) = when (part) {
    is Part.Title -> Title(part.text)
    is Part.Line -> Line(part)
    is Part.Spoken -> Spoken(part)
    is Part.Button -> Pressed(part, onPress)
    is Part.Choice -> Chosen(part, onPress)
    is Part.Progress -> if (part.share == null) LinearProgressIndicator(Modifier.fillMaxWidth()) else LinearProgressIndicator({ part.share }, Modifier.fillMaxWidth())
    is Part.End, is Part.Search, is Part.Row, is Part.NameField -> error("it is of its screen alone: $part")
}

/** What a part is the same by while the state changes, so that a field keeps its cursor. */
internal fun keyOf(part: Part): String = when (part) {
    is Part.Title -> "title-${part.text}"
    is Part.Line -> "line-${part.words.id}"
    is Part.Spoken -> "spoken"
    is Part.Button -> "button-${part.words.id}"
    is Part.End -> "end"
    is Part.Choice -> "choice-${part.key}"
    is Part.Progress -> "progress"
    is Part.Search -> "search"
    is Part.Row -> "row-${part.found.id}"
    is Part.NameField -> "name"
}

/** Whether the user has been back in the app for a moment while it is [waiting] for GitHub's answer: the browser brings that at once. */
@Composable
private fun waitsInVain(waiting: Boolean): Boolean {
    var waited by rememberSaveable(waiting) { mutableStateOf(false) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(waiting, lifecycle) {
        if (waiting) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                delay(A_MOMENT_MS)
                waited = true
            }
        }
    }
    return waiting && waited
}

@Composable
internal fun Title(@StringRes text: Int) = Text(stringResource(text), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)

@Composable
private fun Line(line: Part.Line) = Text(
    textOf(line.words),
    if (line.asks) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier,
    color = if (line.isWrong) MaterialTheme.colorScheme.error else Color.Unspecified,
)

@Composable
private fun Spoken(part: Part.Spoken) {
    Column(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        part.lines.forEach { Line(it) }
        if (part.waited) {
            Text(stringResource(R.string.backup_busy), style = MaterialTheme.typography.bodySmall)
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun Pressed(button: Part.Button, onPress: (Press) -> Unit) {
    val onClick = { onPress(button.press) }
    if (button.loud) {
        Button(onClick, enabled = button.enabled) { Text(textOf(button.words)) }
    } else {
        OutlinedButton(onClick, enabled = button.enabled) { Text(textOf(button.words)) }
    }
}

@Composable
private fun Chosen(choice: Part.Choice, onPress: (Press) -> Unit) {
    val press = choice.press
    val pressed = if (press == null) Modifier else Modifier.clickable(role = Role.Button) { onPress(press) }
    Text(
        textOf(choice.words),
        pressed.fillMaxWidth().heightIn(min = 48.dp).padding(vertical = 12.dp),
        color = if (press == null) MaterialTheme.colorScheme.onSurfaceVariant else Color.Unspecified,
    )
}

/** One that cannot be used says why, and is no button. */
@Composable
private fun RepositoryRow(row: Part.Row, onChoose: () -> Unit) {
    val unfit = row.found.unfit
    val pressed = if (unfit == null) Modifier.clickable(enabled = row.enabled, role = Role.Button, onClick = onChoose) else Modifier.semantics(mergeDescendants = true) {}
    Column(pressed.fillMaxWidth().heightIn(min = 48.dp).padding(vertical = 8.dp)) {
        Text(row.found.name)
        if (unfit != null) Text(stringResource(wordsOf(unfit)), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
}

/** "GitHub 연결 끊기", asked once more. */
@Composable
private fun End(@StringRes what: Int, onEnd: () -> Unit) {
    var asking by rememberSaveable { mutableStateOf(false) }
    OutlinedButton({ asking = true }) { Text(stringResource(R.string.backup_end)) }
    if (!asking) return
    AlertDialog(
        onDismissRequest = { asking = false },
        title = { Text(stringResource(R.string.backup_end_ask)) },
        text = { Text(stringResource(what)) },
        confirmButton = {
            TextButton({
                asking = false
                onEnd()
            }) { Text(stringResource(R.string.backup_end_press)) }
        },
        dismissButton = { TextButton({ asking = false }) { Text(stringResource(R.string.backup_end_not)) } },
    )
}

/** The words of a [Sentence], whose places can hold sentences. */
@Composable
internal fun textOf(sentence: Sentence): String = textOf(LocalContext.current, sentence)

internal fun textOf(context: Context, sentence: Sentence): String =
    context.getString(sentence.id, *sentence.of.map { if (it is Sentence) textOf(context, it) else it }.toTypedArray())

/**
 * Opens [page] in the browser, in a task of its own, so that what it comes back with finds the app's as it was left. The selector
 * keeps it from an app that takes GitHub's addresses, as GitHub's own does, where nobody could approve. False when there is no browser.
 */
private fun Context.openInBrowser(page: GitHubUrl): Boolean = try {
    val browser = Intent(Intent.ACTION_VIEW, Uri.fromParts("http", "", null)).addCategory(Intent.CATEGORY_BROWSABLE)
    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(page.text)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).apply { selector = browser })
    true
} catch (_: ActivityNotFoundException) {
    false
}

/** Time for the browser to bring the answer by itself. */
private const val A_MOMENT_MS = 3_000L

const val BACKUP_LIST = "backup-list"
const val BACKUP_SEARCH = "backup-search"
const val BACKUP_NAME = "backup-name"
