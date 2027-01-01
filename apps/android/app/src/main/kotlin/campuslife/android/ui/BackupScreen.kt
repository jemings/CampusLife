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
import androidx.compose.foundation.lazy.LazyListScope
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
import campuslife.android.campus.Campus
import campuslife.android.github.Chosen
import campuslife.android.github.Connection
import campuslife.android.github.Found
import campuslife.android.github.GitHubConnection
import campuslife.android.github.GitHubConnection.Left
import campuslife.android.github.GitHubTrouble
import campuslife.android.github.GitHubUrl
import campuslife.android.github.Reach
import campuslife.android.github.Unfit
import campuslife.android.ui.BackupModel.Said
import campuslife.android.ui.BackupModel.Standing
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.delay

/** "데이터 백업" over the settings (#312): GitHub's connection, and the repository the backup will go to. */
@Composable
fun BackupScreen(model: BackupModel, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val connection by model.connected.collectAsStateWithLifecycle()
    val state by model.state.collectAsStateWithLifecycle()
    var sought by rememberSaveable { mutableStateOf("") }
    val context = LocalContext.current
    BackHandler(onBack = onBack)
    LifecycleResumeEffect(model) {
        model.look()
        onPauseOrDispose { model.unseen() }
    }
    // Only from the front: the app may not open a page over what the user went to meanwhile.
    LifecycleResumeEffect(state.open) {
        state.open?.let { model.opened(noBrowser = !context.openInBrowser(it)) }
        onPauseOrDispose {}
    }
    val waited = waitsInVain(connection is Connection.UnderWay && !state.approving)
    LazyColumn(
        modifier.fillMaxSize().testTag(BACKUP_LIST),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item("back") { TextButton(onBack) { Text(stringResource(R.string.backup_back)) } }
        item("title") { Title(R.string.backup_title) }
        item("not-yet") { Text(stringResource(R.string.backup_not_yet)) }
        item("told") { Told(state) { model.open(BackupModel.APPROVALS) } }
        val free = !state.busy
        if (state.approving) {
            item("approving") { Text(stringResource(R.string.backup_approving)) }
            return@LazyColumn
        }
        when (val now = connection) {
            null -> item("reading") { Text(stringResource(R.string.backup_reading)) }
            Connection.None -> beforeConnecting(free, model::connect)
            is Connection.UnderWay -> underWay(free, waited || state.said != null, model)
            is Connection.MustRenew -> mustRenew(now.chosen, state, model)
            is Connection.Unchosen -> choosing(state, null, sought, { sought = it }, free, model)
            is Connection.Connected ->
                if (state.changing) choosing(state, now.chosen, sought, { sought = it }, free, model) else connected(now.chosen, state, free, model)
        }
    }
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

/** What the last press came to, read out as it changes, and that GitHub is being waited for. */
@Composable
private fun Told(state: BackupModel.State, onEndAtGitHub: () -> Unit) {
    Column(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        state.said?.let { Text(wordsOf(it), color = if (it == Said.Done.DISCONNECTED) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error) }
        if (state.asking) {
            Text(stringResource(R.string.backup_busy), style = MaterialTheme.typography.bodySmall)
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }
    if (leftOf(state.said) != null) OutlinedButton(onEndAtGitHub) { Text(stringResource(R.string.backup_valid_open)) }
}

/** All the user has to know before the press. */
private fun LazyListScope.beforeConnecting(free: Boolean, onConnect: () -> Unit) {
    item("what") { Title(R.string.backup_what) }
    items(WHAT, key = { it }) { Text(stringResource(it)) }
    item("how") { Title(R.string.backup_how) }
    items(HOW, key = { it }) { Text(stringResource(it)) }
    item("connect") { Button(onConnect, enabled = free) { Text(stringResource(R.string.backup_connect)) } }
}

private fun LazyListScope.underWay(free: Boolean, waysOn: Boolean, model: BackupModel) {
    item("under-way") { Text(stringResource(R.string.backup_under_way)) }
    if (!waysOn) return
    items(HOW, key = { it }) { Text(stringResource(it)) }
    item("again") { Button(model::connect, enabled = free) { Text(stringResource(R.string.backup_under_way_again)) } }
    item("cancel") { OutlinedButton(model::cancel, enabled = free) { Text(stringResource(R.string.backup_under_way_cancel)) } }
}

private fun LazyListScope.mustRenew(chosen: Chosen?, state: BackupModel.State, model: BackupModel) {
    val free = !state.busy
    if (state.ending) return
    item("renew") { Text(stringResource(R.string.backup_renew)) }
    if (chosen != null) item("renew-same") { Text(stringResource(R.string.backup_renew_same, chosen.repository.name)) }
    item("renew-press") { Button(model::connect, enabled = free) { Text(stringResource(R.string.backup_renew_press)) } }
    item("end") { End(R.string.backup_end_what_ended, model::disconnect) }
}

private fun LazyListScope.connected(chosen: Chosen, state: BackupModel.State, free: Boolean, model: BackupModel) {
    item("chosen") { Title(R.string.backup_chosen) }
    item("repository") { Text(chosen.repository.name, style = MaterialTheme.typography.titleMedium) }
    chosen.account?.let { account -> item("account") { Text(stringResource(R.string.backup_account, account)) } }
    when (val standing = state.standing) {
        Standing.Unknown -> item("asked") { Text(stringResource(R.string.backup_standing_asked)) }
        Standing.NotTold -> item("not-told") { Text(stringResource(R.string.backup_standing_not_told)) }
        Standing.Fit -> item("private") { Text(stringResource(R.string.backup_chosen_private)) }
        is Standing.Refused -> refused(standing, free, model)
    }
    if (chosen.repository.made) item("made") { Text(stringResource(R.string.backup_chosen_made)) }
    item("look") { OutlinedButton(model::look, enabled = free) { Text(stringResource(R.string.backup_look)) } }
    item("change") { OutlinedButton(model::change, enabled = free) { Text(stringResource(R.string.backup_change)) } }
    item("end") { End(R.string.backup_end_what, model::disconnect) }
}

private fun LazyListScope.refused(standing: Standing.Refused, free: Boolean, model: BackupModel) {
    val moved = standing.found.takeIf { standing.why == Unfit.TRANSFERRED }
    if (moved == null) {
        item("unfit") { Text(stringResource(wordsOf(standing.why)), color = MaterialTheme.colorScheme.error) }
        item("unfit-now") { Text(stringResource(R.string.backup_unfit_now)) }
    } else {
        item("moved") { Text(stringResource(R.string.backup_moved, moved.name.substringBefore("/"), moved.name), color = MaterialTheme.colorScheme.error) }
        item("moved-keep") { OutlinedButton({ model.choose(moved) }, enabled = free) { Text(stringResource(R.string.backup_moved_keep, moved.name)) } }
    }
}

/** The repositories the app sees, and the ways to one more; [instead] of the one that is chosen, if there is one. */
private fun LazyListScope.choosing(state: BackupModel.State, instead: Chosen?, sought: String, onSeek: (String) -> Unit, free: Boolean, model: BackupModel) {
    val reach = state.reach
    item("choose") { Title(if (instead == null) R.string.backup_choose else R.string.backup_change) }
    if (instead != null) {
        item("change-what") { Text(stringResource(R.string.backup_change_what, instead.repository.name)) }
        item("change-not") { OutlinedButton(model::changeNot, enabled = free) { Text(stringResource(R.string.backup_change_not)) } }
    }
    if (reach != null) item("account") { Text(stringResource(R.string.backup_account, reach.account)) }
    val asks = state.asks
    when {
        reach == null -> Unit
        !reach.installed -> installing(model)
        asks != null -> holdsOther(asks, free, model)
        else -> {
            reach.narrow?.let { page ->
                item("narrow") { Text(stringResource(R.string.backup_narrow)) }
                item("narrow-open") { OutlinedButton({ model.open(page) }) { Text(stringResource(R.string.backup_narrow_open)) } }
            }
            // One that went to another account since is to be chosen anew.
            val others = reach.repositories.filter { it.id != instead?.repository?.id || it.ownerId != instead.repository.ownerId }
            seen(others, reach, sought, onSeek, free, model::choose)
        }
    }
    // In sight while the user reads of a repository that holds other things: a new one is what is recommended.
    if (reach != null && reach.installed) making(reach, state.name, free, model)
    item("look") { OutlinedButton(model::look, enabled = free) { Text(stringResource(R.string.backup_look)) } }
    if (instead == null) item("end") { End(R.string.backup_end_what, model::disconnect) }
}

private fun LazyListScope.installing(model: BackupModel) {
    item("install") { Text(stringResource(R.string.backup_install)) }
    item("install-how") { Text(stringResource(R.string.backup_how_install)) }
    item("install-open") { Button({ model.open(GitHubConnection.INSTALL) }) { Text(stringResource(R.string.backup_install_open)) } }
    item("install-none") { Text(stringResource(R.string.backup_install_none)) }
    item("install-make") { OutlinedButton({ model.open(BackupModel.MAKE_AT_GITHUB) }) { Text(stringResource(R.string.backup_install_make)) } }
}

private fun LazyListScope.holdsOther(found: Found, free: Boolean, model: BackupModel) {
    item("other") { Text(stringResource(R.string.backup_other, found.name), Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    item("other-not") { OutlinedButton(model::chooseNone, enabled = free) { Text(stringResource(R.string.backup_other_not)) } }
    item("other-use") { OutlinedButton(model::chooseEvenSo, enabled = free) { Text(stringResource(R.string.backup_other_use)) } }
}

/** The [repositories] of [reach] to choose from by name, searched by [sought] once there is more than one. */
private fun LazyListScope.seen(repositories: List<Found>, reach: Reach, sought: String, onSeek: (String) -> Unit, free: Boolean, onChoose: (Found) -> Unit) {
    val words = when {
        repositories.any { it.unfit == null } -> R.string.backup_seen
        repositories.isNotEmpty() -> R.string.backup_seen_unfit
        reach.unread -> null
        reach.repositories.isNotEmpty() -> R.string.backup_none_other
        else -> R.string.backup_none_seen
    }
    words?.let { item("seen") { Text(stringResource(it)) } }
    if (reach.unread) item("unread") { Text(stringResource(R.string.backup_unread)) }
    if (reach.more) item("more-there") { Text(stringResource(R.string.backup_more_there)) }
    val several = repositories.size > 1
    val shown = if (several) repositories.filter { it.name.contains(sought.trim(), ignoreCase = true) } else repositories
    if (several) {
        item("search") {
            DraftField(sought, onSeek, { Text(stringResource(R.string.backup_search)) }, Modifier.fillMaxWidth().testTag(BACKUP_SEARCH), singleLine = true)
        }
        if (shown.isEmpty()) item("search-none") { Text(stringResource(R.string.backup_search_none, sought.trim())) }
    }
    items(shown, key = { it.id }) { each -> RepositoryRow(each, free) { onChoose(each) } }
}

/** One that cannot be used says why, and is no button. */
@Composable
private fun RepositoryRow(found: Found, free: Boolean, onChoose: () -> Unit) {
    val unfit = found.unfit
    val pressed = if (unfit == null) Modifier.clickable(enabled = free, role = Role.Button, onClick = onChoose) else Modifier.semantics(mergeDescendants = true) {}
    Column(pressed.fillMaxWidth().heightIn(min = 48.dp).padding(vertical = 8.dp)) {
        Text(found.name)
        if (unfit != null) Text(stringResource(wordsOf(unfit)), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
}

private fun LazyListScope.making(reach: Reach, name: String, free: Boolean, model: BackupModel) {
    item("make") { Title(R.string.backup_make) }
    if (reach.makes) {
        item("make-name") {
            DraftField(
                name,
                model::rename,
                { Text(stringResource(R.string.backup_make_name)) },
                Modifier.fillMaxWidth().testTag(BACKUP_NAME),
                supportingText = { Text(stringResource(R.string.backup_make_name_rule)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (free) model.make() }),
            )
        }
        item("make-press") { Button(model::make, enabled = free) { Text(stringResource(R.string.backup_make_press)) } }
    } else {
        item("make-elsewhere") { Text(stringResource(R.string.backup_make_elsewhere)) }
    }
    item("more") { OutlinedButton({ model.open(GitHubConnection.INSTALL) }) { Text(stringResource(R.string.backup_more)) } }
}

/** "GitHub 연결 끊기", asked once more. Nothing that is under way keeps the user from it. */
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

@Composable
private fun Title(@StringRes text: Int) = Text(stringResource(text), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)

@Composable
private fun wordsOf(said: Said): String = when (said) {
    is Said.Done -> stringResource(wordsOf(said))
    is Said.Refused -> stringResource(wordsOf(said.why)).let { why -> if (said.name == null) why else stringResource(R.string.backup_unfit_of, said.name, why) }
    is Said.StillValid -> stringResource(R.string.backup_said_valid, untilOf(said.left))
    is Said.Trouble -> wordsOf(said.why)
}

@StringRes
private fun wordsOf(done: Said.Done): Int = when (done) {
    Said.Done.DECLINED -> R.string.backup_said_declined
    Said.Done.LATE -> R.string.backup_said_late
    Said.Done.NOT_THIS_ONE -> R.string.backup_said_not_this_one
    Said.Done.NOT_STORED -> R.string.backup_said_not_stored
    Said.Done.NO_BROWSER -> R.string.backup_said_no_browser
    Said.Done.HOLDS_BACKUP -> R.string.backup_said_holds_backup
    Said.Done.DISCONNECTED -> R.string.backup_said_disconnected
    Said.Done.NAME_TAKEN -> R.string.backup_said_name_taken
    Said.Done.NAME_REFUSED -> R.string.backup_said_name_refused
    Said.Done.ALREADY_THERE -> R.string.backup_said_already_there
    Said.Done.MAYBE_MADE -> R.string.backup_said_maybe_made
    Said.Done.MADE_AFTER_ALL -> R.string.backup_said_made_after_all
}

@Composable
private fun wordsOf(trouble: GitHubTrouble): String = when (trouble) {
    is GitHubTrouble.Offline -> stringResource(R.string.backup_trouble_offline)
    is GitHubTrouble.Slow -> stringResource(R.string.backup_trouble_slow)
    is GitHubTrouble.NotTrusted -> stringResource(R.string.backup_trouble_not_trusted)
    is GitHubTrouble.Limited -> stringResource(R.string.backup_trouble_limited, ((trouble.seconds + 59) / 60).toInt())
    is GitHubTrouble.Down -> stringResource(R.string.backup_trouble_down, trouble.status)
    is GitHubTrouble.Forbidden -> stringResource(R.string.backup_trouble_forbidden, trouble.status)
    is GitHubTrouble.Missing -> stringResource(R.string.backup_trouble_missing)
    is GitHubTrouble.Invalid -> stringResource(R.string.backup_trouble_invalid)
    is GitHubTrouble.NotKept -> stringResource(R.string.backup_trouble_not_kept).let { words -> leftOf(trouble)?.let { "$words ${untilOf(it)}" } ?: words }
    is GitHubTrouble.Ended -> stringResource(R.string.backup_trouble_ended)
    is GitHubTrouble.AppRefused -> stringResource(R.string.backup_trouble_app)
    is GitHubTrouble.EmailUnconfirmed -> stringResource(R.string.backup_trouble_email)
    is GitHubTrouble.Strange -> stringResource(R.string.backup_trouble_strange)
}

@StringRes
private fun wordsOf(unfit: Unfit): Int = when (unfit) {
    Unfit.PUBLIC -> R.string.backup_unfit_public
    Unfit.INTERNAL -> R.string.backup_unfit_internal
    Unfit.ARCHIVED -> R.string.backup_unfit_archived
    Unfit.DISABLED -> R.string.backup_unfit_disabled
    Unfit.READ_ONLY -> R.string.backup_unfit_read_only
    Unfit.GONE -> R.string.backup_unfit_gone
    Unfit.TRANSFERRED -> R.string.backup_unfit_transferred
    Unfit.UNSAID -> R.string.backup_unfit_unsaid
}

/** What GitHub may still take although it was given up here. */
private fun leftOf(said: Said?): Left.Valid? = when (said) {
    is Said.StillValid -> said.left
    is Said.Trouble -> leftOf(said.why)
    else -> null
}

private fun leftOf(trouble: GitHubTrouble): Left.Valid? = (trouble as? GitHubTrouble.NotKept)?.left as? Left.Valid

@Composable
private fun untilOf(left: Left.Valid): String {
    val access = left.accessUntilMs?.let { UNTIL.format(Instant.ofEpochMilli(it)) }
    val refresh = left.refreshUntilMs?.let { UNTIL.format(Instant.ofEpochMilli(it)) }
    return when {
        access == null -> stringResource(R.string.backup_valid_unknown)
        refresh == null -> stringResource(R.string.backup_valid_access, access)
        else -> stringResource(R.string.backup_valid_refresh, access, refresh)
    }
}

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

private val WHAT = listOf(
    R.string.backup_what_goes,
    R.string.backup_what_ai,
    R.string.backup_what_plain,
    R.string.backup_what_two_step,
    R.string.backup_what_original,
)
private val HOW = listOf(R.string.backup_how_approve, R.string.backup_how_install, R.string.backup_how_back)

private val UNTIL: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of(Campus.DISPLAY_ZONE))
