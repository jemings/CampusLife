package campuslife.android.ui

import android.os.Bundle
import campuslife.android.lectures.Drawing
import campuslife.android.lectures.NoteVersion
import campuslife.android.lectures.OpenLecture
import campuslife.android.lectures.OpenMaterial
import campuslife.android.lectures.Place
import campuslife.android.lectures.Taken
import java.time.Instant

/**
 * What is open on "강의", for a process the system kills to leave behind ([LecturesModel.restore]). How many slides a deck
 * has is not of it: they are counted again. [of] is the hub_id of the owner it is of ([hubOf]).
 */
internal fun OpenLecture.toBundle(of: String? = null): Bundle = Bundle().also { out ->
    out.putString(HUB, of)
    out.putString(SESSION, session)
    out.putString(TITLE, title)
    note?.let { note ->
        out.putBundle(
            NOTE,
            Bundle().apply {
                putString(ID, note.id)
                putString(BODY, note.body)
                putString(CREATED_AT, note.createdAt.toString())
            },
        )
    }
    material?.let { out.putBundle(MATERIAL, it.toBundle()) }
}

internal fun OpenMaterial.toBundle(): Bundle = Bundle().also { out ->
    out.putString(KEY, key)
    out.putString(NAME, name)
    unfound?.let { out.putLong(UNFOUND, it) }
    pastEnd?.let { out.putLong(PAST_END, it) }
    taken?.let {
        out.putBoolean(TAKEN, true)
        out.putString(AT, it.at?.toString())
    }
    out.putIntArray(WITHOUT, drawing.without.toIntArray())
    drawing.ended?.let {
        out.putBoolean(ENDED, true)
        it.page?.let { page -> out.putInt(ENDED_AT, page) }
    }
    when (val place = place) {
        is Place.Page -> out.putInt(PAGE, place.page)
        is Place.Slide -> {
            out.putString(DECK, place.deck)
            out.putLong(SLIDE, place.slide)
        }
        is Place.Time -> out.putLong(TIME, place.ms)
        is Place.Piece -> out.putInt(PIECE, place.at)
        Place.Whole -> out.putBoolean(WHOLE, true)
    }
}

/** The hub_id of what [toBundle] saved; null when none was known. */
internal fun hubOf(saved: Bundle): String? = saved.getString(HUB)

/** What [toBundle] saved. */
internal fun lectureOf(saved: Bundle): OpenLecture? {
    val session = saved.getString(SESSION) ?: return null
    val note = saved.getBundle(NOTE)?.let { of ->
        val id = of.getString(ID)
        val body = of.getString(BODY)
        val createdAt = of.getString(CREATED_AT)?.let(Instant::parse)
        if (id != null && body != null && createdAt != null) NoteVersion(id, body, createdAt) else null
    }
    return OpenLecture(session, saved.getString(TITLE).orEmpty(), note, saved.getBundle(MATERIAL)?.let(::materialOf))
}

/** The material [toBundle] saved. */
internal fun materialOf(saved: Bundle): OpenMaterial? = saved.getString(KEY)?.let { key ->
    val deck = saved.getString(DECK)
    val place = when {
        deck != null -> Place.Slide(deck, saved.getLong(SLIDE))
        saved.containsKey(TIME) -> Place.Time(saved.getLong(TIME))
        saved.containsKey(PIECE) -> Place.Piece(saved.getInt(PIECE))
        saved.getBoolean(WHOLE) -> Place.Whole
        else -> Place.Page(saved.getInt(PAGE))
    }
    val unfound = if (saved.containsKey(UNFOUND)) saved.getLong(UNFOUND) else null
    val taken = if (saved.getBoolean(TAKEN)) Taken(saved.getString(AT)?.let(Instant::parse)) else null
    val pastEnd = if (saved.containsKey(PAST_END)) saved.getLong(PAST_END) else null
    val ended = if (saved.getBoolean(ENDED)) Drawing.End(if (saved.containsKey(ENDED_AT)) saved.getInt(ENDED_AT) else null) else null
    val drawing = Drawing(saved.getIntArray(WITHOUT)?.toSet().orEmpty(), ended)
    OpenMaterial(key, saved.getString(NAME), place, unfound, pastEnd, taken, drawing)
}

private const val HUB = "hub"
private const val SESSION = "session"
private const val TITLE = "title"
private const val NOTE = "note"
private const val MATERIAL = "material"
private const val ID = "id"
private const val BODY = "body"
private const val CREATED_AT = "created_at"
private const val KEY = "key"
private const val NAME = "name"
private const val UNFOUND = "unfound"
private const val PAST_END = "past_end"
private const val PAGE = "page"
private const val DECK = "deck"
private const val SLIDE = "slide"
private const val TIME = "time"
private const val PIECE = "piece"
private const val WHOLE = "whole"
private const val TAKEN = "taken"
private const val AT = "at"
private const val WITHOUT = "without"
private const val ENDED = "ended"
private const val ENDED_AT = "ended_at"
