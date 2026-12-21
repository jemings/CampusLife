package campuslife.android.ui

import android.text.format.Formatter
import androidx.activity.compose.BackHandler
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
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import campuslife.android.R
import campuslife.android.campus.Campus
import campuslife.android.data.Excerpt
import campuslife.android.data.ExcerptSource
import campuslife.android.data.Excerpts
import campuslife.android.data.Review
import campuslife.android.sync.MaterialFiles.Reason
import campuslife.wire.Capture
import campuslife.wire.Cell
import campuslife.wire.Edits
import campuslife.wire.Inbox
import campuslife.wire.ItemKind
import campuslife.wire.Locator
import campuslife.wire.LocatorWords
import campuslife.wire.Proposal
import campuslife.wire.text
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.launch

/** The tag of the Inbox list, whose rows are keyed by [cardKey] and [captureKey]. */
const val INBOX_LIST = "inbox_list"

/** The tag of the count on the Inbox tab. */
const val INBOX_BADGE = "inbox_badge"

fun cardKey(suggestionId: String): String = "suggestion:$suggestionId"

fun captureKey(captureId: String): String = "capture:$captureId"

/**
 * What an Inbox card's evidence reaches (#76 PR3): the excerpt of a web snapshot's text, from [excerpts], and a cited
 * PDF page, opened in [citations], the Inbox's own materials model. [onPair] and [onSettings] go to the tabs a reason
 * asks the user to visit; [viewer] shows the page.
 */
class EvidenceSources(
    val citations: MaterialsModel,
    val excerpts: ExcerptSource,
    val onPair: () -> Unit,
    val onSettings: () -> Unit,
    val viewer: MaterialViewer = PlatformViewer,
)

/**
 * The Inbox (#64): the open Suggestions and the unclassified Captures, and the decisions taken on them. With [sources],
 * evidence shows its excerpt and opens its page, and a cited page's save asks where as "Hub의 자료" does. [list] is where
 * the list is scrolled; the caller keeps it while another tab shows, as a cited page stays open meanwhile.
 */
@Composable
fun InboxScreen(
    model: InboxModel,
    modifier: Modifier = Modifier,
    sources: EvidenceSources? = null,
    list: LazyListState = rememberLazyListState(),
    onOpenItem: (String) -> Unit = {},
) {
    val shown by model.shown.collectAsStateWithLifecycle()
    val pressed by model.pressed.collectAsStateWithLifecycle()
    if (sources != null) {
        val session by sources.citations.session.collectAsStateWithLifecycle()
        MaterialExport(sources.citations, session)
    }
    when (val now = shown) {
        null -> Text(stringResource(R.string.inbox_loading), modifier.padding(16.dp))
        else -> InboxList(now, model, modifier, pressed.keys, sources, list, onOpenItem)
    }
}

/** The Inbox tab's name, with how many wait on the user (decision 11). */
@Composable
fun InboxTabLabel(awaiting: Int) {
    BadgedBox(badge = { if (awaiting > 0) Badge { Text("$awaiting", Modifier.testTag(INBOX_BADGE)) } }) {
        Text(stringResource(R.string.tab_inbox))
    }
}

/**
 * [shown] as cards: of each part the first [Inbox.ROWS], as the Hub's review page draws, and how many more there are.
 * Below them, how each Suggestion this device decided ended once it left the Inbox (decision 3). The cards and
 * Captures [pressed] take no other press. The editor stays until the Outbox takes its accept; one it does not take
 * is told in the editor, with the edits kept. A page opened from [sources] shows in place of the list, which keeps
 * where it was in [list] for Back.
 */
@Composable
fun InboxList(
    shown: Review.Shown,
    actions: InboxActions,
    modifier: Modifier = Modifier,
    pressed: Set<String> = emptySet(),
    sources: EvidenceSources? = null,
    list: LazyListState = rememberLazyListState(),
    onOpenItem: (String) -> Unit = {},
) {
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var accepting by remember { mutableStateOf<String?>(null) }
    var notSent by remember { mutableStateOf<String?>(null) }
    val ui = rememberCoroutineScope()
    val edited = editing?.let(shown::card)?.takeIf { card ->
        val id = card.suggestion.id
        card.form != null && (card.decision.takesDecision() || id == accepting || id == notSent)
    }
    fun close() {
        editing = null
        notSent = null
    }
    BackHandler(enabled = edited != null) { close() }
    val open = sources?.let { it.citations.session.collectAsStateWithLifecycle().value }
    if (sources != null && open != null) {
        MaterialOpen(open, sources.citations, sources.onPair, sources.onSettings, modifier, sources.viewer)
        return
    }
    if (edited != null) {
        val id = edited.suggestion.id
        AcceptEditor(
            edited,
            busy = id == accepting || id in pressed,
            notSent = id == notSent,
            onAccept = { changes ->
                notSent = null
                accepting = id
                actions.accept(id, changes) { queued ->
                    ui.launch {
                        accepting = null
                        if (queued) close() else notSent = id
                    }
                }
            },
            onCancel = { close() },
            modifier = modifier,
        )
        return
    }
    val words = locatorWords()
    LazyColumn(
        modifier.fillMaxSize().testTag(INBOX_LIST),
        state = list,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (shown.cards.isEmpty() && shown.captures.isEmpty()) item(key = "empty") { Text(stringResource(R.string.inbox_empty)) }
        if (shown.cards.isNotEmpty()) {
            item(key = "suggestions") { Heading(stringResource(R.string.inbox_suggestions, shown.cards.size)) }
            items(shown.cards.take(Inbox.ROWS), key = { cardKey(it.suggestion.id) }) { card ->
                SuggestionCard(card, words, actions, pressed = card.suggestion.id in pressed, sources, onOpenItem) { editing = card.suggestion.id }
            }
            more(shown.cards.size, "more:suggestions")
        }
        if (shown.captures.isNotEmpty()) {
            item(key = "captures") { Heading(stringResource(R.string.inbox_captures, shown.captures.size)) }
            items(shown.captures.take(Inbox.ROWS), key = { captureKey(it.id) }) { capture ->
                CaptureCard(capture, actions, pressed = capture.id in pressed)
            }
            more(shown.captures.size, "more:captures")
        }
        if (shown.decided.isNotEmpty()) {
            item(key = "decided") { Heading(stringResource(R.string.inbox_decided)) }
            items(shown.decided, key = { "decided:${it.suggestion.id}" }) { card ->
                SuggestionCard(card, words, actions, pressed = false, sources, onOpenItem) {}
            }
        }
    }
}

private fun LazyListScope.more(total: Int, key: String) {
    if (total > Inbox.ROWS) item(key = key) { Text(stringResource(R.string.inbox_more, total - Inbox.ROWS)) }
}

@Composable
private fun Heading(text: String) = Text(text, style = MaterialTheme.typography.titleSmall)

/** Whether a card takes a decision now: open, or refused and made again as a new Mutation (decision 8). */
private fun Review.Decision.takesDecision(): Boolean = this == Review.Decision.Open || this is Review.Decision.Refused

@Composable
private fun SuggestionCard(
    card: Review.Card,
    words: LocatorWords,
    actions: InboxActions,
    pressed: Boolean,
    sources: EvidenceSources?,
    onOpenItem: (String) -> Unit,
    onEdit: () -> Unit,
) {
    val suggestion = card.suggestion
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Headline(card)
            when {
                card.pairAccepted -> Text(stringResource(R.string.inbox_pair_accepted), color = MaterialTheme.colorScheme.primary)
                !suggestion.conflictsWith.isNullOrEmpty() -> Text(stringResource(R.string.inbox_conflicts))
            }
            for (locator in suggestion.locators()) Evidence(locator, card, words, sources)
            DecisionOf(card, actions, pressed, onEdit)
            // #117: the Item an accept made, this device's or another's, on the "할 일" tab, or that this device lacks it.
            card.acceptedItemId?.let { id -> TextButton(onClick = { onOpenItem(id) }) { Text(stringResource(R.string.inbox_open_item)) } }
        }
    }
}

/** What accepting does, in a line; an action this build does not know shows as one it cannot show. */
@Composable
internal fun Headline(card: Review.Card) {
    when (val proposal = card.suggestion.proposal()) {
        is Proposal.NewItem -> {
            Text(proposal.item.title, style = MaterialTheme.typography.titleMedium)
            Text(kindName(proposal.item.kind), style = MaterialTheme.typography.labelMedium)
        }
        is Proposal.ItemPatch -> {
            val names = proposal.set.keys.map { key -> Cell.entries.firstOrNull { it.key == key }?.let { stringResource(InboxNames.cell(it)) } ?: key }
            val item = card.patchedTitle ?: stringResource(R.string.inbox_unknown_item)
            Text(stringResource(R.string.inbox_patch, item, names.joinToString(", ")), style = MaterialTheme.typography.titleMedium)
        }
        is Proposal.NewRelation -> Text(
            stringResource(R.string.inbox_relation, proposal.relation.from, proposal.relation.to, proposal.relation.type.value),
            style = MaterialTheme.typography.titleMedium,
        )
        is Proposal.Unknown -> Text(stringResource(R.string.inbox_unknown_kind, proposal.action.value), style = MaterialTheme.typography.titleMedium)
    }
}

/**
 * Where the evidence is; for a web page what its snapshot says of the fetch (#64 decision 1), and with [sources] the
 * excerpt of its text (#76 PR3 decision 2); for a PDF page, with [sources], a button that opens it there.
 */
@Composable
private fun Evidence(locator: Locator, card: Review.Card, words: LocatorWords, sources: EvidenceSources?) {
    Text(locator.text(words), style = MaterialTheme.typography.bodySmall)
    Excerpts.pageOf(locator)?.let { card.snapshots[it] }?.let { snapshot ->
        Text(
            stringResource(R.string.inbox_snapshot, snapshot.finalUrl, snapshot.mediaType, SHOWN_AT.format(snapshot.fetchedAt)),
            style = MaterialTheme.typography.bodySmall,
        )
    }
    if (sources == null) return
    Excerpts.ask(locator, card.snapshots, card.extractions)?.let { ask -> ExcerptOf(ask, sources) }
    CitedPage.of(locator)?.let { cited -> OpenPage(cited, sources) }
}

/**
 * The excerpt [ask] names, as [sources] brings it; nothing when there is none to show. One read before shows at once.
 * One that did not come says why in a line, with what leads on: "다시 시도", which shows the excerpt coming until the
 * answer, or the tab that mends the reason. A large body asks first.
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
            Text(
                stringResource(R.string.inbox_excerpt_unavailable, stringResource(excerptReason(shown.reason))),
                style = MaterialTheme.typography.bodySmall,
            )
            when (shown.reason) {
                Reason.NOT_PAIRED, Reason.UNAUTHORIZED, Reason.OTHER_HUB ->
                    TextButton(onClick = sources.onPair) { Text(stringResource(R.string.materials_to_pairing)) }
                Reason.NO_ROOM -> TextButton(onClick = sources.onSettings) { Text(stringResource(R.string.materials_to_settings)) }
                Reason.OFFLINE, Reason.DAMAGED, Reason.CLEARED ->
                    TextButton(onClick = { attempt++ }) { Text(stringResource(R.string.materials_retry)) }
                Reason.NOT_ON_HUB -> Unit
            }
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

/** Why an excerpt did not come, in a few words that ask for nothing the card does not offer. */
private fun excerptReason(reason: Reason): Int = when (reason) {
    Reason.NOT_PAIRED -> R.string.inbox_excerpt_reason_not_paired
    Reason.OFFLINE -> R.string.inbox_excerpt_reason_offline
    Reason.NOT_ON_HUB -> R.string.inbox_excerpt_reason_not_on_hub
    Reason.UNAUTHORIZED -> R.string.inbox_excerpt_reason_unauthorized
    Reason.OTHER_HUB -> R.string.inbox_excerpt_reason_other_hub
    Reason.DAMAGED -> R.string.inbox_excerpt_reason_damaged
    Reason.NO_ROOM -> R.string.inbox_excerpt_reason_no_room
    Reason.CLEARED -> R.string.inbox_excerpt_reason_cleared
}

/** Opens the cited page [cited] in [sources]' model, which names it after its file. */
@Composable
private fun OpenPage(cited: CitedPage, sources: EvidenceSources) {
    val named = stringResource(R.string.inbox_open_page_named, cited.page + 1)
    OutlinedButton(
        onClick = { sources.citations.cite(cited) },
        modifier = Modifier.semantics { contentDescription = named },
    ) { Text(stringResource(R.string.inbox_open_page)) }
}

@Composable
private fun DecisionOf(card: Review.Card, actions: InboxActions, pressed: Boolean, onEdit: () -> Unit) {
    when (val decision = card.decision) {
        Review.Decision.Open -> Decisions(card, actions, pressed, onEdit)
        is Review.Decision.Refused -> {
            Text(
                stringResource(R.string.inbox_refused, stringResource(InboxNames.reason(decision.reason))),
                color = MaterialTheme.colorScheme.error,
            )
            var again by rememberSaveable(card.suggestion.id) { mutableStateOf(false) }
            if (again) {
                Decisions(card, actions, pressed, onEdit)
            } else {
                OutlinedButton(onClick = { again = true }) { Text(stringResource(R.string.inbox_decide_again)) }
            }
        }
        Review.Decision.Sending -> Text(stringResource(R.string.inbox_sending))
        is Review.Decision.Accepted -> Text(
            decision.item?.let { stringResource(R.string.inbox_accepted_item, it.title, kindName(it.kind)) }
                ?: stringResource(R.string.inbox_accepted),
        )
        Review.Decision.Dismissed -> Text(stringResource(R.string.inbox_dismissed))
        Review.Decision.Superseded -> Text(stringResource(R.string.inbox_superseded))
    }
}

/**
 * Accepting as proposed, which only a card whose form takes its proposal unedited offers; accepting edited, which a
 * card with a form offers; and dismissing, which every card offers. What the form refuses of the proposal is told.
 * While [pressed], none takes a press.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Decisions(card: Review.Card, actions: InboxActions, pressed: Boolean, onEdit: () -> Unit) {
    val id = card.suggestion.id
    val unedited = remember(card.form) { card.form?.edits(emptyMap()) }
    if (unedited is Edits.Invalid) Text(stringResource(InboxNames.rule(unedited.rule)), color = MaterialTheme.colorScheme.error)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        card.form?.let { form ->
            if (unedited is Edits.Ok) Button(onClick = { actions.accept(id) }, enabled = !pressed) { Text(stringResource(R.string.inbox_accept)) }
            if (form.cells.isNotEmpty()) OutlinedButton(onClick = onEdit, enabled = !pressed) { Text(stringResource(R.string.inbox_edit)) }
        }
        TextButton(onClick = { actions.dismiss(id) }, enabled = !pressed) { Text(stringResource(R.string.inbox_dismiss)) }
    }
}

/** An unclassified Capture, and making an Item of it: a title and one of the six kinds (decision 5). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CaptureCard(capture: Capture, actions: InboxActions, pressed: Boolean) {
    var title by rememberSaveable(capture.id) { mutableStateOf("") }
    var kind by rememberSaveable(capture.id) { mutableStateOf<String?>(null) }
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                "${SHOWN_AT.format(capture.createdAt)} · ${stringResource(captureKindOf(capture.origin.type))}",
                style = MaterialTheme.typography.labelMedium,
            )
            capture.url?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            capture.userNote?.let { Text(it) }
            OutlinedTextField(
                value = title,
                onValueChange = { title = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.inbox_make_title)) },
                singleLine = true,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (each in Review.MADE_KINDS) {
                    FilterChip(selected = kind == each.value, onClick = { kind = each.value }, label = { Text(kindName(each)) })
                }
            }
            val chosen = kind
            Button(
                onClick = { if (chosen != null) actions.makeItem(capture.id, title.trim(), ItemKind(chosen)) },
                enabled = title.isNotBlank() && chosen != null && !pressed,
            ) { Text(stringResource(R.string.inbox_make)) }
        }
    }
}

@Composable
internal fun kindName(kind: ItemKind): String = InboxNames.kind(kind)?.let { stringResource(it) } ?: kind.value

/** The words of the Locator text rule (#64 decision 6), in Korean. */
@Composable
private fun locatorWords(): LocatorWords {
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
