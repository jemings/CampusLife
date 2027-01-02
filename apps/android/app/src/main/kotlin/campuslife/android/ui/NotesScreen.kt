package campuslife.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TextFieldLabelPosition
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import campuslife.android.R
import campuslife.android.data.NoteText
import campuslife.android.data.Notes
import campuslife.android.keys.Act
import campuslife.android.keys.Does
import campuslife.android.ui.OpenNote.Told

const val NOTES_LIST = "notes-list"
const val NOTE_TITLE = "note-title"
const val NOTE_BODY = "note-body"

/** "노트": the notes, the last written first, and the one open beside them or in their place. Back closes it, and what was typed is stored. */
@Composable
fun NotesScreen(
    layout: AppLayout,
    model: NotesModel,
    onThrowAway: (id: String, title: String) -> Unit,
    onRestore: (id: String) -> Unit,
    modifier: Modifier = Modifier,
    list: LazyListState = rememberLazyListState(),
) {
    val open by model.open.collectAsStateWithLifecycle()
    BackHandler(enabled = open != null, onBack = model::close)
    Panes(
        layout,
        detailOpen = open != null,
        modifier,
        detailTitle = open?.let { stringResource(if (it.began == null) R.string.notes_new else R.string.tab_notes) },
        list = { NoteRows(model, open?.id, list) },
        detail = { NoteEditor(model, onClose = model::close, onThrowAway = { model.throwAway(onThrowAway) }, onRestore) },
    )
}

@Composable
private fun NoteRows(model: NotesModel, open: String?, list: LazyListState) {
    val notes by model.list.collectAsStateWithLifecycle()
    val waiting by model.waiting.collectAsStateWithLifecycle()
    LazyColumn(Modifier.fillMaxSize().testTag(NOTES_LIST), list, contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        item(key = "new") { TextButton(onClick = model::start) { Text(stringResource(R.string.notes_new)) } }
        // First those the user has to see to, by the name of what is typed: they may be no note of the store.
        items(waiting.values.toList(), key = { it.id }) { note ->
            NoteRow(remember(note) { note.draft.wanted }, isOpen = note.id == open, { model.open(note.id) }, waits = true)
        }
        val shown = notes
        when {
            shown == null -> item(key = "reading") { Text(stringResource(R.string.agenda_loading)) }
            shown.isEmpty() && waiting.isEmpty() -> item(key = "empty") { Text(stringResource(R.string.notes_empty)) }
            else -> items(shown.filter { it.id !in waiting }, key = Notes.Note::id) { NoteRow(it.text, isOpen = it.id == open, { model.open(it.id) }) }
        }
    }
}

@Composable
private fun NoteRow(text: NoteText, isOpen: Boolean, onOpen: () -> Unit, waits: Boolean = false) {
    val shown = if (isOpen) Modifier.background(MaterialTheme.colorScheme.secondaryContainer).semantics { selected = true } else Modifier
    Column(Modifier.fillMaxWidth().then(shown).clickable(onClick = onOpen).heightIn(min = 48.dp).padding(vertical = 8.dp)) {
        Text(text.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
        val beginning = remember(text) { beginningUnder(text) }
        if (beginning.isNotEmpty()) Text(beginning, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
        if (waits) Text(stringResource(R.string.note_waits), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
}

/** The beginning of the body of [text], in one piece, without the line that it is called by. */
private fun beginningUnder(text: NoteText): String {
    val lines = text.body.take(BEGINNING).lineSequence().filter { it.isNotBlank() }
    return lines.drop(if (text.shown().title.isEmpty()) 1 else 0).joinToString(" ") { it.trim() }
}

/**
 * The note [model] has open, to be read and written at once: its title and its text, as typed, with no look of its own for the marks of
 * Markdown. It is one part, for a pane of any screen; whatever shows it says what [onClose] and [onThrowAway] are there.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NoteEditor(model: NotesModel, onClose: () -> Unit, onThrowAway: () -> Unit, onRestore: (id: String) -> Unit) {
    val open by model.open.collectAsStateWithLifecycle()
    val note = open ?: return Text(stringResource(R.string.notes_none_open), Modifier.padding(16.dp))
    val told by note.told.collectAsStateWithLifecycle()
    val asked by note.asked.collectAsStateWithLifecycle()
    Does(Act.SAVE, does = model::store)
    // By its fields: what is typed on may become another note, and the writing goes on.
    key(note.body) {
        val scale = LocalDensity.current.fontScale
        BoxWithConstraints(Modifier.fillMaxSize()) {
            // Under a soft keyboard in a low window there is no room for all of it, and so all of it scrolls.
            val isLow = maxHeight < (if (told == null || told == Told.STORED) ROOM else ROOM_WITH_WORDS) * scale
            Column(if (isLow) Modifier.verticalScroll(rememberScrollState()) else Modifier) {
                NoteButtons(model::store, onClose, onThrowAway.takeUnless { asked == Told.TRASHED }) { BeyondBody(note.id, model.beyondBody) }
                for (each in listOfNotNull(told, asked).distinct()) NoteWords(each, model) { onRestore(note.id) }
                TextField(
                    note.title,
                    Modifier.fillMaxWidth().keepsWriting(note, note.title).tellsTyping().testTag(NOTE_TITLE),
                    textStyle = MaterialTheme.typography.titleLarge,
                    labelPosition = TextFieldLabelPosition.Attached(alwaysMinimize = true),
                    label = { Text(stringResource(R.string.note_title)) },
                    placeholder = {
                        val called by remember(note) { derivedStateOf { NoteText.nameOf(note.body.text) } }
                        Text(called, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleLarge)
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    lineLimits = TextFieldLineLimits.SingleLine,
                    colors = plain(),
                )
                TextField(
                    note.body,
                    Modifier.fillMaxWidth().then(if (isLow) Modifier.height(LEAST_TEXT * scale) else Modifier.weight(1f)).keepsWriting(note, note.body).tellsTyping().testTag(NOTE_BODY),
                    textStyle = MaterialTheme.typography.bodyLarge,
                    labelPosition = TextFieldLabelPosition.Attached(alwaysMinimize = true),
                    label = { Text(stringResource(R.string.note_body)) },
                    colors = plain(),
                )
            }
        }
    }
}

/** The fields of a note are its page: no box is around them. */
@Composable
private fun plain() = TextFieldDefaults.colors(
    focusedContainerColor = Color.Transparent,
    unfocusedContainerColor = Color.Transparent,
    focusedIndicatorColor = Color.Transparent,
    unfocusedIndicatorColor = Color.Transparent,
)

/**
 * The text has the focus as the user makes a new note, which brings the soft keyboard as they asked to write; one opened to be read takes it with a
 * keyboard there alone. What had it has it again as the screen is made again, as by a fold.
 */
@Composable
private fun Modifier.keepsWriting(note: OpenNote, field: TextFieldState): Modifier {
    val requester = remember { FocusRequester() }
    val typed = hasKeyboard()
    val begins = remember { note.writing === field || (typed && !note.isShown && field === note.body) }
    var isWriting by remember { mutableStateOf(begins) }
    LaunchedEffect(Unit) {
        if (begins) requester.requestFocus()
        note.isShown = true
    }
    // The focus is told to be lost as the screen goes too, and then no effect follows: the user left the field only if one does.
    LaunchedEffect(isWriting) {
        if (isWriting) note.writing = field else if (note.writing === field) note.writing = null
    }
    return focusRequester(requester).onFocusChanged { isWriting = it.isFocused || (begins && !note.isShown) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NoteButtons(onStore: () -> Unit, onClose: () -> Unit, onThrowAway: (() -> Unit)?, more: @Composable () -> Unit) {
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
        IconButton(onClose) { Icon(painterResource(R.drawable.ic_back), stringResource(R.string.note_close)) }
        TextButton(onStore) { Text(stringResource(R.string.item_save)) }
        if (onThrowAway != null) TextButton(onThrowAway) { Text(stringResource(R.string.trash_throw)) }
        more()
    }
}

/** What there is to say of the note, which a screen reader tells as it begins, and what can be done about it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NoteWords(told: Told, model: NotesModel, onRestore: () -> Unit) {
    val text = when (told) {
        Told.STORED -> R.string.note_stored
        Told.NOT_KEPT -> R.string.note_not_kept
        Told.NOT_STORED -> R.string.note_not_stored
        Told.TOO_LONG -> R.string.words_too_long
        Told.CHANGED -> R.string.note_changed
        Told.TRASHED -> R.string.note_trashed
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Text(
            stringResource(text),
            Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            color = if (told == Told.STORED) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodyMedium,
        )
        FlowRow(Modifier.align(Alignment.End), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (told == Told.CHANGED) {
                TextButton(model::storeAsNew) { Text(stringResource(R.string.note_as_new)) }
                TextButton(model::overwrite) { Text(stringResource(R.string.note_overwrite)) }
            }
            if (told == Told.TRASHED) TextButton(onRestore) { Text(stringResource(R.string.trash_restore)) }
        }
    }
}

private const val BEGINNING = 400

/** What the editor takes at the least with a few lines of its text, in letters of the usual size. */
private val ROOM: Dp = 240.dp
private val ROOM_WITH_WORDS: Dp = 400.dp
private val LEAST_TEXT: Dp = 144.dp
