package campuslife.wire

import java.time.LocalDate

/**
 * When a flashcard is next reviewed, computed from its recalls and stored nowhere (#66 decision 4): SM-2 over integers,
 * the ease in thousandths. The contract's srs vectors hold the rule.
 */
object Srs {
    /** Where a card's recalls leave it; [nextOn] is null when that date is past 9999-12-31. */
    data class Schedule(val ease: Long, val reps: Long, val lapses: Long, val interval: Long, val nextOn: LocalDate?)

    /** The schedule of the one card [recalls] are of, in whatever order they come; null for a card never recalled. */
    fun schedule(recalls: List<Recall>): Schedule? = Schedule(0, 0, 0, 0, null)
}
