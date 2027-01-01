package campuslife.android.lectures

import campuslife.android.data.FeedRead
import campuslife.android.data.MaterialShelf
import campuslife.wire.Locator
import campuslife.wire.AttachmentRole
import campuslife.wire.Material
import campuslife.wire.Recording
import java.time.Instant
import java.time.LocalDate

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

/** A photo, taken at [at] and kept in the Capture [capture]; [blob] is its bytes. */
data class LecturePhoto(val id: String, val at: Instant?, val blob: String, val capture: String, val type: String? = null)

/** A recording about a session: the Capture's audio, however many files it is kept in, begun at [at]. */
data class LectureRecording(val capture: String, val at: Instant?, val recording: Recording)

/** What a file of a session opens as here. */
enum class OpensAs {
    PAGES,
    SOUND,
    PICTURE,
    TEXT,
    ;

    companion object {
        /** As pages what Material opens, and the rest by the type found in the bytes ([ofType]). What was shared as a text is one. */
        fun of(file: MaterialShelf.Entry): OpensAs? = when {
            file.material is Material.Opens -> PAGES
            file.attachment.role == AttachmentRole.TEXT -> TEXT
            else -> ofType(file.attachment.detectedMime)
        }

        /** Null for a type the app does not show: a video among them, of which nothing is recorded or cited (D33). */
        fun ofType(detected: String?): OpensAs? = when {
            detected == null -> null
            detected == Material.PDF -> PAGES
            detected.startsWith("audio/") -> SOUND
            detected.startsWith("image/") -> PICTURE
            detected.startsWith("text/") || detected in WRITTEN -> TEXT
            else -> null
        }

        /** The types that are text to read, though their names do not say so (the family text/plain of mediaType). */
        private val WRITTEN = setOf(
            "application/json", "application/xml", "application/xhtml+xml", "application/yaml",
            "application/x-subrip", "application/x-sami", "application/x-ipynb+json",
        )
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

data class LectureCard(val id: String, val front: String)

/** The page of one session, as far as the rows here tell. */
data class LectureDetail(
    val id: String,
    /** The session; null when it is not here, or is in the trash ([trashed]). */
    val lecture: Lecture?,
    val trashed: Boolean = false,
    /** The course's title. */
    val course: String? = null,
    /** The note made last. */
    val current: NoteVersion? = null,
    /** The notes before it, the latest first. */
    val earlier: List<NoteVersion> = emptyList(),
    override val files: List<MaterialShelf.Entry> = emptyList(),
    override val photos: List<LecturePhoto> = emptyList(),
    override val recordings: List<LectureRecording> = emptyList(),
    /** The quick notes and the addresses about it. */
    val words: List<Thing.Words> = emptyList(),
    /** The cards made for it by hand. */
    val cards: List<LectureCard> = emptyList(),
    /** Whether a recording of the session is not finished yet: it goes on, or could not be stored. */
    val unfinished: Boolean = false,
    override val read: FeedRead,
) : Citable {
    /**
     * The latest note, to go to from [version], the one read, which was purged when [purged]; null when there is none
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
    /** The rows are not all here, so there may be a card already. */
    FEED,

    /** Its session is in the trash or gone. */
    SESSION,

    /** It is not the session's current note. */
    EARLIER,
}

/** The note the page shows: the one read, and until there is one the current. */
fun noteOf(open: OpenLecture, detail: LectureDetail?): NoteVersion? = open.note ?: detail?.takeIf { it.id == open.session }?.current
