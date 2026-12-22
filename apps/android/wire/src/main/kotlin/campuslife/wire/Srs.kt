package campuslife.wire

import java.time.LocalDate
import java.time.ZoneId

/**
 * When a flashcard is next reviewed, computed from its recalls and stored nowhere (#66 decision 4): SM-2 over integers,
 * the ease in thousandths. The contract's srs vectors hold the rule.
 */
object Srs {
    /** Where a card's recalls leave it; [nextOn] is null when that date is past 9999-12-31. */
    data class Schedule(val ease: Long, val reps: Long, val lapses: Long, val interval: Long, val nextOn: LocalDate?)

    /**
     * The schedule of the one card [recalls] are of, in whatever order they come; null for a card never recalled, which
     * is due at once. Again always counts. A pass counts from the day the card is due and is ignored before it.
     */
    fun schedule(recalls: List<Recall>): Schedule? {
        var ease = NEW_EASE
        var reps = 0L
        var lapses = 0L
        var interval = 0L
        var due: Long? = null
        for (recall in recalls.sortedWith(compareBy(Recall::at, Recall::id))) {
            val day = dayCount(recall)
            if (recall.rating == Rating.AGAIN) {
                reps = 0
                lapses += 1
                interval = 1
            } else {
                if (due != null && day < due) continue
                interval = passInterval(reps, interval, ease)
                reps += 1
                ease = maxOf(ease + easeChange(recall.rating), LEAST_EASE)
            }
            due = day + interval
        }
        return due?.let { Schedule(ease, reps, lapses, interval, if (it > LAST_DAY) null else LocalDate.ofEpochDay(it)) }
    }

    /** The days since 1970-01-01 of the recall's date in [DISPLAY_ZONE]: a count, which goes on past [LAST_DAY]. */
    private fun dayCount(recall: Recall): Long =
        Math.floorDiv(recall.at.epochSecond + zone.rules.getOffset(recall.at).totalSeconds, SECONDS_PER_DAY)

    /** [ease] is the one before this pass. */
    private fun passInterval(reps: Long, interval: Long, ease: Long): Long = when (reps) {
        0L -> 1
        1L -> 6
        else -> minOf((interval * ease + 500) / 1000, LONGEST_INTERVAL)
    }

    private fun easeChange(rating: Rating): Long = when (rating) {
        Rating.HARD -> -140
        Rating.AGAIN, Rating.GOOD -> 0
        Rating.EASY -> 100
    }

    private val zone = ZoneId.of(DISPLAY_ZONE)
    private val LAST_DAY = LocalDate.of(9999, 12, 31).toEpochDay()
    private const val SECONDS_PER_DAY = 86_400L
    private const val NEW_EASE = 2500L
    private const val LEAST_EASE = 1300L
    private const val LONGEST_INTERVAL = 36_500L
}
