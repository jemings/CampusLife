package campuslife.android.data

import campuslife.wire.NoteCards
import campuslife.wire.RejectReason
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.JsonObject

/**
 * The seam that makes cards of the questions of a lecture's note (#236). Which question has its card is [NoteCards]' to
 * say, of the Items shown, the Hub's and those the Outbox still has: nothing is kept that says a card was made. [feed] is
 * how much of the feed the cache holds; [wrote] runs after a Mutation is queued.
 */
class CardMaker(
    private val db: CampusLifeDatabase,
    private val items: UserData,
    private val feed: StateFlow<FeedRead>,
    private val wrote: () -> Unit = {},
) {
    /** The note [id] of the session [session], of [blocks] as the Hub sent them. */
    class Note(val id: String, val session: String, private val blocks: List<JsonObject>) {
        val questions: Set<String> get() = emptySet()
    }

    /** The cards of a note: how each block that makes one stands, by its id, and how many cards are [left] to make. */
    data class Cards(val of: Map<String, Card>, val left: Int)

    sealed interface Card {
        /** Its question has a card; [unsent] while the Hub answered none. */
        data class Made(val unsent: Boolean) : Card

        /** It has none; [refused] when the Hub refused the one this phone made. */
        data class Unmade(val refused: Refusal? = null) : Card
    }

    /** That the Hub refused a card, for [reason] when it gave one this build knows. */
    data class Refusal(val reason: RejectReason?)

    /** A card made here, as it was then: what tells whether it was changed since. */
    class Made internal constructor(internal val id: String, internal val row: JsonObject)

    fun observe(note: Note): Flow<Cards> = flowOf(Cards(note.questions.associateWith { Card.Unmade() }, 0))

    fun make(note: Note, only: String? = null): List<Made> = emptyList()

    fun takeBack(made: List<Made>): Int = 0
}
