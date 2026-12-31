package campuslife.android.lectures

import campuslife.wire.Jump
import java.time.Instant

/**
 * An Artifact whose body the app reads, a lecture_note of a session or a transcript of an audio file: [body] is its
 * content Blob. It never changes; one made anew is another (D9).
 */
data class NoteVersion(val id: String, val body: String, val createdAt: Instant) : Comparable<NoteVersion> {
    /** The one made later is the greater, as currentArtifact picks the current one. */
    override fun compareTo(other: NoteVersion): Int = compareValuesBy(this, other, { it.createdAt }, { it.id })
}

/** Where in a material the user is, or is to be once it opens. */
sealed interface Place {
    /** A place in a document that shows as pages. */
    sealed interface InPages : Place {
        /** The page it is likely to be, from 0, while the document's pages are not known: what is fetched for it begins there. */
        val likely: Int

        /** The page to show first of the [pages] the document has, from 0. */
        fun first(pages: Int): Int
    }

    data class Page(val page: Int) : InPages {
        override val likely: Int get() = page

        override fun first(pages: Int): Int = page
    }

    /** Slide [slide] of [deck], a presentation's Blob; [counted] once its slides were, or could not be, counted. */
    data class Slide(val deck: String, val slide: Long, val counted: Slides? = null) : InPages {
        override val likely: Int get() = (slide - 1).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

        /** The slide's page of [pages]; null when it is not known to be one. */
        fun page(pages: Int): Int? = Jump.slidePage(slide, counted?.count, pages)

        override fun first(pages: Int): Int = page(pages) ?: 0
    }

    /** [ms] into an audio file, a part of a recording being one: where it rests, or began to sound ([Playing]). */
    data class Time(val ms: Long) : Place

    /** The piece of a text the reader is at, from 0. */
    data class Piece(val at: Int) : Place

    /** All of a photo at once. */
    data object Whole : Place
}

/** How many slides a deck has; null when nothing here tells. */
data class Slides(val count: Long?)

/** That a material has no name, being a recording, a photo or a text another app shared, and is called by when it was taken in; [at] is null when its row does not tell. */
data class Taken(val at: Instant?)

/**
 * How it went to draw a document, whose pages may end the process they are drawn in: the pages [without], from 0, did and are not
 * drawn again. Once it [ended] nothing of the document is drawn until the user has it opened again.
 */
data class Drawing(val without: Set<Int> = emptySet(), val ended: End? = null) {
    /** What ended the process: its [page], from 0, or null when that is not known. */
    data class End(val page: Int?)

    fun after(end: End) = Drawing(without + listOfNotNull(end.page), end)

    fun again() = copy(ended = null)
}

/**
 * The material open: [key] is its MaterialsModel.Subject's, [name] its file's. Of a recording it is the part that plays,
 * and going on into the next one makes that the material.
 */
data class OpenMaterial(
    val key: String,
    val name: String?,
    val place: Place = Place.Page(0),
    /** The slide it was opened for, when no page is known to be that one's and it opened at its start. */
    val unfound: Long? = null,
    /** The page, from 1, it was opened for, when the document ends before it and its last page shows. */
    val pastEnd: Long? = null,
    /** Set for a recording's part, a photo and a shared text; null for a file, whether or not that has a name. */
    val taken: Taken? = null,
    val drawing: Drawing = Drawing(),
)

/**
 * What is open on "강의" (#179): the lecture session, the version of its note being read, and the material over its list
 * with the place in it. Only [after] changes it, and only for what the user did or was shown. That a row went, came anew
 * or is not here yet changes nothing here: what is said of it is found where it is drawn.
 */
data class OpenLecture(
    val session: String,
    /** Its title as it was opened, to say which it was once it is gone. */
    val title: String,
    /** The note read, which another made since does not replace; null until one was shown or chosen, and then the current one is next. */
    val note: NoteVersion? = null,
    val material: OpenMaterial? = null,
)

sealed interface LectureEvent {
    data class Opened(val session: String, val title: String) : LectureEvent

    /** The text of [version] came onto the page of [session]. */
    data class NoteShown(val session: String, val version: NoteVersion) : LectureEvent

    /** The user asked for [version] of the note. */
    data class NoteChosen(val version: NoteVersion) : LectureEvent

    /** What happens to the material open, whatever destination has it: [OpenMaterial] and these are the same on each (#236). */
    sealed interface OfMaterial : LectureEvent

    data class MaterialOpened(val material: OpenMaterial) : OfMaterial

    /** The slides of [deck] were counted. */
    data class Counted(val deck: String, val slides: Slides) : OfMaterial

    /** The document [slide] is in turned out to have [pages] pages. */
    data class SlidePlaced(val slide: Place.Slide, val pages: Int) : OfMaterial

    /** The document cited at [page] turned out to have [pages] pages. */
    data class PagePlaced(val page: Place.Page, val pages: Int) : OfMaterial

    /** The viewer of the material [key] shows [page], which of a text is a piece. */
    data class Turned(val key: String, val page: Int) : OfMaterial

    /** What draws the document [key] came to [end]. */
    data class DrawingEnded(val key: String, val end: Drawing.End) : OfMaterial

    /** The user has the document open drawn again. */
    data object DrawnAgain : OfMaterial

    /** The audio file [key] rests at [ms]. */
    data class Rested(val key: String, val ms: Long) : OfMaterial

    data object MaterialClosed : OfMaterial

    /** To the list of lectures, whatever is open. */
    data object Left : LectureEvent
}

/** What is open once [event] happened; null is the list of lectures. */
fun OpenLecture?.after(event: LectureEvent): OpenLecture? = when (event) {
    is LectureEvent.Opened -> OpenLecture(event.session, event.title)
    LectureEvent.Left -> null
    is LectureEvent.NoteShown -> this?.let { if (it.session == event.session && it.note == null) it.copy(note = event.version) else it }
    is LectureEvent.NoteChosen -> this?.copy(note = event.version)
    is LectureEvent.OfMaterial -> this?.copy(material = material.after(event))
}

/** The material open once [event] happened; null is none. */
fun OpenMaterial?.after(event: LectureEvent.OfMaterial): OpenMaterial? = when (event) {
    is LectureEvent.MaterialOpened -> event.material
    LectureEvent.MaterialClosed -> null
    is LectureEvent.Counted -> placed { place -> if (place is Place.Slide && place.deck == event.deck) place.copy(counted = event.slides) else place }
    is LectureEvent.SlidePlaced -> this?.takeIf { it.place == event.slide }?.let { material ->
        val page = event.slide.page(event.pages)
        material.copy(place = Place.Page(page ?: 0), unfound = event.slide.slide.takeIf { page == null })
    } ?: this
    is LectureEvent.PagePlaced -> this?.takeIf { it.place == event.page && event.page.page >= event.pages }
        ?.copy(place = Place.Page(event.pages - 1), pastEnd = event.page.page + 1L) ?: this
    is LectureEvent.Rested -> if (this?.key == event.key) placed { if (it is Place.Time) Place.Time(event.ms) else it } else this
    is LectureEvent.Turned -> if (this?.key == event.key) placed { if (it is Place.Piece) Place.Piece(event.page) else Place.Page(event.page) } else this
    is LectureEvent.DrawingEnded -> if (this?.key == event.key) copy(drawing = drawing.after(event.end)) else this
    LectureEvent.DrawnAgain -> this?.copy(drawing = drawing.again())
}

private fun OpenMaterial?.placed(change: (Place) -> Place): OpenMaterial? = this?.copy(place = change(place))
