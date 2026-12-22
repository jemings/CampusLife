package campuslife.android.lectures

import campuslife.wire.Jump
import java.time.Instant

/** A lecture_note Artifact of a session: [body] is its content Blob. It never changes; a note made anew is another (D9). */
data class NoteVersion(val id: String, val body: String, val createdAt: Instant)

/** Where in a material the user is, or is to be once it opens. */
sealed interface Place {
    /** The page to show first of the [pages] a document has, from 0. */
    fun first(pages: Int): Int

    data class Page(val page: Int) : Place {
        override fun first(pages: Int): Int = page
    }

    /** Slide [slide] of [deck], a presentation's Blob; [counted] once its slides were, or could not be, counted. */
    data class Slide(val deck: String, val slide: Long, val counted: Slides? = null) : Place {
        override fun first(pages: Int): Int = Jump.slidePage(slide, counted?.count, pages) ?: 0
    }
}

/** How many slides a deck has; null when nothing here tells. */
data class Slides(val count: Long?)

/** The material open: [key] is its MaterialsModel.Subject's, [name] its file's. */
data class OpenMaterial(val key: String, val name: String?, val place: Place = Place.Page(0))

/**
 * What is open on "강의" (#179): the lecture session, the version of its note being read, and the material over its list
 * with the place in it. Only [after] changes it, and only for what the user did or was shown. That a row went, came anew
 * or is not here yet changes nothing here: what is said of it is found where it is drawn.
 */
data class OpenLecture(
    val session: String,
    /** Its title as it was opened, to say which it was once it is gone. */
    val title: String,
    /** The note read, which another made since does not replace; null until one was shown, and then the current one is next. */
    val note: NoteVersion? = null,
    val material: OpenMaterial? = null,
)

sealed interface LectureEvent {
    data class Opened(val session: String, val title: String) : LectureEvent

    /** The text of [version] came onto the page of [session]. */
    data class NoteShown(val session: String, val version: NoteVersion) : LectureEvent

    /** The user asked for [version] of the note; for the current one, whichever that is, with null. */
    data class NoteChosen(val version: NoteVersion?) : LectureEvent

    data class MaterialOpened(val material: OpenMaterial) : LectureEvent

    /** The slides of [deck] were counted. */
    data class Counted(val deck: String, val slides: Slides) : LectureEvent

    /** The viewer of the material [key] shows [page]. */
    data class Turned(val key: String, val page: Int) : LectureEvent

    data object MaterialClosed : LectureEvent

    /** Back: the material closes, then the session. */
    data object Back : LectureEvent

    /** To the list of lectures, whatever is open. */
    data object Left : LectureEvent
}

/** What is open once [event] happened; null is the list of lectures. */
fun OpenLecture?.after(event: LectureEvent): OpenLecture? = when (event) {
    is LectureEvent.Opened -> OpenLecture(event.session, event.title)
    LectureEvent.Left -> null
    LectureEvent.Back -> this?.takeIf { it.material != null }?.copy(material = null)
    is LectureEvent.NoteShown -> this?.let { if (it.session == event.session && it.note == null) it.copy(note = event.version) else it }
    is LectureEvent.NoteChosen -> this?.copy(note = event.version)
    is LectureEvent.MaterialOpened -> this?.copy(material = event.material)
    LectureEvent.MaterialClosed -> this?.copy(material = null)
    is LectureEvent.Counted -> placed { place -> if (place is Place.Slide && place.deck == event.deck) place.copy(counted = event.slides) else place }
    is LectureEvent.Turned -> if (this?.material?.key == event.key) placed { Place.Page(event.page) } else this
}

private fun OpenLecture?.placed(change: (Place) -> Place): OpenLecture? =
    this?.copy(material = material?.let { it.copy(place = change(it.place)) })
