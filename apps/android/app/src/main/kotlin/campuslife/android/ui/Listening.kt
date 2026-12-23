package campuslife.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import campuslife.android.R
import campuslife.android.data.FeedRead
import campuslife.android.lectures.LectureRecording
import campuslife.android.lectures.Playing
import campuslife.android.lectures.Stop
import campuslife.android.lectures.TranscriptLine
import campuslife.android.lectures.at
import campuslife.android.lectures.lengthMs
import campuslife.android.lectures.nearest
import campuslife.android.lectures.partOf
import campuslife.android.lectures.startOf
import campuslife.android.lectures.transcript
import campuslife.android.play.Player.Heard
import campuslife.android.ui.LecturesModel.Reading
import campuslife.android.ui.LecturesModel.Spoken
import campuslife.android.ui.LecturesModel.Text as Words
import campuslife.wire.clock

/** The tag of what a recording is played with, above its transcript or first in it. */
const val PLAYER = "player"

/** The tag of the place in the recording. */
const val PLAYER_SLIDER = "player-slider"

/** The tag of the lines of the transcript. */
const val TRANSCRIPT = "transcript"

/** The least room, at type of its usual size, that what plays stays in view in; in less it scrolls with the transcript. */
private val APART_FROM = 360.dp

/**
 * The audio file [blob] as [heard], a part of [recording] when the rows here say so, with the transcript of it (#179
 * decisions 4 and 11): a line pressed plays from its time, though it was silent, and the bar moves the place and no more.
 * The times of a recording are of the whole of it when its timeline tells where its parts begin. [onSave] keeps the
 * original of one that does not play.
 */
@Composable
internal fun Listening(
    blob: String,
    heard: Heard,
    recording: LectureRecording?,
    recordingNow: Boolean,
    spoken: Spoken?,
    reading: Reading?,
    actions: EvidenceActions,
    onPair: () -> Unit,
    onSettings: () -> Unit,
    onSave: (() -> Unit)?,
    modifier: Modifier,
) {
    val startMs = recording?.startOf(blob)
    val of = spoken?.takeIf { it.blob == blob }
    val step = reading?.step.takeIf { of != null }
    val lines = remember(step) { (step as? Words.Shown)?.body?.transcript(blob).orEmpty() }
    val list = rememberLazyListState()
    val now = lines.at(heard.ms)
    BoxWithConstraints(modifier) {
        val apart = maxHeight >= APART_FROM * LocalDensity.current.fontScale
        val controls = @Composable { Controls(heard, startMs, recording?.takeIf { startMs != null }?.lengthMs, recording?.partOf(blob), recordingNow, actions, onSave) }
        // What stands above the lines in the list: the player when it is not apart, and what is said of the transcript.
        val above = if (apart) 1 else 2
        LaunchedEffect(lines, heard.placed) {
            // At the start the player is what is to be seen, which in a low window the lines would push out.
            val line = lines.nearest(heard.ms).takeIf { it > 0 } ?: return@LaunchedEffect
            val to = above + line
            if (list.layoutInfo.visibleItemsInfo.none { it.index == to }) list.scrollToItem(to)
        }
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (apart) controls()
            LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag(TRANSCRIPT), list) {
                if (!apart) item(key = "player") { controls() }
                item(key = "told") { TranscriptTold(of, step, lines, actions, onPair, onSettings) }
                itemsIndexed(lines) { at, line -> Line(line, startMs ?: 0L, at == now, actions) }
            }
        }
    }
}

/**
 * Plays and stops, and where it is: on a recording [startMs] into which the part open begins, or in the file alone. The
 * bar of a recording stays by a part that does not play, as the others are gone to with it.
 */
@Composable
private fun Controls(
    heard: Heard,
    startMs: Long?,
    wholeMs: Long?,
    part: Pair<Long, Long>?,
    recordingNow: Boolean,
    actions: EvidenceActions,
    onSave: (() -> Unit)?,
) {
    val playing = heard.playing
    Column(Modifier.fillMaxWidth().testTag(PLAYER), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val whole = startMs != null && wholeMs != null
        val from = if (whole) startMs else 0L
        val length = if (whole) wholeMs else heard.lengthMs
        var dragged by remember { mutableStateOf<Float?>(null) }
        val at = dragged?.toLong() ?: (from + heard.ms)
        val said = if (length == null) clock(at) else stringResource(R.string.player_at, clock(at), clock(length))
        if (!whole && part != null) Text(stringResource(R.string.player_part, part.first, part.second))
        Text(said)
        if (length != null && length > 0 && (whole || playing !is Playing.Unplayable)) {
            val named = stringResource(R.string.player_slider)
            Slider(
                value = at.toFloat().coerceIn(0f, length.toFloat()),
                onValueChange = { dragged = it },
                onValueChangeFinished = {
                    dragged?.toLong()?.let { if (whole) actions.goTo(it) else actions.seek(it) }
                    dragged = null
                },
                valueRange = 0f..length.toFloat(),
                modifier = Modifier.testTag(PLAYER_SLIDER).semantics {
                    contentDescription = named
                    stateDescription = said
                },
            )
        }
        if (playing is Playing.Waiting) Text(stringResource(R.string.player_opening))
        when (playing) {
            is Playing.Paused, is Playing.Undecided -> Button(onClick = actions::play, enabled = !recordingNow) { Text(stringResource(R.string.player_play)) }
            // The pane says that it does not play.
            is Playing.Unplayable -> if (onSave != null) OutlinedButton(onClick = onSave) { Text(stringResource(R.string.materials_save)) }
            is Playing.Waiting, Playing.Sounding -> Button(onClick = actions::pause) { Text(stringResource(R.string.player_pause)) }
        }
    }
}

/** That it is the transcript, and why there is none to read. */
@Composable
private fun TranscriptTold(
    spoken: Spoken?,
    step: Words?,
    lines: List<TranscriptLine>,
    actions: EvidenceActions,
    onPair: () -> Unit,
    onSettings: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.transcript), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
        when (step) {
            null -> if (spoken != null && spoken.version == null) {
                val none = when (spoken.read) {
                    FeedRead.WHOLE -> R.string.transcript_none
                    FeedRead.AGAIN -> R.string.lectures_again
                    FeedRead.UNKNOWN -> R.string.transcript_none_here
                }
                Text(stringResource(none))
            } else {
                Text(stringResource(R.string.transcript_reading))
            }
            is Words.Coming -> {
                Text(stringResource(R.string.transcript_reading))
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            is Words.Unavailable -> Unavailable(step.reason, actions::readTranscriptAgain, onClose = null, onPair, onSettings)
            Words.Purged -> Text(stringResource(R.string.transcript_purged))
            Words.Unreadable -> Text(stringResource(R.string.transcript_unreadable))
            is Words.Shown -> if (lines.isEmpty()) Text(stringResource(R.string.transcript_empty))
        }
    }
}

/** A line of the transcript at its time of a recording that [fromMs] into it this file begins; [now] is heard. */
@Composable
private fun Line(line: TranscriptLine, fromMs: Long, now: Boolean, actions: EvidenceActions) {
    val startMs = line.startMs
    val said = stringResource(R.string.transcript_now)
    val shown = if (now) {
        Modifier.background(MaterialTheme.colorScheme.secondaryContainer).semantics {
            selected = true
            stateDescription = said
        }
    } else {
        Modifier
    }
    val goes = if (startMs == null) {
        Modifier.semantics(mergeDescendants = true) {}
    } else {
        Modifier.clickable(onClickLabel = stringResource(R.string.transcript_go)) { actions.playFrom(startMs) }
    }
    Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).then(shown).then(goes).padding(vertical = 4.dp)) {
        if (startMs != null) Text(clock(fromMs + startMs), style = MaterialTheme.typography.bodySmall)
        Text(line.text)
    }
}

/** Why it does not sound, when the user did not stop it; empty when there is nothing to say. */
internal fun saidOf(playing: Playing?, recordingNow: Boolean): List<Int> = when {
    playing == null -> emptyList()
    playing is Playing.Unplayable -> listOfNotNull(R.string.player_absent.takeIf { playing.absent }, R.string.player_unplayable)
    recordingNow -> listOf(R.string.player_recording)
    playing !is Playing.Paused -> emptyList()
    else -> listOfNotNull(
        when (playing.why) {
            null -> null
            Stop.RECORDING -> R.string.player_recorded
            Stop.OTHER_SOUND -> R.string.player_other_sound
            Stop.HEADPHONES -> R.string.player_headphones
            Stop.AWAY -> R.string.player_away
            Stop.END -> R.string.player_end
            Stop.GAP -> R.string.player_gap
            Stop.NEXT -> R.string.player_next
            Stop.PAST_END -> R.string.player_past_end
            Stop.ABSENT -> R.string.player_absent
            Stop.BROKE_OFF -> R.string.player_broke_off
        },
    )
}

/** Keeps the screen lit while there is sound ([lit]): a dark screen stops it, as one that is left does. */
@Composable
internal fun KeepLit(lit: Boolean) {
    val view = LocalView.current
    DisposableEffect(view, lit) {
        view.keepScreenOn = lit
        onDispose { view.keepScreenOn = false }
    }
}
