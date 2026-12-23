package campuslife.android.lectures

import campuslife.android.data.FeedRead
import campuslife.android.data.MaterialShelf
import campuslife.wire.Locator
import campuslife.wire.Material
import campuslife.wire.Recording
import java.time.Instant
import java.time.LocalDate
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A LectureSession Item; [date] and [courseId] are null when its fields do not read. */
data class Lecture(val id: String, val title: String, val date: LocalDate?, val courseId: String?)

/** The lectures of a course; [title] is null for those whose course is not here. */
data class CourseLectures(val id: String?, val title: String?, val lectures: List<Lecture>)

/** The lectures by course, those without one last, the latest first in each; [read] is how much of the feed that is of. */
data class LectureList(val courses: List<CourseLectures>, val read: FeedRead) {
    companion object {
        /** [titles] are the courses' by id. */
        fun of(lectures: List<Lecture>, titles: Map<String, String>, read: FeedRead): LectureList {
            val latestFirst = compareByDescending<Lecture, LocalDate?>(nullsFirst<LocalDate>()) { it.date }.thenBy { it.title }.thenBy { it.id }
            val courses = lectures.groupBy { it.courseId?.takeIf(titles::containsKey) }
                .map { (id, of) -> CourseLectures(id, id?.let(titles::get), of.sortedWith(latestFirst)) }
                .sortedWith(compareBy<CourseLectures, String?>(nullsLast<String>()) { it.title }.thenBy { it.id.orEmpty() })
            return LectureList(courses, read)
        }
    }
}

/** A photo about a session, taken at [at]; [blob] is its bytes. */
data class LecturePhoto(val id: String, val at: Instant?, val blob: String)

/** A recording about a session: the Capture's audio, however many files it is kept in, begun at [at]. */
data class LectureRecording(val capture: String, val at: Instant?, val recording: Recording)

/** What a file of a session opens as here. */
enum class OpensAs {
    PAGES,
    SOUND,
    PICTURE,
    ;

    companion object {
        /**
         * As pages what Material opens, and beside it, by the type the Hub found in the bytes, an audio file (#179 decision
         * 7) and a picture. Null for the rest: a video among them, of which nothing is recorded or cited (D33).
         */
        fun of(file: MaterialShelf.Entry): OpensAs? {
            val type = file.attachment.detectedMime
            return when {
                file.material is Material.Opens -> PAGES
                type == null -> null
                type.startsWith("audio/") -> SOUND
                type.startsWith("image/") -> PICTURE
                else -> null
            }
        }
    }
}

/** What evidence is opened from: the files, the photos and the recordings a destination cites, as far as the rows here tell. */
interface Citable {
    val files: List<MaterialShelf.Entry>
    val photos: List<LecturePhoto>
    val recordings: List<LectureRecording>

    /** How much of the feed the rows are of: one missing is gone only when that is the whole (D40). */
    val read: FeedRead
}

/** What evidence at the Locators [of], cited elsewhere than in a lecture's note, opens from. */
data class CitedRows(
    override val files: List<MaterialShelf.Entry>,
    override val photos: List<LecturePhoto>,
    override val recordings: List<LectureRecording>,
    override val read: FeedRead,
    val of: Set<Locator>,
) : Citable

/** The page of one session, as far as the rows here tell. */
data class LectureDetail(
    val id: String,
    /** The session; null when it is not here, or is in the trash ([trashed]). */
    val lecture: Lecture?,
    val trashed: Boolean = false,
    /** The course's title. */
    val course: String? = null,
    /** The note the Hub made last. */
    val current: NoteVersion? = null,
    /** The notes before it, the latest first. */
    val earlier: List<NoteVersion> = emptyList(),
    val status: NoteStatus = NoteStatus.None,
    override val files: List<MaterialShelf.Entry> = emptyList(),
    override val photos: List<LecturePhoto> = emptyList(),
    override val recordings: List<LectureRecording> = emptyList(),
    /** Whether a recording of the session is on this device that the Hub was not sent yet. */
    val unsent: Boolean = false,
    override val read: FeedRead,
) : Citable {
    /**
     * The latest note, to go to from [version], the one read, which the Hub purged when [purged]; null when there is none
     * known to be later. While the feed is read again the latest one here may be an old one, and nothing is told of it.
     * After a purge it is whatever note is left.
     */
    fun latestAfter(version: NoteVersion, purged: Boolean): NoteVersion? = current?.takeIf {
        if (purged) read == FeedRead.WHOLE && it != version else read != FeedRead.AGAIN && it > version
    }

    /** Why no card is made of the note [version] now (#236 decision 7); null when one can be. */
    fun noCardsOf(version: NoteVersion?): NoCards? = when {
        trashed -> NoCards.SESSION
        read != FeedRead.WHOLE -> NoCards.FEED
        lecture == null -> NoCards.SESSION
        current != version -> NoCards.EARLIER
        else -> null
    }
}

/** Why the questions of a note make no card now. */
enum class NoCards {
    /** The feed was not read to its end, so the Hub may have a card this phone does not. */
    FEED,

    /** Its session is in the trash or gone. */
    SESSION,

    /** It is not the session's current note. */
    EARLIER,
}

/** The note the page shows: the one read, and until there is one the current. */
fun noteOf(open: OpenLecture, detail: LectureDetail?): NoteVersion? = open.note ?: detail?.takeIf { it.id == open.session }?.current

/** How the Hub's note jobs of a session stand, from the processing_summary it sent with the Item alone (D1). */
sealed interface NoteStatus {
    data object Making : NoteStatus

    /** The jobs are stopped, for [reasons], the Hub's codes. */
    data class Blocked(val reasons: List<String>) : NoteStatus

    data object Failed : NoteStatus

    data object None : NoteStatus

    companion object {
        /**
         * With a note ([hasNote]) only [Making] is told: the summary counts the jobs of earlier notes too, and one of
         * those may be what is blocked.
         */
        fun of(summary: JsonObject?, hasNote: Boolean): NoteStatus {
            fun count(state: String): Long = (summary?.get(state) as? JsonPrimitive)?.content?.toLongOrNull() ?: 0
            return when {
                listOf("pending", "running", "retry_wait").any { count(it) > 0 } -> Making
                hasNote -> None
                count("blocked") > 0 -> Blocked((summary?.get("blocked_reasons") as? JsonObject)?.keys.orEmpty().sorted())
                count("failed") > 0 -> Failed
                else -> None
            }
        }
    }
}
