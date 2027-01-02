package campuslife.android.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import campuslife.android.R
import campuslife.android.campus.Campus
import campuslife.android.lectures.Citable
import campuslife.android.lectures.Drawing
import campuslife.android.lectures.OpenMaterial
import campuslife.android.lectures.Place
import campuslife.android.lectures.holds
import campuslife.android.play.Player.Heard
import campuslife.android.ui.LecturesModel.Refused
import campuslife.android.ui.MaterialsModel.Session
import campuslife.android.ui.MaterialsModel.Step
import campuslife.android.ui.MaterialsModel.Subject
import campuslife.wire.Locator
import campuslife.wire.clock
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** What opens [locator] where it is cited, or plays from it, named after where in its file that is; nothing for one that names no file. */
@Composable
internal fun OpensCited(locator: Locator, enabled: Boolean, onCite: (Locator) -> Unit) {
    if (locator is Locator.MediaTime) {
        val named = stringResource(R.string.inbox_play_named, clock(locator.startMs))
        OutlinedButton({ onCite(locator) }, Modifier.semantics { contentDescription = named }, enabled) { Text(stringResource(R.string.inbox_play)) }
    } else {
        opens(locator)?.let { jump -> OpenCited(jump, enabled) { onCite(locator) } }
    }
}

/** [refused], in words. [onLecture] the files are the lecture's own; elsewhere they are those of "자료". */
@StringRes
internal fun whyOf(refused: Refused, onLecture: Boolean): Int = when (refused) {
    Refused.NO_RECORDING -> R.string.lectures_recording_not_here
    Refused.NOT_OPENING -> if (onLecture) R.string.lectures_material_not_opening else R.string.cite_not_opening
    Refused.NO_TIME -> R.string.lectures_cite_no_time
    Refused.NO_SOUND -> if (onLecture) R.string.lectures_cite_no_sound else R.string.cite_no_sound
    Refused.NOT_HERE -> R.string.lectures_cite_not_here
    Refused.GONE -> if (onLecture) R.string.lectures_cite_gone else R.string.cite_gone
}

/** What the material [open] is called: what was taken by what it is and when, and a file by its name. */
@Composable
internal fun titleOf(open: OpenMaterial): String = when (val taken = open.taken) {
    null -> open.name ?: stringResource(R.string.materials_unnamed)
    else -> {
        val what = when (open.place) {
            is Place.Time -> R.string.lectures_recording
            is Place.Piece -> R.string.things_text
            else -> R.string.lectures_photo
        }
        stringResource(what, takenAt(taken.at))
    }
}

/** What [session] is called, with [open] what it shows, or without for an original alone: its file's name. */
@Composable
internal fun titleOf(session: Session, open: OpenMaterial?): String =
    if (open == null) session.subject.name ?: stringResource(R.string.materials_unnamed) else titleOf(open)

@Composable
internal fun takenAt(at: Instant?): String = at?.let(TAKEN_AT::format) ?: stringResource(R.string.lectures_time_unknown)

private val TAKEN_AT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of(Campus.DISPLAY_ZONE))

/** Why the evidence pressed that [under] cites did not open, in words; null when there is nothing to tell. */
@Composable
internal fun refusalOf(cited: CitedEvidence, under: String?): Int? {
    val state by cited.state.collectAsStateWithLifecycle()
    val refused by cited.evidence.refused.collectAsStateWithLifecycle()
    val of = state.refused ?: state.open
    return refused?.takeIf { under != null && of?.under == under }?.let { whyOf(it, onLecture = false) }
}

/** What [sources] have open of what a card cites. */
@Composable
internal fun CitedPane(session: Session, open: OpenMaterial?, sources: EvidenceSources) {
    val found by sources.cited.found.collectAsStateWithLifecycle()
    val removed by sources.cited.evidence.removed.collectAsStateWithLifecycle()
    val gone = if (removed) stringResource(R.string.materials_removed) else null
    EvidencePane(session, open, found, sources.cited.evidence, sources.viewer, gone)
}

/**
 * The evidence [evidence] has open, wherever it was cited (#236 decision 11): how far it came, as [session] has it, and
 * once it is here, its pages, photo or sound at the place [open] names. [open] is null for an original alone, as one saved
 * for a process that ended. [found] has the recording a part that plays is of; [gone] says that its file left the list. [onClose] is
 * what its way back does.
 */
@Composable
internal fun EvidencePane(
    session: Session,
    open: OpenMaterial?,
    found: Citable?,
    evidence: EvidenceModel,
    viewer: MaterialViewer,
    gone: String?,
    onClose: () -> Unit = evidence::close,
) {
    val heard by evidence.heard.collectAsStateWithLifecycle()
    val recordingNow by evidence.recording.collectAsStateWithLifecycle()
    val title = titleOf(session, open)
    Column(Modifier.fillMaxSize()) {
        val line = Modifier.padding(horizontal = 16.dp)
        if (gone != null && session.step != Step.Purged) Text(gone, line, color = MaterialTheme.colorScheme.error)
        if (session.step is Step.Showing) {
            open?.unfound?.let { Text(stringResource(R.string.lectures_unfound, it), line) }
            open?.pastEnd?.let { Text(stringResource(R.string.lectures_past_end, it), line) }
        }
        // Said beside the file being fetched, or that did not come, as beside one that plays.
        val said = saidOf(heard?.playing, recordingNow)
        Column(line.semantics { liveRegion = LiveRegionMode.Polite }) { said.forEach { Text(stringResource(it)) } }
        MaterialOpen(session, evidence.closedBy(onClose), Modifier.weight(1f), title = title, beside = { DeletesOpen(found, session.subject.key) }, viewer = { viewing, room ->
            when (val place = open?.place) {
                null -> Unit
                is Place.InPages -> Placed(place, viewing.drawn(open.drawing, evidence, session), evidence, room, viewer)
                is Place.Time -> heard?.let { HeardPane(open, it, recordingNow, found, evidence, viewing.onSave, room) }
                is Place.Piece -> TextView(viewing.file, place.at, viewing.onPage, viewing.onLost, viewing.onSave, room, viewing.original)
                Place.Whole -> PhotoView(viewing.file, title, viewing.onLost, viewing.onSave, room, viewing.original)
            }
        })
    }
}

/** These, but for what closes the material, which is [onClose]. */
private fun MaterialActions.closedBy(onClose: () -> Unit): MaterialActions = object : MaterialActions by this {
    override fun close() = onClose()
}

/** The viewer of the document [session] shows is told how it went to draw it, as [drawing] has it, and tells [actions] how it goes. */
private fun Viewing.drawn(drawing: Drawing, actions: EvidenceActions, session: Session): Viewing {
    val attempt = (session.step as? Step.Showing)?.attempt ?: return this
    return copy(drawing = drawing, onEnded = { actions.drawingEnded(attempt, it) }, onAgain = actions::drawAgain)
}

/** The recording [open] as it plays, with its transcript. */
@Composable
private fun HeardPane(
    open: OpenMaterial,
    heard: Heard,
    recordingNow: Boolean,
    found: Citable?,
    evidence: EvidenceModel,
    onSave: (() -> Unit)?,
    modifier: Modifier,
) {
    val blob = Subject.Cited.blobOf(open.key) ?: return
    val spoken by evidence.transcript.collectAsStateWithLifecycle()
    val reading by evidence.transcriptText.collectAsStateWithLifecycle()
    val recording = found?.recordings?.firstOrNull { it.holds(blob) }
    Listening(blob, heard, recording, recordingNow, spoken, reading, evidence, onSave, modifier)
}

/** [viewer] from [place]; for a slide once the slides are counted, as only then its page is known. */
@Composable
private fun Placed(place: Place.InPages, viewing: Viewing, actions: EvidenceActions, modifier: Modifier, viewer: MaterialViewer) {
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
        if (place is Place.Slide || (place is Place.Page && pages[0] in 1..place.page)) actions.placed(place, pages[0])
        viewing.onPage(shown)
    }
    val first = { count: Int ->
        pages[0] = count
        place.first(count)
    }
    viewer(viewing.copy(page = (place as? Place.Page)?.page ?: 0, onPage = onPage, first = first), modifier)
}
