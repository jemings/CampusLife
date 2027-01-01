package campuslife.android.lectures

import campuslife.android.data.FeedRead
import campuslife.android.data.MaterialShelf
import campuslife.wire.AttachmentRole
import campuslife.wire.Capture
import campuslife.wire.Locator
import campuslife.wire.MediaAnchor
import java.time.Instant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/** One thing taken in, as any list shows it: every list and screen asks this what it is and what the app opens it as. */
sealed interface Thing {
    /** Unlike that of every other thing. */
    val id: String

    /** The Capture it came with. */
    val capture: String

    /** When it was taken in; null when its row does not tell. */
    val at: Instant?

    /** What it opens as here; null when only another app may open it. */
    val opens: OpensAs?

    /** The Locator of all of it; null for [Words], which are in no file. */
    val whole: Locator?

    /** A file, or a text another app shared. */
    data class File(val entry: MaterialShelf.Entry) : Thing {
        override val id: String get() = entry.attachment.id
        override val capture: String get() = entry.attachment.captureId
        override val at: Instant? get() = entry.createdAt
        override val opens: OpensAs? get() = OpensAs.of(entry)
        override val whole: Locator get() = Locator.Document(1, entry.attachment.blobSha256)
    }

    data class Photo(val photo: LecturePhoto) : Thing {
        override val id: String get() = photo.id
        override val capture: String get() = photo.capture
        override val at: Instant? get() = photo.at
        override val opens: OpensAs get() = OpensAs.PICTURE
        override val whole: Locator get() = Locator.ImageRegion(1, photo.blob, JsonArray(listOf(0, 0, 1, 1).map(::JsonPrimitive)))
    }

    data class Sound(val recording: LectureRecording) : Thing {
        override val id: String get() = recording.capture
        override val capture: String get() = recording.capture
        override val at: Instant? get() = recording.at
        override val opens: OpensAs get() = OpensAs.SOUND

        /** Of its first part here: that one alone is found when the timeline of the recording does not tell. */
        override val whole: Locator? get() = recording.first?.let { Locator.MediaTime(1, MediaAnchor.Blob(it), 0, 1) }
    }

    /**
     * What a Capture says itself: a quick note, or a note or an address that came with files when it [hasFiles], which are
     * things of their own beside it.
     */
    data class Words(val of: Capture, val hasFiles: Boolean = false) : Thing {
        /** A recording has the id of its Capture. */
        override val id: String get() = "words:${of.id}"
        override val capture: String get() = of.id
        override val at: Instant get() = of.createdAt
        override val opens: OpensAs get() = OpensAs.TEXT
        override val whole: Locator? get() = null
        val text: String get() = listOfNotNull(of.userNote, of.url).joinToString("\n\n")
    }
}

/**
 * All that was taken in and is on this phone, the last first; [lectures] are those there are that show a thing, by its id, and
 * [captures] the ids of the Captures it was read from.
 */
data class Stock(
    val things: List<Thing>,
    private val lectures: Map<String, List<Lecture>> = emptyMap(),
    private val captures: Set<String> = emptySet(),
) : Citable {
    override val files: List<MaterialShelf.Entry> = things.filterIsInstance<Thing.File>().map { it.entry }
    override val photos: List<LecturePhoto> = things.filterIsInstance<Thing.Photo>().map { it.photo }
    override val recordings: List<LectureRecording> = things.filterIsInstance<Thing.Sound>().map { it.recording }
    override val read: FeedRead get() = FeedRead.WHOLE

    /** What "자료" lists: the photos and the recordings of a lecture are many, and are found there. */
    val listed: List<Thing> = things.filter { it !is Thing.Photo && it !is Thing.Sound || it.id !in lectures }

    private val byCapture = things.groupBy { it.capture }

    /** The lectures [thing] is of. */
    fun lecturesOf(thing: Thing): List<Lecture> = lectures[thing.id].orEmpty()

    /** What came with the Capture [id]. */
    fun of(id: String): List<Thing> = byCapture[id].orEmpty()

    /** What there is of the Capture [id], nothing once all was deleted; null of one taken in since this was read. */
    fun leftOf(id: String): List<Thing>? = of(id).takeIf { id in captures }
}

/** Whether another app shared it as a text, which has no name of its own. */
val MaterialShelf.Entry.isSharedText: Boolean get() = attachment.role == AttachmentRole.TEXT
