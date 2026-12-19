@file:UseSerializers(InstantSerializer::class)

package campuslife.wire

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers

/** One meeting of a [LocalTimeRule], as instants. */
@Serializable
data class Occurrence(val start: Instant, val end: Instant)

/**
 * The occurrences of this rule on its days from [from] to [until], both included, in start order (D11; HARNESS
 * "local_time_rule 전개 vector"). Left to the rule's own range, a window bounds the days a caller walks.
 */
fun LocalTimeRule.occurrences(from: LocalDate = fromDate, until: LocalDate = untilDate): List<Occurrence> {
    val zone = ZoneId.of(tz)
    val last = if (until.isBefore(untilDate)) until else untilDate
    val found = sortedSetOf(compareBy<Occurrence>({ it.start }, { it.end }))
    var day = if (from.isAfter(fromDate)) from else fromDate
    while (!day.isAfter(last)) {
        if (day.dayOfWeek.value in weekdays) {
            // ZonedDateTime.of reads a skipped wall time with the offset before the gap and a repeated one as the first.
            val opens = ZonedDateTime.of(day, start, zone).toInstant()
            val closes = ZonedDateTime.of(day, end, zone).toInstant()
            if (holdsInstant(opens) && holdsInstant(closes)) found += Occurrence(opens, maxOf(opens, closes))
        }
        day = day.plusDays(1)
    }
    return found.toList()
}

/** An instant is written with a four-digit year, 0001 to 9999. */
internal fun holdsInstant(moment: Instant): Boolean = moment.atOffset(ZoneOffset.UTC).year in 1..9999
