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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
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
import campuslife.android.campus.Campus
import campuslife.android.data.Excerpt
import campuslife.android.data.ExcerptSource
import campuslife.android.data.Excerpts
import campuslife.android.data.Review
import campuslife.android.lectures.Playing
import campuslife.android.sync.MaterialFiles.Reason
import campuslife.android.ui.InboxModel.Press
import campuslife.android.ui.MaterialsModel.Session
import campuslife.wire.Capture
import campuslife.wire.Cell
import campuslife.wire.CellValue
import campuslife.wire.Edits
import campuslife.wire.Inbox
import campuslife.wire.ItemKind
import campuslife.wire.Jump
import campuslife.wire.Locator
import campuslife.wire.LocatorWords
import campuslife.wire.Proposal
import campuslife.wire.Snapshot
import campuslife.wire.text
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** The tag of the Inbox list, whose rows are keyed by [cardKey] and [captureKey]. */
const val INBOX_LIST = "inbox_list"

fun cardKey(suggestionId: String): String = "suggestion:$suggestionId"

fun captureKey(captureId: String): String = "capture:$captureId"

/**
 * What a card's evidence reaches, in the Inbox and in "카드 복습": the excerpt of a web snapshot's text (#76 PR3), from
 * [excerpts], and what opens of the rest (#236), in [cited], the destination's own. [onPair] and [onSettings] go to the
 * tabs a reason asks the user to visit; [viewer] shows pages.
 */
class EvidenceSources(
    val cited: CitedEvidence,
    val excerpts: ExcerptSource,
    val onPair: () -> Unit,
    val onSettings: () -> Unit,
    val viewer: MaterialViewer = PlatformViewer,
)

/**
 * The Inbox (#64): the open Suggestions and the unclassified Captures, and the decisions taken on them. With [sources],
 * evidence shows its excerpt or opens in place, and what is open is saved as from "Hub의 자료". [list] is where the list is
 * scrolled; the caller keeps it while another tab shows, as evidence stays open meanwhile.
 */
@Composable
fun InboxScreen(
    layout: AppLayout,
    model: InboxModel,
    modifier: Modifier = Modifier,
    sources: EvidenceSources? = null,
    list: LazyListState = rememberLazyListState(),
    onOpenItem: (String) -> Unit = {},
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
        else -> InboxPanes(layout, now, model, modifier, begun, pressed.keys, sources, list, onOpenItem)
    }
}

/**
 * [shown] as cards, and beside them or in their place what is open: evidence opened from [sources], over the editor of the
 * card [begun] names, which is there again once the evidence closes. The cards and Captures [pressed] take no other press.
 * The editor stays until the Outbox takes its accept; one it does not take is told there, or above the list once the
 * editor is on another card, with the edits kept. Back closes the evidence, then the editor.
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
    list: LazyListState = rememberLazyListState(),
    onOpenItem: (String) -> Unit = {},
) {
    val open = begun.open?.let { id -> begun.edits[id]?.let { id to it } }
    val cited = sources?.cited
    val now = cited?.state?.collectAsStateWithLifecycle()?.value
    val material = now?.materialUnder(CitedEvidence.ALWAYS)
    val session = cited?.let { now?.shown(it.evidence.material.collectAsStateWithLifecycle().value, CitedEvidence.ALWAYS) }
    val edit: (String, String) -> Unit = { id, name ->
        // The evidence would cover the editor. One whose original is being saved stays until that is told.
        if (session?.exporting != true) cited?.close()
        actions.edit(id, name)
    }
    BackHandler(enabled = open != null && session == null, onBack = actions::close)
    Panes(
        layout,
        detailOpen = session != null || open != null,
        modifier,
        detailTitle = if (session != null) titleOf(session, material) else open?.second?.name,
        list = {
            Column(Modifier.fillMaxSize()) {
                val lines = toldOf(shown, begun, actions, edit)
                StatusArea(if (cited == null) lines else lines + notOpened(cited), each = true)
                Cards(shown, actions, begun, pressed, sources, session, list, Modifier.weight(1f), onOpenItem, edit)
            }
        },
        detail = {
            when {
                sources != null && session != null -> CitedPane(session, material, sources)
                // Each card from its top, its fields its own.
                open != null -> key(open.first) { Editor(open.first, open.second, shown, actions, begun, pressed) }
                else -> Text(stringResource(R.string.inbox_none_open), Modifier.padding(16.dp))
            }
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

@Composable
private fun Editor(id: String, edit: InboxModel.Edit, shown: Review.Shown, actions: InboxActions, begun: InboxModel.Begun, pressed: Set<String>) {
    val card = shown.card(id)
    if (card?.form == null || begun.isGone(id, shown)) {
        KeptEdit(edit, gone = !shown.awaits(id), onClose = actions::close)
        return
    }
    AcceptEditor(
        card,
        edit,
        busy = id in begun.storing || id in pressed,
        notSent = begun.failed[id] == Press.ACCEPT,
        onChange = actions::change,
        onAccept = { actions.accept(id) },
        onCancel = actions::close,
    )
}

/** Whether what was begun on the Suggestion or the Capture [id] can no longer be sent: decided elsewhere, or gone from the Hub. */
private fun InboxModel.Begun.isGone(id: String, shown: Review.Shown): Boolean =
    id !in storing && !shown.takesDecision(id) && !shown.awaits(id)

/**
 * What was typed on a card that is not here to be edited, which can still be read and copied: it says whether the card is
 * [gone] and takes no accept any more, or has only not come from the Hub again, and then there is nothing to close it with.
 */
@Composable
private fun KeptEdit(edit: InboxModel.Edit, gone: Boolean, onClose: () -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(edit.name, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        if (gone) Text(stringResource(R.string.inbox_gone), color = MaterialTheme.colorScheme.error) else Text(stringResource(R.string.inbox_awaited))
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((cell, value) in edit.changes) Text("${stringResource(InboxNames.cell(cell))} · ${said(value)}")
            }
        }
        if (gone) OutlinedButton(onClick = onClose) { Text(stringResource(R.string.create_lost_dismiss)) }
    }
}

@Composable
private fun said(value: CellValue): String = when (value) {
    CellValue.Empty -> ""
    is CellValue.Text -> value.text
    is CellValue.When -> "${value.date} ${value.time}"
    is CellValue.Flag -> stringResource(if (value.on) R.string.inbox_on else R.string.inbox_off)
    is CellValue.OfProgress -> stringResource(InboxNames.progress(value.progress))
    is CellValue.OfPriority -> stringResource(InboxNames.priority(value.priority))
}

/**
 * What [begun] holds that is not in sight: a decision the store failed, and what was typed on what is gone, or is not here
 * again yet, which on a device whose sync has stopped it may never be.
 */
@Composable
private fun toldOf(shown: Review.Shown, begun: InboxModel.Begun, actions: InboxActions, onEdit: (String, String) -> Unit): List<StatusLine> {
    val line = Modifier.padding(horizontal = 16.dp)
    return buildList {
        for ((id, edit) in begun.edits) {
            if (id == begun.open || id in begun.storing) continue
            val gone = begun.isGone(id, shown)
            if (shown.awaits(id)) {
                if (edit.changes.isEmpty()) continue
                add(awaited("edit:$id", R.string.inbox_edit_awaited, edit.name, { actions.forget(id) }, onOpen = { onEdit(id, edit.name) }))
                continue
            }
            if (!gone && begun.failed[id] != Press.ACCEPT) continue
            val text = stringResource(if (gone) R.string.inbox_edit_gone else R.string.inbox_edit_lost, edit.name)
            val end = if (gone) actions::forget else actions::dismissFailed
            add(StatusLine("edit:$id:$gone") { ToldLine(text, edit.name, { end(id) }, line, onOpen = { onEdit(id, edit.name) }) })
        }
        for ((id, make) in begun.makes) {
            if (id in begun.storing || make.title.isBlank()) continue
            val gone = begun.isGone(id, shown)
            if (shown.awaits(id)) {
                add(awaited("make:$id", R.string.inbox_make_awaited, make.title, { actions.forget(id) }))
                continue
            }
            if (!gone && id !in begun.failed) continue
            val text = stringResource(if (gone) R.string.inbox_capture_gone else R.string.inbox_make_lost, make.title)
            val end = if (gone) actions::forget else actions::dismissFailed
            add(StatusLine("make:$id:$gone") { ToldLine(text, make.title, { end(id) }, line) })
        }
        for (card in shown.cards) {
            val id = card.suggestion.id
            val lost = begun.failed[id] ?: continue
            // An accept with edits is told with them, above.
            if ((lost == Press.ACCEPT && id in begun.edits) || !card.decision.takesDecision()) continue
            val name = nameOf(card)
            val text = stringResource(if (lost == Press.DISMISS) R.string.inbox_dismiss_lost else R.string.inbox_decision_lost, name)
            add(StatusLine("decision:$id") { ToldLine(text, name, { actions.dismissFailed(id) }, line) })
        }
    }
}

/**
 * [shown] as cards: of each part the first [Inbox.ROWS], as the Hub's review page draws, and how many more there are.
 * Below them, how each Suggestion this device decided ended once it left the Inbox (#64 decision 3). A card in the editor
 * leaves its decision to it, and one with edits kept offers no accept without them. While the original of the evidence
 * open is being saved, as [session] has it, nothing here takes its place.
 */
@Composable
private fun Cards(
    shown: Review.Shown,
    actions: InboxActions,
    begun: InboxModel.Begun,
    pressed: Set<String>,
    sources: EvidenceSources?,
    session: Session?,
    list: LazyListState,
    modifier: Modifier,
    onOpenItem: (String) -> Unit,
    onEdit: (String, String) -> Unit,
) {
    val words = locatorWords()
    val opens = session?.exporting != true
    val card: @Composable (Review.Card) -> Unit = { each ->
        val name = nameOf(each)
        SuggestionCard(each, words, actions, begun, pressed, opens, sources, onOpenItem) { onEdit(each.suggestion.id, name) }
    }
    LazyColumn(
        modifier.fillMaxWidth().testTag(INBOX_LIST),
        state = list,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (shown.cards.isEmpty() && shown.captures.isEmpty()) item(key = "empty") { Text(stringResource(R.string.inbox_empty)) }
        if (shown.cards.isNotEmpty()) {
            item(key = "suggestions") { Heading(stringResource(R.string.inbox_suggestions, shown.cards.size)) }
            items(shown.cards.take(Inbox.ROWS), key = { cardKey(it.suggestion.id) }) { card(it) }
            more(shown.cards.size, "more:suggestions")
        }
        if (shown.captures.isNotEmpty()) {
            item(key = "captures") { Heading(stringResource(R.string.inbox_captures, shown.captures.size)) }
            items(shown.captures.take(Inbox.ROWS), key = { captureKey(it.id) }) { capture ->
                CaptureCard(capture, begun.makes[capture.id] ?: InboxModel.Make(), actions, pressed = capture.id in pressed)
            }
            more(shown.captures.size, "more:captures")
        }
        if (shown.decided.isNotEmpty()) {
            item(key = "decided") { Heading(stringResource(R.string.inbox_decided)) }
            items(shown.decided, key = { "decided:${it.suggestion.id}" }) { card(it) }
        }
    }
}

private fun LazyListScope.more(total: Int, key: String) {
    if (total > Inbox.ROWS) item(key = key) { Text(stringResource(R.string.inbox_more, total - Inbox.ROWS)) }
}

@Composable
private fun Heading(text: String) = Text(text, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)

@Composable
private fun SuggestionCard(
    card: Review.Card,
    words: LocatorWords,
    actions: InboxActions,
    begun: InboxModel.Begun,
    pressed: Set<String>,
    opens: Boolean,
    sources: EvidenceSources?,
    onOpenItem: (String) -> Unit,
    onEdit: () -> Unit,
) {
    val suggestion = card.suggestion
    val editing = suggestion.id == begun.open && card.decision.takesDecision()
    val colors = if (editing) CardDefaults.outlinedCardColors(MaterialTheme.colorScheme.secondaryContainer) else CardDefaults.outlinedCardColors()
    OutlinedCard(Modifier.fillMaxWidth().semantics { if (editing) selected = true }, colors = colors) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Headline(card)
            if (card.decision.takesDecision()) card.carry?.let { CarryOf(it) }
            when {
                card.pairAccepted -> Text(stringResource(R.string.inbox_pair_accepted), color = MaterialTheme.colorScheme.primary)
                !suggestion.conflictsWith.isNullOrEmpty() -> Text(stringResource(R.string.inbox_conflicts))
            }
            for (locator in suggestion.locators()) Evidence(locator, card.snapshots, card.extractions, words, sources, opens) { sources?.cited?.cite(it) }
            if (editing) Text(stringResource(R.string.inbox_editing)) else DecisionOf(card, actions, begun, suggestion.id in pressed, opens, onEdit)
            // #117: the Item an accept made, this device's or another's, on the "할 일" tab, or that this device lacks it.
            card.acceptedItemId?.let { id -> TextButton(onClick = { onOpenItem(id) }) { Text(stringResource(R.string.inbox_open_item)) } }
        }
    }
}

/** What accepting does, in a line, and the kind of an Item it makes. */
@Composable
internal fun Headline(card: Review.Card) {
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

/** What accepting a carry_ink does, as the Hub's Inbox says it (HARNESS "필기 이월"). */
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

@Composable
private fun DecisionOf(card: Review.Card, actions: InboxActions, begun: InboxModel.Begun, pressed: Boolean, opens: Boolean, onEdit: () -> Unit) {
    val id = card.suggestion.id
    val decisions: @Composable () -> Unit = { Decisions(card, actions, edited = id in begun.edits, pressed, opens, onEdit) }
    when (val decision = card.decision) {
        Review.Decision.Open -> decisions()
        is Review.Decision.Refused -> {
            Text(
                stringResource(R.string.inbox_refused, stringResource(InboxNames.reason(decision.reason))),
                color = MaterialTheme.colorScheme.error,
            )
            if (decision.edited && begun.edits[id]?.changes.isNullOrEmpty()) Text(stringResource(R.string.inbox_refused_edits))
            if (id in begun.again) {
                decisions()
            } else {
                OutlinedButton(onClick = { actions.decideAgain(id) }) { Text(stringResource(R.string.inbox_decide_again)) }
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
 * Accepting as proposed, which only a card whose form takes its proposal unedited offers, and not one [edited], as it
 * would go out without the edits; accepting edited, which a card with a form offers; and dismissing, which every card
 * offers. What the form refuses of the proposal is told. While [pressed], none takes a press.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Decisions(card: Review.Card, actions: InboxActions, edited: Boolean, pressed: Boolean, opens: Boolean, onEdit: () -> Unit) {
    val id = card.suggestion.id
    val unedited = remember(card.form) { card.form?.edits(emptyMap()) }
    if (edited) Text(stringResource(R.string.inbox_edit_kept))
    if (unedited is Edits.Invalid) Text(stringResource(InboxNames.rule(unedited.rule)), color = MaterialTheme.colorScheme.error)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        card.form?.let { form ->
            if (unedited is Edits.Ok && !edited) Button(onClick = { actions.accept(id) }, enabled = !pressed) { Text(stringResource(R.string.inbox_accept)) }
            if (form.cells.isNotEmpty()) OutlinedButton(onClick = onEdit, enabled = !pressed && opens) { Text(stringResource(R.string.inbox_edit)) }
        }
        TextButton(onClick = { actions.dismiss(id) }, enabled = !pressed) { Text(stringResource(R.string.inbox_dismiss)) }
    }
}

/** An unclassified Capture, and [making] an Item of it: a title and one of the six kinds (decision 5). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CaptureCard(capture: Capture, making: InboxModel.Make, actions: InboxActions, pressed: Boolean) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                "${SHOWN_AT.format(capture.createdAt)} · ${stringResource(captureKindOf(capture.origin.type))}",
                style = MaterialTheme.typography.labelMedium,
            )
            capture.url?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            capture.userNote?.let { Text(it) }
            DraftField(
                value = making.title,
                onValueChange = { title -> actions.type(capture.id) { it.copy(title = title) } },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.inbox_make_title)) },
                enabled = !pressed,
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
            Button(
                onClick = { actions.makeItem(capture.id) },
                enabled = making.title.isNotBlank() && making.kind != null && !pressed,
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
