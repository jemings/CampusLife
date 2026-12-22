package campuslife.android.ui

import campuslife.android.cards.Deck
import campuslife.android.cards.RefusedRecalls
import campuslife.android.data.Recalls
import campuslife.android.sync.HubClock
import campuslife.wire.Locator
import campuslife.wire.Rating
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/** What pressing on "카드 복습" asks for. What is asked of a card names it: a press made as another came is none on that. */
interface CardsActions {
    /** Lists the cards of [course]; of all with null. */
    fun choose(course: String?)

    /** Begins a review of the cards due today, of [course] when one is given, or with [every] of all of them. */
    fun start(course: String?, every: Boolean)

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
@Suppress("UNUSED_PARAMETER")
class CardsModel(
    data: Recalls,
    clock: Clock,
    scope: CoroutineScope,
    hub: HubClock,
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
    )

    val state: StateFlow<State> = MutableStateFlow(State())

    val deck: StateFlow<Deck?> = data.observe().map { Deck(it, LocalDate.now(clock.withZone(ZoneOffset.UTC))) }.stateIn<Deck?>(scope, SharingStarted.Lazily, null)

    val phoneAhead: StateFlow<Boolean> = MutableStateFlow(false)

    fun lookAgain() = Unit

    suspend fun cited(evidence: List<Locator>): Recalls.Cited = Recalls.Cited()

    override fun choose(course: String?) = Unit

    override fun start(course: String?, every: Boolean) = Unit

    override fun resume() = Unit

    override fun close() = Unit

    override fun reveal(cardId: String) = Unit

    override fun skip(cardId: String) = Unit

    override fun rate(cardId: String, rating: Rating) = Unit

    override fun dismiss(refused: RefusedRecalls) = Unit

    fun restore(saved: State) = Unit
}
