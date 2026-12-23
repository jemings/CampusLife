package campuslife.android.ui

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import campuslife.android.R
import campuslife.android.campus.Campus
import campuslife.android.data.CardMaker
import campuslife.android.data.CardMaker.Card
import campuslife.android.data.FeedRead
import campuslife.android.lectures.Lecture
import campuslife.android.lectures.LectureDetail
import campuslife.android.lectures.LectureList
import campuslife.android.lectures.NoCards
import campuslife.android.lectures.NoteStatus
import campuslife.android.lectures.NoteVersion
import campuslife.android.lectures.OpenLecture
import campuslife.android.lectures.OpenMaterial
import campuslife.android.lectures.OpensAs
import campuslife.android.lectures.Place
import campuslife.android.lectures.Playing
import campuslife.android.lectures.holds
import campuslife.android.lectures.noteOf
import campuslife.android.play.Player.Heard
import campuslife.android.ui.LecturesModel.Reading
import campuslife.android.ui.LecturesModel.Refused
import campuslife.android.ui.MaterialsModel.Session
import campuslife.android.ui.MaterialsModel.Step
import campuslife.android.ui.MaterialsModel.Subject
import campuslife.wire.ArtifactBody
import campuslife.wire.Locator
import campuslife.wire.Material
import campuslife.wire.RejectReason
import campuslife.wire.clock
import campuslife.wire.text
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** The tag of the list of lectures. */
const val LECTURES_LIST = "lectures-list"

/** The tag of a lecture's page: its note, and in one pane what the lecture has after it. */
const val LECTURE_PAGE = "lecture-page"

/** The tag of the list of what a lecture has, beside its page. */
const val LECTURE_MATERIALS = "lecture-materials"

/**
 * "강의" (#179): the lectures, and of the one open its AI note, with its materials, recordings and photos beside it or, in
 * one pane, after it. A material opens over their list and leaves the note beside it; in one pane it covers the page. So
 * the note is always the detail pane's and a material the list pane's, and a fold moves neither. [list] and [page] are
 * where the lectures and the page of the one open are scrolled.
 */
@Composable
fun LecturesScreen(
    layout: AppLayout,
    model: LecturesModel,
    onPair: () -> Unit,
    onSettings: () -> Unit,
    modifier: Modifier = Modifier,
    list: LazyListState = rememberLazyListState(),
    page: LazyListState = rememberLazyListState(),
    viewer: MaterialViewer = PlatformViewer,
) {
    val open by model.open.collectAsStateWithLifecycle()
    val lectures by model.list.collectAsStateWithLifecycle()
    val found by model.detail.collectAsStateWithLifecycle()
    val note by model.note.collectAsStateWithLifecycle()
    val material by model.material.collectAsStateWithLifecycle()
    val refused by model.refused.collectAsStateWithLifecycle()
    val heard by model.heard.collectAsStateWithLifecycle()
    val cards by model.making.shown.collectAsStateWithLifecycle()
    val writes by model.making.state.collectAsStateWithLifecycle()
    KeepLit(heard?.playing == Playing.Sounding)
    MaterialExport(model, material)
    BackHandler(enabled = open != null && material?.step != Step.Saving, onBack = model::back)
    val lecture = open
    val detail = found?.takeIf { it.id == lecture?.session }
    val shown = lecture?.material
    // What the lecture has stays where it was scrolled while one of it is open.
    val beside = rememberSaveable(lecture?.session, saver = LazyListState.Saver) { LazyListState() }
    Panes(
        layout,
        detailOpen = lecture != null && shown == null,
        modifier,
        detailTitle = lecture?.title,
        listTitle = when {
            shown != null -> titleOf(shown)
            lecture != null -> stringResource(R.string.lectures_materials)
            else -> null
        },
        list = {
            when {
                lecture == null -> Listed(lectures, model, list)
                shown != null -> MaterialPane(shown, material, detail, model, heard, onPair, onSettings, viewer)
                else -> Beside(detail, material, model, beside)
            }
        },
        detail = {
            if (lecture == null) {
                Text(stringResource(R.string.lectures_choose), Modifier.padding(16.dp))
            } else {
                Page(lecture, detail, note, material, refused, cards, writes, model.making, model, page, alone = !layout.twoPanes, onPair, onSettings)
            }
        },
    )
}

@Composable
private fun Listed(lectures: LectureList?, actions: LectureActions, state: LazyListState) {
    if (lectures == null) {
        Text(stringResource(R.string.agenda_loading), Modifier.padding(16.dp))
        return
    }
    LazyColumn(Modifier.fillMaxSize().testTag(LECTURES_LIST), state, contentPadding = PaddingValues(16.dp)) {
        // One item whatever it says, so that nothing comes above what the list began with.
        item(key = "told") {
            when {
                lectures.read == FeedRead.AGAIN -> Text(stringResource(R.string.lectures_again))
                lectures.courses.isEmpty() ->
                    Text(stringResource(if (lectures.read == FeedRead.WHOLE) R.string.lectures_none else R.string.lectures_none_here))
            }
        }
        for (course in lectures.courses) {
            item(key = "course:${course.id}") { Heading(course.title ?: stringResource(R.string.lectures_no_course)) }
            items(course.lectures, key = { it.id }) { lecture ->
                Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { actions.open(lecture) }.padding(vertical = 4.dp)) {
                    Text(lecture.title)
                    Text(dateOf(lecture), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

/** What the lecture open has, in the pane beside its note. */
@Composable
private fun Beside(detail: LectureDetail?, material: Session?, actions: LectureActions, state: LazyListState) {
    LazyColumn(
        Modifier.fillMaxSize().testTag(LECTURE_MATERIALS),
        state,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "back") { TextButton(onClick = actions::leave) { Text(stringResource(R.string.lectures_back)) } }
        if (detail != null) has(detail, material, actions)
    }
}

/** The files, recordings and photos of [detail], each with what opens it. */
private fun LazyListScope.has(detail: LectureDetail, material: Session?, actions: LectureActions) {
    item(key = "files") { Heading(stringResource(R.string.lectures_files)) }
    if (detail.files.isEmpty()) {
        item(key = "no-files") {
            Text(
                stringResource(
                    when (detail.read) {
                        FeedRead.WHOLE -> R.string.lectures_files_none
                        FeedRead.AGAIN -> R.string.lectures_again
                        FeedRead.UNKNOWN -> R.string.lectures_files_none_here
                    },
                ),
            )
        }
    }
    items(detail.files, key = { "file:${it.attachment.id}" }) { file ->
        val opens = OpensAs.of(file)
        val (view, named) = when (opens) {
            OpensAs.SOUND -> R.string.lectures_listen to R.string.lectures_listen_named
            else -> R.string.materials_open to R.string.materials_open_named
        }
        MaterialRow(file, opens != null, actions::view, { entry -> actions.export(Subject.Shelved(entry)) }, material, view, named)
    }
    val free = material?.exporting != true
    if (detail.recordings.isNotEmpty()) {
        item(key = "recordings") { Heading(stringResource(R.string.lectures_recordings)) }
        items(detail.recordings, key = { "recording:${it.capture}" }) { recording ->
            val name = stringResource(R.string.lectures_recording, takenAt(recording.at))
            Taken(name, R.string.lectures_listen, R.string.lectures_listen_named, free) { actions.listen(recording) }
        }
    }
    if (detail.photos.isNotEmpty()) {
        item(key = "photos") { Heading(stringResource(R.string.lectures_photos)) }
        items(detail.photos, key = { "photo:${it.id}" }) { photo ->
            val name = stringResource(R.string.lectures_photo, takenAt(photo.at))
            Taken(name, R.string.materials_open, R.string.materials_open_named, free) { actions.see(photo) }
        }
    }
}

/** The row of what is called [name] after when it was taken, and the button that opens it. */
@Composable
private fun Taken(name: String, @StringRes open: Int, @StringRes openNamed: Int, enabled: Boolean, onOpen: () -> Unit) {
    val named = stringResource(openNamed, name)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(name, style = MaterialTheme.typography.bodyLarge)
        Button(onOpen, Modifier.semantics { contentDescription = named }, enabled) { Text(stringResource(open)) }
    }
}

@Composable
private fun takenAt(at: Instant?): String = at?.let(MADE_AT::format) ?: stringResource(R.string.lectures_time_unknown)

/** What the material [open] is called: what was taken by what it is and when, and a file by its name. */
@Composable
private fun titleOf(open: OpenMaterial): String = when (val taken = open.taken) {
    null -> open.name ?: stringResource(R.string.materials_unnamed)
    else -> stringResource(if (open.place is Place.Time) R.string.lectures_recording else R.string.lectures_photo, takenAt(taken.at))
}

/** The material open, once its row is found; and until then, or without one, what is known of it. */
@Composable
private fun MaterialPane(
    open: OpenMaterial,
    session: Session?,
    detail: LectureDetail?,
    model: LecturesModel,
    heard: Heard?,
    onPair: () -> Unit,
    onSettings: () -> Unit,
    viewer: MaterialViewer,
) {
    val recordingNow by model.recording.collectAsStateWithLifecycle()
    val row = detail?.files?.firstOrNull { it.attachment.id == open.key }
    val cited = Subject.Cited.blobOf(open.key) != null
    if (session != null) {
        Column(Modifier.fillMaxSize()) {
            if (!cited && row == null && detail?.read == FeedRead.WHOLE && session.step != Step.Purged) {
                Text(
                    stringResource(R.string.lectures_material_gone),
                    Modifier.padding(horizontal = 16.dp),
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (open.unfound != null && session.step is Step.Showing) {
                Text(stringResource(R.string.lectures_unfound, open.unfound), Modifier.padding(horizontal = 16.dp))
            }
            // Said beside the file being fetched, or that did not come, as beside one that plays.
            val said = saidOf(heard?.playing, recordingNow)
            Column(Modifier.padding(horizontal = 16.dp).semantics { liveRegion = LiveRegionMode.Polite }) { said.forEach { Text(stringResource(it)) } }
            MaterialOpen(session, model, onPair, onSettings, Modifier.weight(1f), title = titleOf(open), viewer = { viewing, room ->
                when (val place = open.place) {
                    is Place.InPages -> Placed(place, viewing, model, room, viewer)
                    is Place.Time -> heard?.let { HeardPane(open, it, recordingNow, detail, model, onPair, onSettings, viewing.onSave, room) }
                    Place.Whole -> PhotoView(viewing.file, titleOf(open), viewing.onLost, viewing.onSave, room)
                }
            })
        }
        return
    }
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(titleOf(open), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
        Text(
            stringResource(
                when {
                    detail == null || cited || row?.material is Material.Opens -> R.string.lectures_finding
                    row != null -> R.string.lectures_material_not_opening
                    detail.read == FeedRead.WHOLE -> R.string.lectures_material_gone
                    detail.read == FeedRead.AGAIN -> R.string.lectures_again
                    else -> R.string.lectures_material_not_here
                },
            ),
        )
        OutlinedButton(onClick = model::close) { Text(stringResource(R.string.materials_close)) }
    }
}

/** The recording [open] as it plays, with its transcript. */
@Composable
private fun HeardPane(
    open: OpenMaterial,
    heard: Heard,
    recordingNow: Boolean,
    detail: LectureDetail?,
    model: LecturesModel,
    onPair: () -> Unit,
    onSettings: () -> Unit,
    onSave: (() -> Unit)?,
    modifier: Modifier,
) {
    val blob = Subject.Cited.blobOf(open.key) ?: return
    val spoken by model.transcript.collectAsStateWithLifecycle()
    val reading by model.transcriptText.collectAsStateWithLifecycle()
    val recording = detail?.recordings?.firstOrNull { it.holds(blob) }
    Listening(blob, heard, recording, recordingNow, spoken, reading, model, onPair, onSettings, onSave, modifier)
}

/** [viewer] from [place]; for a slide once the slides are counted, as only then its page is known. */
@Composable
private fun Placed(place: Place.InPages, viewing: Viewing, actions: LectureActions, modifier: Modifier, viewer: MaterialViewer) {
    if (place is Place.Slide && place.counted == null) {
        Column(modifier) {
            Text(stringResource(R.string.lectures_counting))
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        return
    }
    // The viewer asks for the first page of as many as the document has, and then tells of each page it shows.
    val pages = remember { IntArray(1) }
    val onPage = { shown: Int ->
        if (place is Place.Slide) actions.placed(place, pages[0])
        viewing.onPage(shown)
    }
    val first = { count: Int ->
        pages[0] = count
        place.first(count)
    }
    viewer(Viewing(viewing.file, (place as? Place.Page)?.page ?: 0, onPage, viewing.onLost, first, viewing.ink, viewing.onSave), modifier)
}

/** The page of [open]: what is to be known of it, its note, the notes before, and [alone] in the window all it has. */
@Composable
private fun Page(
    open: OpenLecture,
    detail: LectureDetail?,
    reading: Reading?,
    material: Session?,
    refused: Refused?,
    cards: CardMaking.Shown?,
    writes: CardMaking.State,
    making: CardMaking,
    actions: LectureActions,
    state: LazyListState,
    alone: Boolean,
    onPair: () -> Unit,
    onSettings: () -> Unit,
) {
    val version = noteOf(open, detail)
    val note = reading?.takeIf { it.version == version }
    // The place read is kept until the text it is in is here again: a list too short for it would lose it.
    val coming = detail == null || (version != null && (note == null || note.step is LecturesModel.Text.Coming))
    val body = (note?.step as? LecturesModel.Text.Shown)?.body
    val made = cards?.of(version)
    val noCards = if (detail == null) NoCards.FEED else detail.noCardsOf(version)
    val read: (NoteVersion?) -> Unit = {
        actions.read(it)
        state.requestScrollToItem(0)
    }
    Column(Modifier.fillMaxSize()) {
        StatusArea(toldOf(open, detail, reading, refused, actions, onLatest = { read(null) }) + toldOf(writes, open.session, making), each = true)
        val words = locatorWords()
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth().testTag(LECTURE_PAGE),
            if (coming) rememberLazyListState() else state,
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "head") {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (alone) TextButton(onClick = actions::leave) { Text(stringResource(R.string.lectures_back)) }
                    Text(detail?.lecture?.title ?: open.title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                    detail?.lecture?.let { Text(listOfNotNull(dateOf(it), detail.course).joinToString(" · "), style = MaterialTheme.typography.bodySmall) }
                    if (alone && detail != null) {
                        // The rows after the note and the notes before it, from their first heading.
                        val at = 2 + (body?.blocks?.size ?: 0) + if (detail.earlier.isEmpty()) 0 else 1 + detail.earlier.size
                        OutlinedButton(onClick = { state.requestScrollToItem(at) }, enabled = !coming) {
                            Text(stringResource(R.string.lectures_to_materials))
                        }
                    }
                }
            }
            item(key = "note") {
                NoteHead(detail, version, note, actions, onPair, onSettings) {
                    if (made != null && made.of.isNotEmpty()) CardsHead(made.left, noCards, writes.writing) { making.make() }
                }
            }
            itemsIndexed(body?.blocks.orEmpty(), key = { at, _ -> "note:${version?.id}:$at" }) { _, block ->
                val card = made?.of?.get(block.id)
                NoteBlock(block, { if (card != null) CardOf(block.text.orEmpty(), card, noCards == null, writes.writing) { making.make(block.id) } }) { locator ->
                    Text(locator.text(words), style = MaterialTheme.typography.bodySmall)
                    val free = material?.exporting != true
                    if (locator is Locator.MediaTime) {
                        val named = stringResource(R.string.inbox_play_named, clock(locator.startMs))
                        OutlinedButton({ actions.cite(locator) }, Modifier.semantics { contentDescription = named }, free) { Text(stringResource(R.string.inbox_play)) }
                    } else {
                        opens(locator)?.let { jump -> OpenCited(jump, free) { actions.cite(locator) } }
                    }
                }
            }
            if (detail != null && detail.earlier.isNotEmpty()) {
                item(key = "earlier") { Heading(stringResource(R.string.lectures_notes_earlier)) }
                items(detail.earlier, key = { "earlier:${it.id}" }) { earlier ->
                    TextButton(onClick = { read(earlier) }, enabled = earlier != version) { Text(madeAt(earlier)) }
                }
            }
            if (alone && detail != null) has(detail, material, actions)
        }
    }
}

/** What the user is to know of the lecture whatever part of its page shows. */
@Composable
private fun toldOf(
    open: OpenLecture,
    detail: LectureDetail?,
    reading: Reading?,
    refused: Refused?,
    actions: LectureActions,
    onLatest: () -> Unit,
): List<StatusLine> {
    val line = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
    return buildList {
        if (detail != null && (detail.lecture == null || detail.read == FeedRead.AGAIN)) {
            val gone = when {
                detail.read == FeedRead.AGAIN -> null
                detail.trashed -> R.string.lectures_trashed
                detail.read == FeedRead.WHOLE -> R.string.lectures_gone
                else -> R.string.lectures_not_here
            }
            add(
                StatusLine("held:$gone") {
                    if (gone == null) {
                        Text(stringResource(R.string.lectures_again), line)
                    } else {
                        Text(stringResource(gone, open.title), line, color = MaterialTheme.colorScheme.error)
                    }
                },
            )
        }
        val read = open.note
        if (read != null) {
            val purged = reading == Reading(read, LecturesModel.Text.Purged)
            val latest = detail?.latestAfter(read, purged)
            if (purged || latest != null) {
                add(StatusLine("note:$purged:${latest?.id}") { NotCurrent(read, purged, latest, onLatest, line) })
            }
        }
        if (detail?.unsent == true) add(StatusLine("unsent") { Text(stringResource(R.string.lectures_unsent), line) })
        if (refused != null) {
            add(
                StatusLine("refused") {
                    val why = when (refused) {
                        Refused.NO_RECORDING -> R.string.lectures_recording_not_here
                        Refused.NOT_OPENING -> R.string.lectures_material_not_opening
                        Refused.NO_TIME -> R.string.lectures_cite_no_time
                        Refused.NO_SOUND -> R.string.lectures_cite_no_sound
                        Refused.NOT_HERE -> if (detail?.read == FeedRead.WHOLE) R.string.lectures_cite_gone else R.string.lectures_cite_not_here
                    }
                    ToldLine(stringResource(why), stringResource(R.string.lectures_cite_named), actions::dismissRefused, Modifier.padding(horizontal = 16.dp))
                },
            )
        }
    }
}

/** What the last press for cards led to, whatever part of the page shows. */
@Composable
private fun toldOf(writes: CardMaking.State, session: String, making: CardMaking): List<StatusLine> {
    val line = Modifier.padding(horizontal = 16.dp)
    return buildList {
        writes.undo?.let { undo ->
            add(
                StatusLine("undo:${undo.until}") {
                    Row(line, verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.lectures_cards_made, undo.made.size), Modifier.weight(1f))
                        TextButton(onClick = making::undo, enabled = !writes.writing) { Text(stringResource(R.string.agenda_undo)) }
                    }
                },
            )
        }
        writes.toldOn(session)?.let { told ->
            add(
                StatusLine("cards:$told") {
                    val text = when (told) {
                        CardMaking.Told.NotStored -> stringResource(R.string.lectures_cards_not_stored)
                        CardMaking.Told.NotTakenBack -> stringResource(R.string.lectures_cards_not_taken_back)
                        is CardMaking.Told.Kept -> stringResource(R.string.lectures_cards_kept, told.count)
                    }
                    ToldLine(text, stringResource(R.string.lectures_cards_named), making::dismissTold, line)
                },
            )
        }
    }
}

/** That the note [read] is not the latest, or was [purged] at the Hub, and what shows [latest], which after a purge may be an older one. */
@Composable
private fun NotCurrent(read: NoteVersion, purged: Boolean, latest: NoteVersion?, onLatest: () -> Unit, modifier: Modifier) {
    Column(modifier) {
        Text(stringResource(if (purged) R.string.lectures_note_gone else R.string.lectures_note_earlier))
        if (latest != null) {
            TextButton(onClick = onLatest) { Text(stringResource(if (latest > read) R.string.lectures_note_latest else R.string.lectures_note_left)) }
        }
    }
}

/** Which note the page shows, what the Hub warns of in it and its [cards], or why it shows none. */
@Composable
private fun NoteHead(
    detail: LectureDetail?,
    version: NoteVersion?,
    note: Reading?,
    actions: LectureActions,
    onPair: () -> Unit,
    onSettings: () -> Unit,
    cards: @Composable () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Heading(stringResource(R.string.lectures_note))
        if (version != null) {
            Text(madeAt(version), style = MaterialTheme.typography.bodySmall)
            if (detail?.status == NoteStatus.Making) Text(stringResource(R.string.lectures_note_making_new))
        }
        when (val step = note?.step) {
            null -> when {
                version != null || detail == null -> Text(stringResource(R.string.lectures_note_reading))
                else -> NoNote(detail)
            }
            is LecturesModel.Text.Coming -> {
                Text(stringResource(R.string.lectures_note_reading))
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            is LecturesModel.Text.Unavailable -> Unavailable(step.reason, actions::readAgain, onClose = null, onPair, onSettings)
            // It is told above the note, wherever in it the page is.
            LecturesModel.Text.Purged -> Unit
            LecturesModel.Text.Unreadable -> Text(stringResource(R.string.lectures_note_unreadable))
            is LecturesModel.Text.Shown -> {
                for (warning in step.body.warnings) Text(wordsOf(warning), color = MaterialTheme.colorScheme.error)
                if (step.body.blocks.isEmpty()) Text(stringResource(R.string.lectures_note_empty))
                cards()
            }
        }
    }
}

/** The making of the [left] cards a note has none of, or [why] none is made now; and where cards are changed. */
@Composable
private fun CardsHead(left: Int, why: NoCards?, writing: Boolean, onMake: () -> Unit) {
    if (why != null) {
        Text(
            stringResource(
                when (why) {
                    NoCards.FEED -> R.string.lectures_cards_not_whole
                    NoCards.SESSION -> R.string.lectures_cards_no_session
                    NoCards.EARLIER -> R.string.lectures_cards_earlier
                },
            ),
        )
    } else if (left > 0) {
        OutlinedButton(onMake, enabled = !writing) { Text(stringResource(R.string.lectures_cards_make_all, left)) }
    }
    Text(stringResource(R.string.lectures_cards_on_hub), style = MaterialTheme.typography.bodySmall)
}

/** Why there is no note, as far as the Hub said: that there is none only when all it holds is here. */
@Composable
private fun NoNote(detail: LectureDetail) {
    when (val status = detail.status) {
        NoteStatus.Making -> Text(stringResource(R.string.lectures_note_making))
        is NoteStatus.Blocked -> {
            val reasons = status.reasons.map { BLOCKED[it]?.let { words -> stringResource(words) } ?: it }
            val why = reasons.joinToString(", ").ifEmpty { stringResource(R.string.lectures_blocked_unknown) }
            Text(stringResource(R.string.lectures_note_blocked, why), color = MaterialTheme.colorScheme.error)
            Text(stringResource(R.string.lectures_note_on_hub))
        }
        NoteStatus.Failed -> {
            Text(stringResource(R.string.lectures_note_failed), color = MaterialTheme.colorScheme.error)
            Text(stringResource(R.string.lectures_note_on_hub))
        }
        NoteStatus.None -> when (detail.read) {
            FeedRead.WHOLE -> if (detail.lecture != null) Text(stringResource(R.string.lectures_note_none))
            FeedRead.AGAIN -> Text(stringResource(R.string.lectures_again))
            FeedRead.UNKNOWN -> Text(stringResource(R.string.lectures_note_none_here))
        }
    }
}

/** The Hub's blocked_reasons (summary.py) in words. */
private val BLOCKED = mapOf(
    "needs_conversion" to R.string.lectures_blocked_needs_conversion,
    "policy_blocked" to R.string.lectures_blocked_policy,
    "budget_blocked" to R.string.lectures_blocked_budget,
    "confirmation_required" to R.string.lectures_blocked_confirmation,
    "not_set_up" to R.string.lectures_blocked_not_set_up,
)

/** The Hub's WARNINGS of a lecture_note (lecture_admin.py) in words. */
private val WARNED = mapOf(
    "inputs_excluded" to R.string.lectures_warn_excluded,
    "inputs_unprocessed" to R.string.lectures_warn_unprocessed,
    "inputs_truncated" to R.string.lectures_warn_truncated,
    "inputs_cut" to R.string.lectures_warn_cut,
    "citations_refused" to R.string.lectures_warn_citations,
    "blocks_refused" to R.string.lectures_warn_blocks,
)

/** [warning] in words; by its name when this build has none for it, or it came without the count they are said with. */
@Composable
private fun wordsOf(warning: ArtifactBody.Warning): String {
    val words = WARNED[warning.code]
    val count = warning.count
    return if (words != null && count != null) stringResource(words, count) else stringResource(R.string.lectures_warn_unknown, warning.code)
}

/** How the [card] of the [question] stands, and what makes one when it [can] be made. */
@Composable
private fun CardOf(question: String, card: Card, can: Boolean, writing: Boolean, onMake: () -> Unit) {
    val refused = (card as? Card.Unmade)?.refused
    // There before a refusal is, so that a screen reader tells of one that comes.
    Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
        if (refused != null) Text(stringResource(R.string.lectures_card_refused, whyOf(refused)), color = MaterialTheme.colorScheme.error)
    }
    when {
        card is Card.Made ->
            Text(stringResource(if (card.unsent) R.string.lectures_card_made_unsent else R.string.lectures_card_made), style = MaterialTheme.typography.labelLarge)
        can -> {
            val (label, named) = when (refused) {
                null -> R.string.lectures_card_make to R.string.lectures_card_make_named
                else -> R.string.lectures_card_again to R.string.lectures_card_again_named
            }
            val described = stringResource(named, question)
            OutlinedButton(onMake, Modifier.semantics { contentDescription = described }, enabled = !writing) { Text(stringResource(label)) }
        }
    }
}

@Composable
private fun whyOf(refused: CardMaker.Refusal): String = when (val reason = refused.reason) {
    null -> stringResource(R.string.lectures_card_refused_unknown)
    // What an older Hub answers to a field it does not know (D41).
    RejectReason.SCHEMA -> stringResource(R.string.lectures_card_refused_schema)
    else -> stringResource(R.string.lectures_card_refused_other, reason.name.lowercase())
}

/** A block as the text it is, with no Markdown read in it, its [card], and where it rests on, each by [cited]. */
@Composable
private fun NoteBlock(block: ArtifactBody.Block, card: @Composable () -> Unit, cited: @Composable (Locator) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val text = block.text.orEmpty()
        when (block.type) {
            "heading" -> Text(text, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            "paragraph" -> Text(text)
            "question" -> Text(stringResource(R.string.lectures_question, text))
            else -> block.quiz?.let { Quiz(text, it) } ?: run {
                Text(block.type, style = MaterialTheme.typography.labelMedium)
                Text(text)
            }
        }
        card()
        if (block.refs.isEmpty()) {
            if (block.type != "heading") Text(stringResource(R.string.lectures_no_refs), style = MaterialTheme.typography.bodySmall)
        } else {
            for (locator in block.refs) cited(locator)
        }
    }
}

/** A quiz: its answer once asked for. */
@Composable
private fun Quiz(text: String, quiz: ArtifactBody.Quiz) {
    var shown by rememberSaveable { mutableStateOf(false) }
    Text(stringResource(R.string.lectures_question, text))
    quiz.choices.forEachIndexed { at, choice -> Text(stringResource(R.string.lectures_choice, at + 1, choice)) }
    val answer = quiz.answer
    if (answer == null && quiz.explanation == null) return
    if (!shown) {
        OutlinedButton(onClick = { shown = true }) { Text(stringResource(R.string.lectures_answer_show)) }
        return
    }
    if (answer != null) {
        val words = quiz.choices.getOrNull(answer)?.let { stringResource(R.string.lectures_choice, answer + 1, it) } ?: "${answer + 1}"
        Text(stringResource(R.string.lectures_answer, words))
    }
    quiz.explanation?.let { Text(it) }
}

@Composable
private fun Heading(text: String) = Text(text, Modifier.padding(top = 8.dp).semantics { heading() }, style = MaterialTheme.typography.titleSmall)

@Composable
private fun dateOf(lecture: Lecture): String = lecture.date?.toString() ?: stringResource(R.string.lectures_undated)

@Composable
private fun madeAt(version: NoteVersion): String = stringResource(R.string.lectures_note_made, MADE_AT.format(version.createdAt))

private val MADE_AT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of(Campus.DISPLAY_ZONE))
