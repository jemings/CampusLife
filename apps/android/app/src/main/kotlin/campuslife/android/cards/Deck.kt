package campuslife.android.cards

import campuslife.android.data.FeedRead
import campuslife.wire.Locator
import campuslife.wire.Mcq
import campuslife.wire.Rating
import campuslife.wire.Recall
import campuslife.wire.RejectReason
import campuslife.wire.Srs
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * A flashcard as this phone has it (#66): its [front], what the answer says, the [evidence] it rests on, and every recall
 * of it that counts, the Hub's and those this phone made.
 */
data class StudyCard(
    val id: String,
    val front: String,
    val explanation: String?,
    val courseId: String?,
    val mcq: Mcq?,
    val evidence: List<Locator>,
    val recalls: List<Recall>,
) {
    /** Null for a card never recalled. */
    val schedule: Srs.Schedule? = null

    val lapses: Long get() = schedule?.lapses ?: 0

    /** A card never recalled is due at once; one whose next day no calendar holds never is. */
    fun due(today: LocalDate): Boolean = false

    /** Where [rating] the card some time [today] would leave it: at the day's end, after what it was rated earlier in it. */
    fun after(rating: Rating, today: LocalDate): Srs.Schedule {
        return checkNotNull(Srs.schedule(listOf(Recall("", id, rating, today.atStartOfDay(ZoneOffset.UTC).toInstant()))))
    }

    fun counts(recallId: String): Boolean = false
}

/** An exam to come, on [day]; null when it has no date yet. */
data class Exam(val id: String, val title: String, val courseId: String, val day: LocalDate?, val lastDay: LocalDate? = day)

data class StudyCourse(val id: String, val title: String)

/** The recalls of this phone the Hub refused for [reason]: they do not count, by the Mutations' places in the Outbox. */
data class RefusedRecalls(val reason: RejectReason?, val seqs: List<Long>)

/** The cards this phone has, by id, and what they are chosen and told by, whatever the day. */
data class Cards(
    val cards: List<StudyCard>,
    val courses: List<StudyCourse> = emptyList(),
    val exams: List<Exam> = emptyList(),
    val refused: List<RefusedRecalls> = emptyList(),
    val feed: FeedRead = FeedRead.WHOLE,
)

/**
 * [held] as the "카드 복습" screen lists them on [today] in Seoul, of the course [chosen] or, with none, of all. A value,
 * made off the main thread: what is long to count or sort is done as it is made.
 */
@Suppress("UNUSED_PARAMETER")
class Deck(private val held: Cards, val today: LocalDate, chosen: String? = null) {
    val courses: List<StudyCourse> = emptyList()

    val course: String? = null

    val size: Int = 0

    val due: List<StudyCard> = emptyList()

    val nextOn: LocalDate? = null

    val wrong: List<StudyCard> = emptyList()

    val exams: List<Pair<Exam, Int>> = emptyList()

    val refused: List<RefusedRecalls> get() = held.refused

    /** The cards are read again from the feed's start, as after an epoch change (D24): one missing may still come. */
    val again: Boolean get() = false

    /** The feed was read to its end: a card missing is gone. */
    val whole: Boolean get() = true

    /** How many cards are due today, of every course; none while they are read [again], as the count would be wrong. */
    val dueInAll: Int = 0

    fun card(id: String): StudyCard? = null

    fun courseTitle(id: String?): String? = null

    /**
     * The first card of a review past the card [after], of [course] when one is given, and unless [every] is asked for due
     * today. A review goes in the order of the ids, which no rating or edit moves, as the Hub's does.
     */
    fun next(course: String?, every: Boolean, after: String = ""): StudyCard? = null

    /** How many cards a review has left from [from] on, that one counted. */
    fun left(course: String?, every: Boolean, from: String): Int = 0
}
