package campuslife.android.ui

import campuslife.android.cards.Deck
import campuslife.android.cards.RefusedRecalls
import campuslife.android.cards.StudyCard
import campuslife.android.data.Recalls
import campuslife.android.data.Recalls.Recorded
import campuslife.android.sync.HubClock
import campuslife.wire.Locator
import campuslife.wire.Rating
import java.time.Clock
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** What pressing on "카드 복습" asks for. What is asked of a card names it: a press made as another came is none on that. */
interface CardsActions {
    /** Lists the cards of [course]; of all with null. */
    fun choose(course: String?)

    /**
     * Begins a review of the cards due today, of [course] when one is given, or with [every] of all of them; false when
     * there is no card to begin with, as while they are read again, and what went on goes on.
     */
    fun start(course: String?, every: Boolean): Boolean

    /** Goes on with the review set aside. */
    fun resume()

    /** Sets the review open aside, or ends one that has come to its end. */
    fun close()

    fun reveal(cardId: String)

    /** Goes on to the next card and stores nothing: a card due stays due. */
    fun skip(cardId: String)

    fun rate(cardId: String, rating: Rating)

    /** Ends what is told of [refused]. */
    fun dismiss(refused: RefusedRecalls)
}

/**
 * "카드 복습" (#66 decisions 4, 5 and 8): the cards as [data] has them, listed for the day, and the review going on. The
 * card asked about is the review's own ([Round.card]): no pull and no midnight puts another in its place, and a fold,
 * another tab or the end of the process leaves it (#15 decision 9). A rating is stored in [scope], off the main thread,
 * and only once it is does the review go on.
 */
class CardsModel(
    private val data: Recalls,
    private val clock: Clock,
    private val scope: CoroutineScope,
    hub: HubClock,
    private val today: Today = Today(clock),
) : CardsActions {
    /** One review, over the cards of [course], or all; [id] tells its recalls from another's ([Recalls.recallId]). */
    data class Round(
        val id: String,
        val course: String?,
        val every: Boolean,
        /** The card asked about; null once there is no other. */
        val card: String?,
        /** Its front as last shown, to say which it was once it is gone. */
        val front: String,
        val revealed: Boolean = false,
        /** Its rating is on the way to the store. */
        val storing: Boolean = false,
        /** The store failed its last rating, as on a full disk. */
        val failed: Boolean = false,
        /** How many cards were rated. */
        val rated: Int = 0,
    )

    data class State(
        /** The course chosen to list; null for all. */
        val course: String? = null,
        val round: Round? = null,
        /** Whether [round] shows, rather than being set aside. */
        val open: Boolean = false,
    ) {
        /** The card whose answer shows, in its review: what may show the evidence it rests on (#236 decision 9). Null with none. */
        val answered: String? get() = round?.takeIf { open && it.revealed && it.card != null }?.let { "${it.id}/${it.card}" }
    }

    private val now = MutableStateFlow(State())

    val state: StateFlow<State> = now.asStateFlow()

    /** [State.answered], as it changes. */
    val answers: Flow<String?> = now.map { it.answered }.distinctUntilChanged()

    /** The cards for today; null until they are first read. Followed only while a screen shows it. */
    val deck: StateFlow<Deck?> = combine(data.observe(), today.days, now.map { it.course }.distinctUntilChanged()) { held, day, course ->
        Deck(held, day, course)
    }.onEach { passRated(it) }.stateIn<Deck?>(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), null)

    /** Whether this phone's clock is so far past the Hub's that a rating made now would be refused, as far as is known. */
    val phoneAhead: StateFlow<Boolean> = combine(hub.heard, today.looks) { _, _ -> hub.phoneAhead() }
        .stateIn(scope, SharingStarted.Eagerly, false)

    fun lookAgain() = today.lookAgain()

    suspend fun cited(evidence: List<Locator>): Recalls.Cited = data.cited(evidence)

    override fun choose(course: String?) = now.update { it.copy(course = course) }

    override fun start(course: String?, every: Boolean): Boolean {
        val first = deck.value?.takeUnless { it.again }?.next(course, every) ?: return false
        now.update { it.copy(round = Round(UUID.randomUUID().toString(), course, every, first.id, first.front), open = true) }
        return true
    }

    override fun resume() = now.update { it.copy(open = it.round != null) }

    override fun close() = now.update { it.copy(round = it.round?.takeIf { round -> round.card != null }, open = false) }

    override fun reveal(cardId: String) = on(cardId) { it.copy(revealed = true) }

    override fun skip(cardId: String) {
        val deck = deck.value ?: return
        on(cardId) { if (it.storing) it else it.onto(deck) }
    }

    override fun rate(cardId: String, rating: Rating) {
        val at = clock.instant()
        val round = claim(cardId) ?: return
        scope.launch {
            var recorded = Recorded.GONE
            val outcome = written { recorded = data.record(round.id, cardId, rating, at) }
            if (outcome != Written.STORED || recorded == Recorded.GONE) {
                on(cardId, round.id) { it.copy(storing = false, failed = outcome.failed) }
                return@launch
            }
            goOn(round, cardId)
        }
    }

    override fun dismiss(refused: RefusedRecalls) {
        scope.launch { written { data.dismiss(refused) } }
    }

    /** What a process before this one left ([toBundle]). */
    fun restore(saved: State) {
        now.value = saved
    }

    /** The one press of those on [cardId] that may store: null when it is not asked about, not revealed, or being stored. */
    private fun claim(cardId: String): Round? {
        while (true) {
            val before = now.value
            val round = before.round?.takeIf { it.card == cardId && it.revealed && !it.storing } ?: return null
            if (now.compareAndSet(before, before.copy(round = round.copy(storing = true, failed = false)))) return round
        }
    }

    /**
     * [cardId] was rated in [round]: on to the next. The last one's rating is waited for in the deck, so that how many are
     * due still, which is told then, does not count it.
     */
    private suspend fun goOn(round: Round, cardId: String) {
        val recallId = Recalls.recallId(round.id, cardId)
        fun last(deck: Deck?) = deck?.next(round.course, round.every, after = cardId) == null
        if (last(deck.value)) withTimeoutOrNull(SETTLES_IN_MS) { deck.first { !last(it) || it?.card(cardId)?.counts(recallId) == true } }
        val held = deck.value
        on(cardId, round.id) { if (held == null || held.again) it.copy(storing = false) else it.copy(rated = it.rated + 1).onto(held) }
    }

    /**
     * The card asked about was rated in this review already: the process ended as its rating was stored, or the cards were
     * read again from the start meanwhile.
     */
    private fun passRated(held: Deck) {
        if (held.again) return
        val round = now.value.round?.takeUnless { it.storing } ?: return
        val card = round.card?.let(held::card) ?: return
        if (card.counts(Recalls.recallId(round.id, card.id))) on(card.id, round.id) { it.copy(rated = it.rated + 1).onto(held) }
    }

    /** This review at the first card after the one asked about. */
    private fun Round.onto(deck: Deck): Round {
        val next: StudyCard? = deck.next(course, every, after = card.orEmpty())
        return copy(card = next?.id, front = next?.front.orEmpty(), revealed = false, storing = false, failed = false)
    }

    /** Changes the review going on, when it is still [round] and still asks about [cardId]. */
    private fun on(cardId: String, round: String? = null, change: (Round) -> Round) = now.update { state ->
        val going = state.round
        if (going == null || going.card != cardId || (round != null && going.id != round)) state else state.copy(round = change(going))
    }

    private companion object {
        const val STOP_AFTER_MS = 5_000L

        /** A rating the store took is in the deck well before this; past it the count told may be one too many. */
        const val SETTLES_IN_MS = 2_000L
    }
}
