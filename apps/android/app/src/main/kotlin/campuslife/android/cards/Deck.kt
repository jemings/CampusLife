package campuslife.android.cards

import campuslife.android.data.FeedRead
import campuslife.wire.DISPLAY_ZONE
import campuslife.wire.Locator
import campuslife.wire.Mcq
import campuslife.wire.Rating
import campuslife.wire.Recall
import campuslife.wire.RejectReason
import campuslife.wire.Srs
import java.time.LocalDate
import java.time.ZoneId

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
    /** Those of this phone the Hub refused: they are none of [recalls]. */
    val refused: List<RefusedRecall> = emptyList(),
) {
    /** Null for a card never recalled. */
    val schedule: Srs.Schedule? = Srs.schedule(recalls)

    val lapses: Long get() = schedule?.lapses ?: 0

    /** A card never recalled is due at once; one whose next day no calendar holds never is. */
    fun due(today: LocalDate): Boolean = schedule == null || schedule.nextOn?.let { it <= today } == true

    /** Where [rating] the card some time [today] would leave it: at the day's end, after what it was rated earlier in it. */
    fun after(rating: Rating, today: LocalDate): Srs.Schedule {
        val at = today.plusDays(1).atStartOfDay(ZoneId.of(DISPLAY_ZONE)).toInstant().minusMillis(1)
        return checkNotNull(Srs.schedule(recalls + Recall("", id, rating, at)))
    }

    fun counts(recallId: String): Boolean = recalls.any { it.id == recallId }

    fun refusalOf(recallId: String): RefusedRecall? = refused.firstOrNull { it.id == recallId }
}

/** One recall of this phone the Hub refused, for [reason]. */
data class RefusedRecall(val id: String, val reason: RejectReason?)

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
class Deck(private val held: Cards, val today: LocalDate, chosen: String? = null) {
    private val byId = held.cards.associateBy { it.id }

    /** The courses that have a card or an exam to come, by title. */
    val courses: List<StudyCourse> = held.courses
        .filter { course -> held.cards.any { it.courseId == course.id } || held.exams.any { it.courseId == course.id && it.isToCome() } }
        .sortedWith(compareBy({ it.title }, { it.id }))

    /** The course listed; null for all, as when the one chosen is not here any more. */
    val course: String? = chosen?.takeIf { id -> courses.any { it.id == id } }

    /** How many cards are listed, due or not. */
    val size: Int = of(course).size

    /** The cards due today, the longest due first and those never recalled last. */
    val due: List<StudyCard> = of(course).filter { it.due(today) }
        .sortedWith(compareBy({ it.schedule == null }, { it.schedule?.nextOn }, { it.id }))

    /** When the next card is due; null when none has a day to come. */
    val nextOn: LocalDate? = of(course).mapNotNull { it.schedule?.nextOn }.filter { it > today }.minOrNull()

    /** The cards got wrong, the most often first. */
    val wrong: List<StudyCard> = of(course).filter { it.lapses > 0 }.sortedWith(compareBy({ -it.lapses }, { it.front }, { it.id }))

    /** The exams of today or later, the first first, then those without a date; each with how many cards its course has. */
    val exams: List<Pair<Exam, Int>> = held.exams
        .filter { it.isToCome() && (course == null || it.courseId == course) }
        .sortedWith(compareBy({ it.day == null }, { it.day }, { it.id }))
        .map { exam -> exam to of(exam.courseId).size }

    val refused: List<RefusedRecalls> get() = held.refused

    /** The cards are read again from the feed's start, as after an epoch change (D24): one missing may still come. */
    val again: Boolean get() = held.feed == FeedRead.AGAIN

    /** The feed was read to its end: a card missing is gone. */
    val whole: Boolean get() = held.feed == FeedRead.WHOLE

    /** How many cards are due today, of every course; none while they are read [again], as the count would be wrong. */
    val dueInAll: Int = if (again) 0 else held.cards.count { it.due(today) }

    fun card(id: String): StudyCard? = byId[id]

    fun courseTitle(id: String?): String? = held.courses.firstOrNull { it.id == id }?.title

    /**
     * The first card of a review past the card [after], of [course] when one is given, and unless [every] is asked for due
     * today. A review goes in the order of the ids, which no rating or edit moves, as the Hub's does.
     */
    fun next(course: String?, every: Boolean, after: String = ""): StudyCard? =
        held.cards.firstOrNull { it.id > after && it.isIn(course, every) }

    /** How many cards a review has left from [from] on, that one counted. */
    fun left(course: String?, every: Boolean, from: String): Int =
        held.cards.count { it.id == from || (it.id > from && it.isIn(course, every)) }

    private fun StudyCard.isIn(course: String?, every: Boolean) = (course == null || courseId == course) && (every || due(today))

    private fun Exam.isToCome() = lastDay == null || lastDay >= today

    private fun of(course: String?): List<StudyCard> = if (course == null) held.cards else held.cards.filter { it.courseId == course }
}
