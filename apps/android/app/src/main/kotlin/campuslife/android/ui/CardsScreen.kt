package campuslife.android.ui

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import campuslife.android.R
import campuslife.android.cards.Deck
import campuslife.android.cards.Exam
import campuslife.android.cards.StudyCard
import campuslife.android.cards.StudyCourse
import campuslife.android.data.Excerpt
import campuslife.android.data.ExcerptSource
import campuslife.android.data.Excerpts
import campuslife.android.data.Recalls
import campuslife.android.keys.Act
import campuslife.android.keys.Does
import campuslife.android.lectures.Playing
import campuslife.android.ui.CardsModel.Round
import campuslife.wire.Locator
import campuslife.wire.Rating
import java.io.Serializable
import java.time.LocalDate
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.onEach

/** The tag of the list of "카드 복습". */
const val CARDS_LIST = "cards-list"

/** The tag of a review: the card asked about, or its end. */
const val CARDS_ROUND = "cards-round"

/**
 * "카드 복습" (#66): the cards due today, those often got wrong and the exams to come, of one course or of all, and beside
 * them or in their place the review going on. [sources] open what a card rests on over the review, once its answer shows
 * and never before (#236 decision 9). A card is made in the place of the review (D55), of one of [courses] or of none. [list] is where the list is scrolled, and [place] is of the card asked about: the
 * caller keeps both while another tab shows, as evidence stays open meanwhile.
 */
@Composable
fun CardsScreen(
    layout: AppLayout,
    model: CardsModel,
    sources: EvidenceSources,
    modifier: Modifier = Modifier,
    courses: List<StudyCourse> = emptyList(),
    list: LazyListState = rememberLazyListState(),
    place: CardPlace = rememberCardPlace(model),
    onOpenItem: (String) -> Unit = {},
) {
    val shown by model.deck.collectAsStateWithLifecycle()
    val state by model.state.collectAsStateWithLifecycle()
    val evidence = sources.cited.evidence
    val session by evidence.material.collectAsStateWithLifecycle()
    val heard by evidence.heard.collectAsStateWithLifecycle()
    val cited by sources.cited.state.collectAsStateWithLifecycle()
    val writing by model.writer.form.collectAsStateWithLifecycle()
    val waiting by model.writer.waiting.collectAsStateWithLifecycle()
    val lost by model.writer.lost.collectAsStateWithLifecycle()
    // Pressed for while another review goes on, and not begun yet.
    var wanted by rememberSaveable { mutableStateOf<Wanted?>(null) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { model.lookAgain() }
    KeepLit(heard?.playing == Playing.Sounding)
    MaterialExport(evidence, session)
    val deck = shown
    if (deck == null) {
        Text(stringResource(R.string.agenda_loading), modifier.besideHinge(layout.hinge).padding(16.dp))
        return
    }
    val round = state.round?.takeIf { state.open }
    // Of the card this draws, and not of the one [sources] had it open for: the two are told of apart.
    val answered = state.answered
    val open = cited.shown(session, answered)
    val material = cited.materialUnder(answered)
    // An original being saved stays until that is told, and no review takes its place.
    val opens = session?.exporting != true
    val closeEvidence = { if (opens) sources.cited.close() }
    val begin: (Wanted) -> Unit = {
        if (model.start(it.course, it.every)) {
            wanted = null
            closeEvidence()
            model.writer.setAside()
        }
    }
    val going = state.round?.takeIf { it.card != null }
    wanted?.let { asked ->
        val leave = { wanted = null }
        when {
            deck.next(asked.course, asked.every) == null -> NoneBegins(R.string.cards_quit_nothing, leave)
            going == null -> LaunchedEffect(asked, deck) { begin(asked) }
            else -> AskToQuit(going.card?.let(deck::card)?.front, onQuit = { begin(asked) }, onKeep = leave)
        }
    }
    BackHandler(enabled = round != null && open == null && writing == null, onBack = model::close)
    BackHandler(enabled = writing != null, onBack = model.writer::setAside)
    val front = round?.card?.let(deck::card)?.front
    val rests = round?.card?.let(deck::card)?.evidence.orEmpty()
    if (answered != null) LaunchedEffect(place, rests, deck) { place.known = model.cited(rests) }
    Panes(
        layout,
        detailOpen = writing != null || open != null || round != null,
        modifier,
        detailTitle = when {
            writing != null -> stringResource(R.string.cards_make)
            open != null -> titleOf(open, material)
            round != null -> when {
                round.card == null -> stringResource(R.string.cards_ended)
                else -> front ?: stringResource(R.string.cards_gone)
            }
            else -> null
        },
        list = {
            Listed(
                deck,
                state,
                model,
                opens,
                list,
                Modifier.fillMaxSize(),
                onStart = { if (going == null) begin(it) else wanted = it },
                lost = lost?.let { { LostSave(it, model.writer::dismissLost) } },
                onMake = model.writer::start,
                isFormWaiting = null in waiting,
                onResume = {
                    closeEvidence()
                    model.writer.setAside()
                    model.resume()
                },
                onOpenItem = onOpenItem,
            )
        },
        detail = {
            when {
                writing != null -> key(writing?.id) { ItemCreateScreen(model.writer, courses) }
                open != null -> CitedPane(open, material, sources)
                // Each card from its top.
                round != null -> key(round.id, round.card) {
                    Review(deck, round, answered, model, place, sources, back = !layout.twoPanes, onOpenItem)
                }
                else -> Text(stringResource(R.string.cards_none_open), Modifier.padding(16.dp))
            }
        },
    )
}

/**
 * The card asked about as it was left: where it is scrolled, and what was said of what it rests on. Without the latter the
 * card would be laid out short at first, and [scroll] cut to its end.
 */
class CardPlace(val scroll: ScrollState) {
    /** Null until it is read. */
    var known by mutableStateOf<Recalls.Cited?>(null)

    private val said = mutableMapOf<Excerpts.Ask, Excerpt>()

    /**
     * [source] for this card: an excerpt that did not come begins as it last said, and stays so while it is asked for
     * again. What was read only [source] remembers, so that what the user cleared does not come back.
     */
    fun excerpts(source: ExcerptSource): ExcerptSource = object : ExcerptSource {
        override fun kept(ask: Excerpts.Ask) = source.kept(ask) ?: said[ask]

        override fun of(ask: Excerpts.Ask, large: Boolean) =
            source.of(ask, large)
                .filter { it != Excerpt.Coming || ask !in said }
                .onEach {
                    when (it) {
                        is Excerpt.Unavailable, is Excerpt.Large, Excerpt.None -> said[ask] = it
                        is Excerpt.Shown -> said.remove(ask)
                        Excerpt.Coming -> Unit
                    }
                }
    }
}

/** The place of the card asked about in the review that shows: each card from its top. */
@Composable
fun rememberCardPlace(model: CardsModel): CardPlace {
    val state by model.state.collectAsStateWithLifecycle()
    val round = state.round?.takeIf { state.open }
    val scroll = rememberSaveable(round?.id, round?.card, saver = ScrollState.Saver) { ScrollState(0) }
    return remember(scroll) { CardPlace(scroll) }
}

/** A review pressed for: of the cards due of [course], or of all; with [every], of those not due too. */
private data class Wanted(val course: String?, val every: Boolean) : Serializable

/** Whether to lose the place at the card [front], null for one that is gone, to another review. */
@Composable
private fun AskToQuit(front: String?, onQuit: () -> Unit, onKeep: () -> Unit) {
    AlertDialog(
        onDismissRequest = onKeep,
        title = { Text(stringResource(R.string.cards_quit)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(front?.let { stringResource(R.string.cards_quit_loses, it) } ?: stringResource(R.string.cards_quit_loses_place))
                Text(stringResource(R.string.cards_quit_keeps))
            }
        },
        confirmButton = { TextButton(onClick = onQuit) { Text(stringResource(R.string.cards_quit_yes)) } },
        dismissButton = { TextButton(onClick = onKeep) { Text(stringResource(R.string.cards_quit_no)) } },
    )
}

/** [why] the review pressed for does not begin now. */
@Composable
private fun NoneBegins(@StringRes why: Int, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        text = { Text(stringResource(why)) },
        confirmButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.cards_end)) } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Listed(
    deck: Deck,
    state: CardsModel.State,
    actions: CardsActions,
    opens: Boolean,
    list: LazyListState,
    modifier: Modifier,
    onStart: (Wanted) -> Unit,
    lost: (@Composable () -> Unit)?,
    onMake: () -> Unit,
    isFormWaiting: Boolean,
    onResume: () -> Unit,
    onOpenItem: (String) -> Unit,
) {
    var allShown by rememberSaveable { mutableStateOf(false) }
    LazyColumn(
        modifier.fillMaxWidth().testTag(CARDS_LIST),
        state = list,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // The courses and what begins a review are one item, so that neither comes above what the list began with.
        item(key = "first") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (deck.courses.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(deck.course == null, { actions.choose(null) }, { Text(stringResource(R.string.cards_every_course)) })
                        for (course in deck.courses) FilterChip(deck.course == course.id, { actions.choose(course.id) }, { Text(course.title) })
                    }
                }
                lost?.invoke()
                Begin(deck, state, opens, onStart, onResume)
                OutlinedButton(onMake, enabled = opens) { Text(stringResource(R.string.cards_make)) }
                if (isFormWaiting) Waits()
            }
        }
        rows(deck.due, R.string.cards_due, "due", onOpenItem) { card ->
            card.schedule?.nextOn?.let { stringResource(R.string.cards_due_since, dayOf(it, deck.today)) } ?: stringResource(R.string.cards_new)
        }
        if (deck.exams.isNotEmpty()) {
            item(key = "exams") { Heading(R.string.cards_exams) }
            items(deck.exams, key = { (exam, _) -> "exam:${exam.id}" }) { (exam, count) ->
                BeforeExam(exam, count, deck, opens) { onStart(Wanted(exam.courseId, every = true)) }
            }
        }
        rows(deck.wrong, R.string.cards_wrong, "wrong", onOpenItem) { stringResource(R.string.cards_wrong_times, it.lapses) }
        if (deck.size > 0) {
            item(key = "all") {
                TextButton({ allShown = !allShown }) {
                    Text(stringResource(if (allShown) R.string.agenda_hide else R.string.agenda_show, stringResource(R.string.cards_all), deck.size))
                }
            }
            if (allShown) items(deck.all, key = { "all:${it.id}" }) { card -> CardRow(card, deck.courseTitle(card.courseId), onOpenItem) }
        }
    }
}

/** What there is to review today, or when there is again, and what begins it. */
@Composable
private fun Begin(deck: Deck, state: CardsModel.State, opens: Boolean, onStart: (Wanted) -> Unit, onResume: () -> Unit) {
    if (state.round?.card != null && !state.open) {
        Text(deck.card(state.round.card)?.let { stringResource(R.string.cards_set_aside, it.front) } ?: stringResource(R.string.cards_set_aside_gone))
        Button(onClick = onResume, enabled = opens) { Text(stringResource(R.string.cards_resume)) }
    }
    val every = deck.course == null
    when {
        deck.size == 0 -> Text(stringResource(if (every) R.string.cards_none else R.string.cards_exam_none))
        deck.due.isEmpty() -> {
            val (next, never) = when {
                every -> R.string.cards_none_due to R.string.cards_never_due
                else -> R.string.cards_none_due_of_course to R.string.cards_never_due_of_course
            }
            Text(deck.nextOn?.let { stringResource(next, dayOf(it, deck.today)) } ?: stringResource(never))
        }
        else -> Button(onClick = { onStart(Wanted(deck.course, every = false)) }, enabled = opens) {
            Text(stringResource(R.string.cards_start, deck.due.size))
        }
    }
    if (deck.course != null && deck.size > 0) {
        OutlinedButton(onClick = { onStart(Wanted(deck.course, every = true)) }, enabled = opens) {
            Text(stringResource(R.string.cards_start_every, deck.size))
        }
    }
}

/** The cards of [of], each with what [said] says of it; one pressed opens its Item on "할 일". */
private fun LazyListScope.rows(
    of: List<StudyCard>,
    @StringRes title: Int,
    part: String,
    onOpenItem: (String) -> Unit,
    said: @Composable (StudyCard) -> String,
) {
    if (of.isEmpty()) return
    item(key = part) { Heading(title) }
    items(of, key = { "$part:${it.id}" }) { card ->
        CardRow(card, said(card), onOpenItem)
    }
}

@Composable
private fun CardRow(card: StudyCard, said: String?, onOpenItem: (String) -> Unit) =
    Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { onOpenItem(card.id) }.padding(vertical = 4.dp)) {
        Text(card.front)
        if (said != null) Text(said, style = MaterialTheme.typography.bodySmall)
    }

/** An exam to come, and the review of every card of its course, due or not (decision 8). */
@Composable
private fun BeforeExam(exam: Exam, count: Int, deck: Deck, opens: Boolean, onStart: () -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Text(exam.title)
        val day = exam.day?.let { dayOf(it, deck.today) } ?: stringResource(R.string.cards_exam_undated)
        Text(listOfNotNull(day, deck.courseTitle(exam.courseId)).joinToString(" · "), style = MaterialTheme.typography.bodySmall)
        if (count == 0) {
            Text(stringResource(R.string.cards_exam_none), style = MaterialTheme.typography.bodySmall)
        } else {
            val named = stringResource(R.string.cards_start_exam_named, exam.title, count)
            OutlinedButton(onClick = onStart, Modifier.semantics { contentDescription = named }, enabled = opens) {
                Text(stringResource(R.string.cards_start_every, count))
            }
        }
    }
}

/**
 * The review going on: its card, what became of it, or that there is no other. [answered] names the card once its answer
 * shows ([CardsModel.State.answered]). [back] in one pane, which has no list.
 */
@Composable
private fun Review(
    deck: Deck,
    round: Round,
    answered: String?,
    actions: CardsActions,
    place: CardPlace,
    sources: EvidenceSources,
    back: Boolean,
    onOpenItem: (String) -> Unit,
) {
    val body = remember { FocusRequester() }
    val typed = hasKeyboard()
    // A button pressed on the card before, or the one that began the review, would else take the keys of this card.
    LaunchedEffect(Unit) { if (typed) body.requestFocus() }
    Column(
        Modifier.fillMaxSize().verticalScroll(place.scroll).focusArea(body).padding(16.dp).testTag(CARDS_ROUND),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (back) TextButton(onClick = actions::close) { Text(stringResource(R.string.item_back)) }
        val id = round.card
        val card = id?.let(deck::card)
        when {
            id == null -> Ended(deck, round, actions)
            card == null -> {
                Text(stringResource(R.string.cards_gone), color = MaterialTheme.colorScheme.error)
                Button(onClick = { actions.skip(id) }) { Text(stringResource(R.string.cards_next)) }
            }
            else -> Asked(deck, card, round, answered, actions, place, sources, onOpenItem)
        }
    }
}

@Composable
private fun Ended(deck: Deck, round: Round, actions: CardsActions) {
    Text(stringResource(R.string.cards_ended), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
    Text(stringResource(R.string.cards_rated, round.rated))
    val left = deck.left(round.course, every = false, from = "")
    if (left > 0) Button(onClick = { actions.start(round.course, every = false) }) { Text(stringResource(R.string.cards_start_left, left)) }
    OutlinedButton(onClick = actions::close) { Text(stringResource(R.string.cards_end)) }
}

/**
 * A card: its front, and once asked for, what it holds of the answer, the evidence it rests on, and how well it was
 * recalled. Until then a screen reader finds none of that, and it is told as it comes.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Asked(
    deck: Deck,
    card: StudyCard,
    round: Round,
    answered: String?,
    actions: CardsActions,
    place: CardPlace,
    sources: EvidenceSources,
    onOpenItem: (String) -> Unit,
) {
    // Only of web pages is anything read: the rest of what a card rests on shows at once.
    val known = place.known ?: Recalls.Cited().takeIf { card.evidence.none { Excerpts.pageOf(it) != null } }
    val left = stringResource(R.string.cards_left, deck.left(round.course, round.every, card.id))
    Text(listOfNotNull(deck.courseTitle(card.courseId), left).joinToString(" · "), style = MaterialTheme.typography.labelMedium)
    Text(card.front, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
    card.mcq?.choices?.forEachIndexed { at, choice -> Text("${at + 1}. $choice") }
    Does(Act.CARD_REVEAL, enabled = !round.revealed) { actions.reveal(card.id) }
    for ((act, rating) in RATED) Does(act, enabled = round.revealed && !round.storing) { actions.rate(card.id, rating) }
    if (!round.revealed) {
        Button(onClick = { actions.reveal(card.id) }) { Text(stringResource(R.string.cards_reveal)) }
    }
    Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (round.revealed) Answer(card)
    }
    if (answered != null && known != null) {
        val asking = EvidenceSources(sources.cited, place.excerpts(sources.excerpts), sources.viewer)
        RestsOn(card, known, asking, enabled = !round.storing) { sources.cited.cite(it, answered) }
    }
    val notOpened = refusalOf(sources.cited, answered)
    // A card a process before this one asked about is drawn with its refusal known already.
    val region = regionIsKnown()
    Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (round.revealed && region) {
            if (notOpened != null) BroughtNotice(stringResource(notOpened), below = known)
            if (round.failed) BroughtNotice(stringResource(R.string.cards_not_stored), below = known)
        }
    }
    if (round.revealed) {
        Text(stringResource(R.string.cards_how), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (rating in Rating.entries) Rate(card, rating, deck.today, enabled = !round.storing) { actions.rate(card.id, rating) }
        }
        if (round.every) Text(stringResource(R.string.cards_every_note), style = MaterialTheme.typography.bodySmall)
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { actions.skip(card.id) }, enabled = !round.storing) { Text(stringResource(R.string.cards_skip)) }
        TextButton(onClick = { onOpenItem(card.id) }, enabled = !round.storing) { Text(stringResource(R.string.cards_open_item)) }
    }
}

/**
 * Whether the live region drawn with this was there long enough for words in it to be told: Android looks for what changed
 * in one it knows, every 100 ms, and tells nothing of the words one begins with.
 */
@Composable
private fun regionIsKnown(): Boolean {
    var known by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(REGION_KNOWN_IN_MS)
        known = true
    }
    return known
}

private const val REGION_KNOWN_IN_MS = 200L

/** What the card itself holds of the answer; a card that asks without claiming one says so (decision 5). */
@Composable
private fun Answer(card: StudyCard) {
    card.mcq?.let { mcq -> Text(stringResource(R.string.cards_answer, mcq.answer + 1, mcq.choices[mcq.answer.toInt()]), style = MaterialTheme.typography.titleMedium) }
    card.explanation?.let { Text(it) }
    if (card.mcq == null && card.explanation == null) {
        Text(stringResource(if (card.evidence.isEmpty()) R.string.cards_no_answer else R.string.cards_no_answer_but_evidence))
    }
}

/** Where the card's evidence is, with what is [known] of it, as an Inbox card shows it. */
@Composable
private fun RestsOn(card: StudyCard, known: Recalls.Cited, sources: EvidenceSources, enabled: Boolean, onCite: (Locator) -> Unit) {
    if (card.evidence.isEmpty()) return
    val words = locatorWords()
    Text(stringResource(R.string.cards_evidence), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
    for (locator in card.evidence) Evidence(locator, known.snapshots, known.extractions, words, sources, enabled, onCite)
}

/** One of the four answers to "how well", with what it does to when the card is next asked about. */
@Composable
private fun Rate(card: StudyCard, rating: Rating, today: LocalDate, enabled: Boolean, onClick: () -> Unit) {
    val label = stringResource(nameOf(rating))
    val after = card.after(rating, today)
    val next = after.nextOn?.let { dayOf(it, today) } ?: stringResource(R.string.cards_next_never)
    // A pass before the card's day is recorded and moves nothing (decision 4).
    val said = if (after == card.schedule) stringResource(R.string.cards_next_kept, next) else next
    val described = stringResource(R.string.cards_rate_named, label, said)
    Button(onClick, Modifier.heightIn(min = 48.dp).semantics { contentDescription = described }, enabled) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(label)
            Text(said, style = MaterialTheme.typography.bodySmall)
        }
    }
}

private val RATED = mapOf(Act.CARD_AGAIN to Rating.AGAIN, Act.CARD_HARD to Rating.HARD, Act.CARD_GOOD to Rating.GOOD, Act.CARD_EASY to Rating.EASY)

@StringRes
private fun nameOf(rating: Rating): Int = when (rating) {
    Rating.AGAIN -> R.string.cards_again_rating
    Rating.HARD -> R.string.cards_hard
    Rating.GOOD -> R.string.cards_good
    Rating.EASY -> R.string.cards_easy
}

/** [day] as said on [today]: with its year only when that is another. */
@Composable
internal fun dayOf(day: LocalDate, today: LocalDate): String = when {
    day == today -> stringResource(R.string.cards_day_today)
    day == today.plusDays(1) -> stringResource(R.string.cards_day_tomorrow)
    day.year == today.year -> stringResource(R.string.cards_day, day.monthValue, day.dayOfMonth)
    else -> stringResource(R.string.cards_day_of_year, day.year, day.monthValue, day.dayOfMonth)
}

@Composable
private fun Heading(@StringRes text: Int) =
    Text(stringResource(text), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
