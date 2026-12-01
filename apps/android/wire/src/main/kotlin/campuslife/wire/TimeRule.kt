@file:UseSerializers(InstantSerializer::class)

package campuslife.wire

import java.time.Instant
import java.time.LocalDate
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers

/** One meeting of a [LocalTimeRule], as instants. */
@Serializable
data class Occurrence(val start: Instant, val end: Instant)

/**
 * The occurrences of this rule on its days from [from] to [until], both included, in start order (D11; HARNESS
 * "local_time_rule 전개 vector"). Left to the rule's own range, a window bounds the days a caller walks.
 */
fun LocalTimeRule.occurrences(from: LocalDate = fromDate, until: LocalDate = untilDate): List<Occurrence> =
    throw NotImplementedError("local_time_rule expansion")
