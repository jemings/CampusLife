package campuslife.android.data

import campuslife.android.cards.Cards
import campuslife.android.cards.RefusedRecalls
import campuslife.wire.Locator
import campuslife.wire.Rating
import campuslife.wire.Snapshot
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf

@Suppress("UNUSED_PARAMETER")
class Recalls(
    db: CampusLifeDatabase,
    items: UserData,
    feed: StateFlow<FeedRead> = MutableStateFlow(FeedRead.WHOLE),
    wrote: () -> Unit = {},
) {
    enum class Recorded { STORED, ALREADY, GONE }

    data class Cited(val snapshots: Map<String, Snapshot> = emptyMap(), val extractions: Map<String, Excerpts.Extraction> = emptyMap())

    fun observe(): Flow<Cards> = flowOf(Cards(emptyList()))

    fun record(round: String, cardId: String, rating: Rating, at: Instant): Recorded = Recorded.STORED

    fun dismiss(refused: RefusedRecalls) = Unit

    suspend fun cited(evidence: List<Locator>): Cited = Cited()

    companion object {
        fun recallId(round: String, cardId: String): String = UUID.randomUUID().toString()
    }
}
