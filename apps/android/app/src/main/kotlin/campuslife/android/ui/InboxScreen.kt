package campuslife.android.ui

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import campuslife.android.R
import campuslife.android.agenda.ItemCreate
import campuslife.android.campus.Campus
import campuslife.android.cards.StudyCourse
import campuslife.android.data.Excerpt
import campuslife.android.data.ExcerptSource
import campuslife.android.data.Excerpts
import campuslife.android.data.Review
import campuslife.android.data.isTooLong
import campuslife.android.keys.Act
import campuslife.android.keys.Does
import campuslife.android.lectures.Playing
import campuslife.android.lectures.Stock
import campuslife.android.lectures.Thing
import campuslife.android.lectures.isSharedText
import campuslife.android.ui.MaterialsModel.Session
import campuslife.wire.Capture
import campuslife.wire.Cell
import campuslife.wire.Inbox
import campuslife.wire.ItemKind
import campuslife.wire.Jump
import campuslife.wire.Locator
import campuslife.wire.LocatorWords
import campuslife.wire.Proposal
import campuslife.wire.Snapshot
import campuslife.wire.text
import java.io.FileNotFoundException
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** The tag of the Inbox list, whose rows are keyed by [cardKey] and [captureKey]. */
const val INBOX_LIST = "inbox_list"

fun cardKey(suggestionId: String): String = "suggestion:$suggestionId"

fun captureKey(captureId: String): String = "capture:$captureId"

/**
 * What a card's evidence reaches, in the Inbox and in "카드 복습": the excerpt of a web snapshot's text (#76 PR3), from
 * [excerpts], and what opens of the rest (#236), in [cited], the destination's own; [viewer] shows pages. [stock] is what was
 * taken in, of which a Capture's card opens its own.
 */
class EvidenceSources(
    val cited: CitedEvidence,
    val excerpts: ExcerptSource,
    val viewer: MaterialViewer = PlatformViewer,
    val stock: StateFlow<Stock?> = MutableStateFlow(null),
)

/**
 * The Inbox (#64): the open Suggestions, which take no decision here, and the unclassified Captures, each of which an Item can
 * be made of. With [sources], evidence shows its excerpt or opens in place, and what is open is saved as from the materials.
 * [courses] are those an assignment may be of. [list] is where the list is scrolled; the caller keeps it while another tab shows, as evidence stays open meanwhile.
 */
@Composable
fun InboxScreen(
    layout: AppLayout,
    model: InboxModel,
    modifier: Modifier = Modifier,
    sources: EvidenceSources? = null,
    courses: List<StudyCourse> = emptyList(),
    list: LazyListState = rememberLazyListState(),
) {
    val shown by model.shown.collectAsStateWithLifecycle()
    val begun by model.begun.collectAsStateWithLifecycle()
    val pressed by model.pressed.collectAsStateWithLifecycle()
    if (sources != null) {
        val evidence = sources.cited.evidence
        val session by evidence.material.collectAsStateWithLifecycle()
        val heard by evidence.heard.collectAsStateWithLifecycle()
        KeepLit(heard?.playing == Playing.Sounding)
        MaterialExport(evidence, session)
    }
    when (val now = shown) {
        null -> Text(stringResource(R.string.inbox_loading), modifier.besideHinge(layout.hinge).padding(16.dp))
        else -> InboxPanes(layout, now, model, modifier, begun, pressed, sources, courses, list, model::textOf)
    }
}

/**
 * [shown] as cards, and beside them or in their place the evidence opened from [sources]. The Captures [pressed] take no other
 * press. Back closes the evidence.
 */
@Composable
fun InboxPanes(
    layout: AppLayout,
    shown: Review.Shown,
    actions: InboxActions,
    modifier: Modifier = Modifier,
    begun: InboxModel.Begun = InboxModel.Begun(),
    pressed: Set<String> = emptySet(),
    sources: EvidenceSources? = null,
    courses: List<StudyCourse> = emptyList(),
    list: LazyListState = rememberLazyListState(),
    textOf: (String) -> String = { throw FileNotFoundException(it) },
) {
    val cited = sources?.cited
    val now = cited?.state?.collectAsStateWithLifecycle()?.value
    val material = now?.materialUnder(CitedEvidence.ALWAYS)
    val session = cited?.let { now?.shown(it.evidence.material.collectAsStateWithLifecycle().value, CitedEvidence.ALWAYS) }
    Panes(
        layout,
        detailOpen = session != null,
        modifier,
        detailTitle = if (session != null) titleOf(session, material) else null,
        list = {
            Column(Modifier.fillMaxSize()) {
                val lines = toldOf(shown, begun, actions)
                StatusArea(if (cited == null) lines else lines + notOpened(cited), each = true)
                Cards(shown, actions, begun, pressed, sources, session, courses, list, textOf, Modifier.weight(1f))
            }
        },
        detail = {
            if (sources != null && session != null) CitedPane(session, material, sources)
            else Text(stringResource(R.string.inbox_none_open), Modifier.padding(16.dp))
        },
    )
}

/** Why the evidence pressed did not open. */
@Composable
private fun notOpened(cited: CitedEvidence): List<StatusLine> {
    val why = refusalOf(cited, CitedEvidence.ALWAYS) ?: return emptyList()
    return listOf(
        StatusLine("evidence") {
            ToldLine(stringResource(why), stringResource(R.string.lectures_cite_named), cited::dismissRefused, Modifier.padding(horizontal = 16.dp))
        },
    )
}

/** What [begun] holds that is not in sight: what the store failed, and what was typed on a Capture that is gone. */
@Composable
private fun toldOf(shown: Review.Shown, begun: InboxModel.Begun, actions: InboxActions): List<StatusLine> {
    val line = Modifier.padding(horizontal = 16.dp)
    return buildList {
        for ((id, make) in begun.makes) {
            if (id in begun.storing || make.title.isBlank()) continue
            val gone = !shown.takes(id)
            val why = begun.failed[id]
            val told = when {
                gone -> R.string.inbox_capture_gone
                why == InboxModel.Failure.NOT_STORED -> R.string.inbox_make_lost
                why == InboxModel.Failure.TEXT_UNREADABLE -> R.string.inbox_make_unread
                else -> continue
            }
            val text = stringResource(told, make.title)
            val end = if (gone) actions::forget else actions::dismissFailed
            add(StatusLine("make:$id:$gone") { ToldLine(text, make.title, { end(id) }, line) })
        }
    }
}

/**
 * [shown] as cards: of each part the first [Inbox.ROWS], and how many more there are. While the original of the evidence open
 * is being saved, as [session] has it, nothing here takes its place.
 */
@Composable
private fun Cards(
    shown: Review.Shown,
    actions: InboxActions,
    begun: InboxModel.Begun,
    pressed: Set<String>,
    sources: EvidenceSources?,
    session: Session?,
    courses: List<StudyCourse>,
    list: LazyListState,
    textOf: (String) -> String,
    modifier: Modifier,
) {
    val words = locatorWords()
    val opens = session?.exporting != true
    val stock = sources?.stock?.collectAsStateWithLifecycle()?.value
    val on = remember(sources) { sources?.cited?.run { OnThing({ it.whole?.let(::cite) }, { evidence.export(it) }) } }
    LazyColumn(
        modifier.fillMaxWidth().testTag(INBOX_LIST),
        state = list,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (shown.cards.isEmpty() && shown.captures.isEmpty()) item(key = "empty") { Text(stringResource(R.string.inbox_empty)) }
        if (shown.cards.isNotEmpty()) {
            item(key = "suggestions") {
                Heading(stringResource(R.string.inbox_suggestions, shown.cards.size))
                Text(stringResource(R.string.inbox_suggestions_later), style = MaterialTheme.typography.bodySmall)
            }
            items(shown.cards.take(Inbox.ROWS), key = { cardKey(it.suggestion.id) }) { SuggestionCard(it, words, opens, sources) }
            more(shown.cards.size, "more:suggestions")
        }
        if (shown.captures.isNotEmpty()) {
            item(key = "captures") { Heading(stringResource(R.string.inbox_captures, shown.captures.size)) }
            items(shown.captures.take(Inbox.ROWS), key = { captureKey(it.id) }) { capture ->
                CaptureCard(capture, (begun.makes[capture.id] ?: InboxModel.Make()).of(courses), actions, courses, pressed = capture.id in pressed) {
                    for (sha256 in shown.texts[capture.id].orEmpty()) SharedWords(sha256, textOf)
                    // What it says is on the card already.
                    val (texts, held) = stock?.of(capture.id).orEmpty().filterNot { it is Thing.Words }.partition { it is Thing.File && it.entry.isSharedText }
                    val titles = titlesOf(texts + held)
                    // One card is one thing: with words of the Capture's own on it, it goes whole.
                    val words = Thing.Words(capture)
                    if (words.text.isNotEmpty()) DeletesThing(words, titleOf(words), opens)
                    else for (text in texts) DeletesThing(text, titles.getValue(text.id), opens)
                    if (on != null) for (thing in held) ThingRow(thing, on, session, name = titles.getValue(thing.id))
                }
            }
            more(shown.captures.size, "more:captures")
        }
    }
}

private fun LazyListScope.more(total: Int, key: String) {
    if (total > Inbox.ROWS) item(key = key) { Text(stringResource(R.string.inbox_more, total - Inbox.ROWS)) }
}

@Composable
private fun Heading(text: String) = Text(text, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)

@Composable
private fun SuggestionCard(card: Review.Card, words: LocatorWords, opens: Boolean, sources: EvidenceSources?) {
    val suggestion = card.suggestion
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Headline(card)
            card.carry?.let { CarryOf(it) }
            when {
                card.pairAccepted -> Text(stringResource(R.string.inbox_pair_accepted), color = MaterialTheme.colorScheme.primary)
                !suggestion.conflictsWith.isNullOrEmpty() -> Text(stringResource(R.string.inbox_conflicts))
            }
            for (locator in suggestion.locators()) Evidence(locator, card.snapshots, card.extractions, words, sources, opens) { sources?.cited?.cite(it) }
        }
    }
}

/** What accepting does, in a line, and the kind of an Item it makes. */
@Composable
private fun Headline(card: Review.Card) {
    Text(nameOf(card), style = MaterialTheme.typography.titleMedium)
    (card.suggestion.proposal() as? Proposal.NewItem)?.let { Text(kindName(it.item.kind), style = MaterialTheme.typography.labelMedium) }
}

/** What accepting does, in a line; an action this build does not know shows as one it cannot show. */
@Composable
private fun nameOf(card: Review.Card): String = when (val proposal = card.suggestion.proposal()) {
    is Proposal.NewItem -> proposal.item.title
    is Proposal.ItemPatch -> {
        val names = proposal.set.keys.map { key -> Cell.entries.firstOrNull { it.key == key }?.let { stringResource(InboxNames.cell(it)) } ?: key }
        stringResource(R.string.inbox_patch, card.patchedTitle ?: stringResource(R.string.inbox_unknown_item), names.joinToString(", "))
    }
    is Proposal.NewRelation ->
        stringResource(R.string.inbox_relation, proposal.relation.from, proposal.relation.to, proposal.relation.type.value)
    is Proposal.InkCarry -> {
        val unnamed = stringResource(R.string.materials_unnamed)
        stringResource(R.string.inbox_carry, card.carry?.from ?: unnamed, card.carry?.to ?: unnamed)
    }
    is Proposal.Unknown -> stringResource(R.string.inbox_unknown_kind, proposal.action.value)
}

/** What accepting a carry_ink does (HARNESS "필기 이월"). */
@Composable
private fun CarryOf(carry: Review.Carry) {
    if (carry.pages == 0) return Text(stringResource(R.string.inbox_carry_none), style = MaterialTheme.typography.bodySmall)
    Text(stringResource(R.string.inbox_carry_pages, carry.pages), style = MaterialTheme.typography.bodySmall)
    if (carry.met > 0) Text(stringResource(R.string.inbox_carry_met, carry.met), style = MaterialTheme.typography.bodySmall)
    Text(stringResource(R.string.inbox_carry_policy), style = MaterialTheme.typography.bodySmall)
    Text(stringResource(R.string.inbox_carry_limits), style = MaterialTheme.typography.bodySmall)
}

/**
 * Where the evidence is; for a web page what its snapshot says of the fetch (#64 decision 1), and with [sources] the
 * excerpt of its text (#76 PR3 decision 2); for the rest, with [sources], a button that opens it in place ([onCite]). A web
 * page's text is that excerpt, and opens nothing (#236 decision 13).
 */
@Composable
internal fun Evidence(
    locator: Locator,
    snapshots: Map<String, Snapshot>,
    extractions: Map<String, Excerpts.Extraction>,
    words: LocatorWords,
    sources: EvidenceSources?,
    opens: Boolean,
    onCite: (Locator) -> Unit,
) {
    Text(locator.text(words), style = MaterialTheme.typography.bodySmall)
    val page = Excerpts.pageOf(locator)?.let { snapshots[it] }
    page?.let { snapshot ->
        Text(
            stringResource(R.string.inbox_snapshot, snapshot.finalUrl, snapshot.mediaType, SHOWN_AT.format(snapshot.fetchedAt)),
            style = MaterialTheme.typography.bodySmall,
        )
    }
    if (sources == null) return
    Excerpts.ask(locator, snapshots, extractions)?.let { ask -> ExcerptOf(ask, sources) }
    if (page == null && locator !is Locator.WebSnapshot) OpensCited(locator, opens, onCite)
}

/**
 * The excerpt [ask] names, as [sources] brings it; nothing when there is none to show. One read before shows at once.
 * One that did not come says why in a line, with "다시 시도", which shows the excerpt coming until the answer.
 */
@Composable
private fun ExcerptOf(ask: Excerpts.Ask, sources: EvidenceSources) {
    val excerpts = sources.excerpts
    var attempt by remember(ask) { mutableIntStateOf(0) }
    var large by remember(ask) { mutableStateOf(false) }
    val now by produceState(excerpts.kept(ask) ?: Excerpt.Coming, ask, attempt, large) {
        if (attempt > 0 || large) value = Excerpt.Coming
        excerpts.of(ask, large).collect { value = it }
    }
    when (val shown = now) {
        Excerpt.None -> Unit
        Excerpt.Coming -> Text(stringResource(R.string.inbox_excerpt_coming), style = MaterialTheme.typography.bodySmall)
        is Excerpt.Shown -> {
            if (shown.missed) Text(stringResource(R.string.inbox_excerpt_missed), style = MaterialTheme.typography.bodySmall)
            Text(if (shown.cut) stringResource(R.string.inbox_excerpt_cut, shown.text) else shown.text)
        }
        is Excerpt.Unavailable -> {
            Text(stringResource(R.string.inbox_excerpt_unavailable), style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { attempt++ }) { Text(stringResource(R.string.materials_retry)) }
        }
        is Excerpt.Large -> {
            Text(
                stringResource(R.string.inbox_excerpt_large, Formatter.formatShortFileSize(LocalContext.current, shown.bytes)),
                style = MaterialTheme.typography.bodySmall,
            )
            TextButton(onClick = { large = true }) { Text(stringResource(R.string.materials_large_fetch)) }
        }
    }
}

/** What opens [cited], named after where in its file that is. */
@Composable
internal fun OpenCited(cited: Jump, enabled: Boolean, onOpen: () -> Unit) {
    val (label, named) = when (cited) {
        is Jump.Page -> R.string.inbox_open_page to stringResource(R.string.inbox_open_page_named, cited.page + 1L)
        is Jump.Slide -> R.string.inbox_open_slide to stringResource(R.string.inbox_open_slide_named, cited.slide)
        is Jump.Document -> R.string.inbox_open_file to stringResource(R.string.inbox_open_file_named)
        is Jump.Picture -> R.string.inbox_open_photo to stringResource(R.string.inbox_open_photo_named)
        is Jump.Media -> return
    }
    OutlinedButton(onOpen, Modifier.semantics { contentDescription = named }, enabled) { Text(stringResource(label)) }
}

/**
 * An unclassified Capture with all it says and [holds], the texts another app shared too, and [making] an Item of it: a title and one of
 * [Review.MADE_KINDS] (decision 5), and for an assignment one of [courses].
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CaptureCard(capture: Capture, making: InboxModel.Make, actions: InboxActions, courses: List<StudyCourse>, pressed: Boolean, holds: @Composable () -> Unit) {
    // Each card on the screen has a form, and the key is for the one the user is in.
    var isHere by remember { mutableStateOf(false) }
    Does(Act.SAVE, enabled = isHere && making.isWhole && !pressed) { actions.makeItem(capture.id) }
    OutlinedCard(Modifier.fillMaxWidth().onFocusChanged { isHere = it.hasFocus }) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                "${SHOWN_AT.format(capture.createdAt)} · ${stringResource(captureKindOf(capture.origin.type))}",
                style = MaterialTheme.typography.labelMedium,
            )
            capture.url?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            capture.userNote?.let { Words(it) }
            holds()
            DraftField(
                value = making.title,
                onValueChange = { title -> actions.type(capture.id) { it.copy(title = title) } },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.inbox_make_title)) },
                enabled = !pressed,
                supportingText = if (isTooLong(making.title)) ({ Text(stringResource(R.string.words_too_long)) }) else null,
                singleLine = true,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (each in Review.MADE_KINDS) {
                    FilterChip(
                        selected = making.kind == each.value,
                        onClick = { actions.type(capture.id) { it.copy(kind = each.value) } },
                        label = { Text(kindName(each)) },
                        enabled = !pressed,
                    )
                }
            }
            if (making.kind != null && ItemKind(making.kind) in ItemCreate.OF_COURSE) {
                CourseChoice(courses, making.course, enabled = !pressed) { id -> actions.type(capture.id) { it.copy(course = id) } }
                if (making.lacksCourse && courses.isNotEmpty()) Text(stringResource(R.string.create_refused_no_course), style = MaterialTheme.typography.bodySmall)
            }
            Button(
                onClick = { actions.makeItem(capture.id) },
                enabled = making.isWhole && !pressed,
            ) { Text(stringResource(R.string.inbox_make)) }
        }
    }
}

@Composable
internal fun kindName(kind: ItemKind): String = InboxNames.kind(kind)?.let { stringResource(it) } ?: kind.value

/** The words of the Locator text rule (#64 decision 6), in Korean. */
@Composable
internal fun locatorWords(): LocatorWords {
    val resources = LocalResources.current
    return remember(resources) {
        LocatorWords(
            page = { resources.getString(R.string.locator_page, it) },
            partOfPage = resources.getString(R.string.locator_part_of_page),
            slide = { resources.getString(R.string.locator_slide, it) },
            shape = { resources.getString(R.string.locator_shape, it) },
            paragraph = { resources.getString(R.string.locator_paragraph, it.toString()) },
            line = { resources.getString(R.string.locator_line, it) },
            lines = { start, end -> resources.getString(R.string.locator_lines, start, end) },
            partOfImage = resources.getString(R.string.locator_part_of_image),
            wholeFile = resources.getString(R.string.locator_whole_file),
            unknownKind = { resources.getString(R.string.inbox_unknown_kind, it) },
        )
    }
}

/** When something was taken or fetched, in the display zone. */
private val SHOWN_AT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of(Campus.DISPLAY_ZONE))
