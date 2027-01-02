package campuslife.android.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import campuslife.android.MainActivity.Destination
import campuslife.android.R
import campuslife.android.agenda.AgendaList
import campuslife.android.data.StoreFolder
import campuslife.android.record.Recordings
import campuslife.wire.DISPLAY_ZONE
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** What home shows, wherever it comes from. */
data class HomeShown(
    /** Null until it is first read. */
    val board: HomeBoard?,
    val recording: Boolean = false,
    /** Whether the user last refused the microphone "녹음 시작" asks for. */
    val microphoneRefused: Boolean = false,
    /** The damaged databases that the user was not told of yet. */
    val damaged: List<StoreFolder.Damaged> = emptyList(),
    val awaiting: Int = 0,
    /** Cards to review today (#66). */
    val cardsDue: Int = 0,
    /** There was no backup for long (#312). */
    val backupLate: Boolean = false,
    /** How the last quick note ended; null with nothing to say. */
    val noteKept: Boolean? = null,
)

/** What pressing on home asks for. */
class HomeActions(
    /** "녹음 시작", of the course of the class shown. */
    val onRecord: (courseId: String) -> Unit,
    val onPhoto: () -> Unit,
    val onImport: () -> Unit,
    val onNote: () -> Unit,
    val onOpenItem: (itemId: String) -> Unit,
    val onGo: (Destination) -> Unit,
    /** The user read of the damaged database. */
    val onDamagedRead: () -> Unit = {},
    /** "데이터 백업". */
    val onBackup: () -> Unit = {},
    /** "데이터 복원", on a phone that holds nothing yet. */
    val onRestore: (() -> Unit)? = null,
)

/**
 * Where the app opens (#15 decisions 4 and 5): home over its models, or the quick note being typed over it. The
 * launchers stay here, above what the layout parts, so an answer that comes as the window folds finds them. A file
 * picked goes to [onImport], a photo to [onPhoto], which show what became of them.
 */
@Composable
fun HomeScreen(
    layout: AppLayout,
    model: HomeModel,
    record: RecordModel,
    note: QuickNoteModel,
    awaiting: Int,
    onPhoto: () -> Unit,
    onImport: (List<Uri>) -> Unit,
    onOpenItem: (itemId: String) -> Unit,
    onGo: (Destination) -> Unit,
    modifier: Modifier = Modifier,
    cardsDue: Int = 0,
    damaged: List<StoreFolder.Damaged> = emptyList(),
    onDamagedRead: () -> Unit = {},
    backupLate: Boolean = false,
    onBackup: () -> Unit = {},
    onRestore: (() -> Unit)? = null,
) {
    val board by model.board.collectAsStateWithLifecycle()
    val recording by record.state.collectAsStateWithLifecycle()
    val typing by note.state.collectAsStateWithLifecycle()
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { model.lookAgain() }
    val start = rememberRecordStart(record::start)
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { if (it.isNotEmpty()) onImport(it) }
    if (typing.open) {
        BackHandler(onBack = note::close)
        QuickNoteScreen(typing, note::type, note::save, note::close, modifier.besideHinge(layout.hinge))
        return
    }
    HomeContent(
        layout,
        HomeShown(board, recording is Recordings.State.Recording, start.refused, damaged, awaiting, cardsDue, backupLate, typing.kept),
        HomeActions(
            onRecord = { courseId ->
                record.choose(courseId)
                start.tap()
            },
            onPhoto = onPhoto,
            onImport = { pick.launch(arrayOf("*/*")) },
            onNote = note::open,
            onOpenItem = onOpenItem,
            onGo = onGo,
            onDamagedRead = onDamagedRead,
            onBackup = onBackup,
            onRestore = onRestore,
        ),
        modifier,
    )
}

/**
 * One column with "녹음 시작" below it, by the thumb, wherever it is scrolled to (decision 18), unless that leaves the list
 * too little to scroll in; or, with room for two panes, today's classes beside the "할 일" list. A row of the list is read
 * here and changed there (decision 17).
 */
@Composable
fun HomeContent(layout: AppLayout, shown: HomeShown, actions: HomeActions, modifier: Modifier = Modifier) {
    val padding = PaddingValues(16.dp)
    val apart = Arrangement.spacedBy(12.dp)
    if (layout.twoPanes) {
        Panes(
            layout,
            detailOpen = true,
            modifier,
            list = {
                LazyColumn(Modifier.fillMaxSize(), contentPadding = padding, verticalArrangement = apart) {
                    item(key = "first") { First(shown, actions) }
                    item(key = "record") { RecordButton(shown, actions, Modifier.fillMaxWidth()) }
                    todayClasses(shown)
                }
            },
            detail = {
                LazyColumn(Modifier.fillMaxSize().testTag(HOME_LIST), contentPadding = padding, verticalArrangement = apart) {
                    quickActions(shown, actions)
                    cards(shown, actions)
                    counts(shown, actions)
                    rows(shown, AgendaList.Bucket.entries, actions)
                }
            },
        )
    } else {
        val scrolled = rememberLazyListState()
        val below = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
        BelowIfRoom(modifier.besideHinge(layout.hinge), below = { RecordButton(shown, actions, below) }) { fits ->
            Column(Modifier.fillMaxSize()) {
                LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag(HOME_LIST), scrolled, padding, verticalArrangement = apart) {
                    item(key = "first") { First(shown, actions) }
                    if (!fits) item(key = "record") { RecordButton(shown, actions, Modifier.fillMaxWidth()) }
                    quickActions(shown, actions)
                    cards(shown, actions)
                    counts(shown, actions)
                    rows(shown, listOf(AgendaList.Bucket.TODAY), actions)
                }
                if (fits) RecordButton(shown, actions, below)
            }
        }
    }
}

/**
 * [content], told whether [below] fits under a list that keeps [LEAST_LIST]. Only its height is asked of [below]: it is
 * never placed, and no screen reader finds it.
 */
@Composable
private fun BelowIfRoom(modifier: Modifier, below: @Composable () -> Unit, content: @Composable (fits: Boolean) -> Unit) {
    SubcomposeLayout(modifier.fillMaxSize()) { room ->
        val height = subcompose("below") { Box(Modifier.clearAndSetSemantics {}) { below() } }
            .single().measure(Constraints(maxWidth = room.maxWidth)).height
        val fits = room.maxHeight - height >= LEAST_LIST.roundToPx()
        val placed = subcompose("content") { content(fits) }.single().measure(room)
        layout(placed.width, placed.height) { placed.place(0, 0) }
    }
}

/**
 * That a damaged database was moved aside, until the user read it, that there was no backup for long, that a new phone can have its rows from a backup, and the class below them. One item of the list, as the list
 * holds on to the item it begins with: a card that comes above that one would come out of sight.
 */
@Composable
private fun First(shown: HomeShown, actions: HomeActions) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (shown.damaged.isNotEmpty()) {
            HomeCard {
                for (words in damagedWords(shown.damaged)) Text(stringResource(words), color = MaterialTheme.colorScheme.error)
                Button(onClick = actions.onDamagedRead) { Text(stringResource(R.string.damaged_read)) }
            }
        }
        if (shown.backupLate) {
            HomeCard {
                Text(stringResource(R.string.backup_rows_late), color = MaterialTheme.colorScheme.error)
                Button(onClick = actions.onBackup) { Text(stringResource(R.string.backup_open)) }
            }
        }
        actions.onRestore?.let { onRestore ->
            HomeCard {
                Text(stringResource(R.string.restore_home))
                OutlinedButton(onClick = onRestore) { Text(stringResource(R.string.restore_open)) }
            }
        }
        NextClass(shown)
    }
}

/** The class going on or next, or why there is none. */
@Composable
private fun NextClass(shown: HomeShown) = HomeCard {
    val board = shown.board
    val next = board?.next
    Heading(if (board?.on == true) R.string.home_class_now else R.string.home_class_next)
    when {
        board == null -> Text(stringResource(R.string.agenda_loading))
        !board.hasCourses -> Text(stringResource(R.string.record_no_course))
        next == null -> Text(stringResource(R.string.home_no_class))
        else -> {
            Text(next.title, style = MaterialTheme.typography.titleLarge, maxLines = TITLE_LINES, overflow = TextOverflow.Ellipsis)
            val from = (if (next in board.today) TIME else DAY_AND_TIME).format(next.start)
            Text(listOfNotNull("$from ~ ${TIME.format(next.end)}", next.room).joinToString(" · "))
        }
    }
}

/** Starts recording the class shown, or while one records leads to it, so a second tap starts and stops nothing. */
@Composable
private fun RecordButton(shown: HomeShown, actions: HomeActions, modifier: Modifier) {
    val next = shown.board?.next
    if (shown.recording) {
        Button(onClick = { actions.onGo(Destination.RECORD) }, modifier) { Text(stringResource(R.string.home_recording)) }
    } else if (next != null) {
        Column(modifier) {
            if (shown.microphoneRefused) Text(stringResource(R.string.record_microphone_needed))
            Button(onClick = { actions.onRecord(next.courseId) }, Modifier.fillMaxWidth().testTag(HOME_RECORD)) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.record_start))
                    Text(next.title, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

private fun LazyListScope.todayClasses(shown: HomeShown) {
    val board = shown.board ?: return
    item(key = "classes") { Heading(R.string.home_classes) }
    if (board.today.isEmpty()) item(key = "no-classes") { Text(stringResource(R.string.home_no_classes)) }
    items(board.today, key = { "class:${it.courseId}:${it.start}" }) { meeting ->
        Column {
            Text(meeting.title, maxLines = TITLE_LINES, overflow = TextOverflow.Ellipsis)
            val time = "${TIME.format(meeting.start)} ~ ${TIME.format(meeting.end)}"
            Text(listOfNotNull(time, meeting.room).joinToString(" · "), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
private fun LazyListScope.quickActions(shown: HomeShown, actions: HomeActions) {
    item(key = "quick") {
        Column {
            Heading(R.string.home_quick)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = actions.onNote) { Text(stringResource(R.string.home_note)) }
                OutlinedButton(onClick = actions.onPhoto) { Text(stringResource(R.string.capture_photo)) }
                OutlinedButton(onClick = actions.onImport) { Text(stringResource(R.string.capture_import)) }
            }
            when (shown.noteKept) {
                true -> Text(stringResource(R.string.capture_kept))
                false -> Text(stringResource(R.string.capture_failed), color = MaterialTheme.colorScheme.error)
                null -> Unit
            }
        }
    }
}

/** The cards to review today, in a line that is there only when there are some (#66), and leads to them. */
private fun LazyListScope.cards(shown: HomeShown, actions: HomeActions) {
    if (shown.cardsDue == 0) return
    item(key = "cards") {
        Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { actions.onGo(Destination.CARDS) }, contentAlignment = Alignment.CenterStart) {
            Text(stringResource(R.string.home_cards_due, shown.cardsDue))
        }
    }
}

/** Three numbers, the first two beside each other; each leads to where it is counted. */
private fun LazyListScope.counts(shown: HomeShown, actions: HomeActions) {
    val board = shown.board ?: return
    item(key = "counts") {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            CountRow {
                Count(board.thisWeek, R.string.home_this_week, Modifier.weight(1f).fillMaxHeight()) { actions.onGo(Destination.CAMPUS) }
                Count(board.remaining, R.string.home_remaining, Modifier.weight(1f).fillMaxHeight()) { actions.onGo(Destination.AGENDA) }
            }
            Count(shown.awaiting, R.string.home_awaiting, Modifier.fillMaxWidth()) { actions.onGo(Destination.INBOX) }
        }
    }
}

/** Two cards as tall as the taller. */
@Composable
private fun CountRow(cards: @Composable RowScope.() -> Unit) =
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp), content = cards)

@Composable
private fun Count(count: Int, label: Int, modifier: Modifier, onClick: () -> Unit) {
    Card(onClick, modifier) {
        Column(Modifier.padding(12.dp)) {
            Text("$count", style = MaterialTheme.typography.headlineSmall)
            Text(stringResource(label), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

/** The rows of [buckets], read only: one pressed opens its Item where it can be changed. */
private fun LazyListScope.rows(shown: HomeShown, buckets: List<AgendaList.Bucket>, actions: HomeActions) {
    val list = shown.board?.agenda ?: return
    if (buckets.all { list.buckets[it].isNullOrEmpty() }) {
        item(key = "no-rows") { Text(stringResource(if (buckets.size > 1) R.string.agenda_empty else R.string.home_nothing_today)) }
        return
    }
    for (bucket in buckets) {
        val rows = list.buckets[bucket].orEmpty()
        if (rows.isEmpty()) continue
        item(key = "bucket:${bucket.name}") { Heading(if (buckets.size > 1) bucketName(bucket) else R.string.home_today) }
        items(rows, key = { agendaRowKey(it) }) { row ->
            val pressed = Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { actions.onOpenItem(row.itemId) }
            AgendaRowText(row, pressed.padding(vertical = 4.dp), done = true)
        }
    }
}

@Composable
private fun HomeCard(content: @Composable ColumnScope.() -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp), content = content)
    }
}

@Composable
private fun Heading(text: Int) =
    Text(stringResource(text), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)

/** Times on Seoul's clock (D11); a class on another day says which. */
private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.of(DISPLAY_ZONE))
private val DAY_AND_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("M/d(E) HH:mm", Locale.KOREAN).withZone(ZoneId.of(DISPLAY_ZONE))

private const val TITLE_LINES = 2

/** A touch area scrolled fully into sight, with as much again to drag by. */
private val LEAST_LIST = 96.dp

const val HOME_LIST = "home-list"
const val HOME_RECORD = "home-record"
