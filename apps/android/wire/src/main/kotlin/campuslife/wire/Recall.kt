@file:UseSerializers(InstantSerializer::class)

package campuslife.wire

import java.time.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers

/** recall/recall: one review of a flashcard (#66). A client only creates them; [Srs.schedule] reads a card's. */
@Serializable
data class Recall(
    val id: String,
    @SerialName("item_id") val itemId: String,
    val rating: Rating,
    val at: Instant,
)

/** The data of a create recall Mutation. */
@Serializable
data class RecallData(
    @SerialName("item_id") val itemId: String,
    val rating: Rating,
    val at: Instant,
)

/** How well the user recalled a card: AGAIN is not at all, and each of the others is a pass. */
@Serializable
enum class Rating {
    @SerialName("again") AGAIN,
    @SerialName("hard") HARD,
    @SerialName("good") GOOD,
    @SerialName("easy") EASY,
}
