package campuslife.android.ui

import android.os.Bundle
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
    material?.let { material ->
        out.putBundle(
            MATERIAL,
            Bundle().apply {
                putString(KEY, material.key)
                putString(NAME, material.name)
                material.unfound?.let { putLong(UNFOUND, it) }
                material.pastEnd?.let { putLong(PAST_END, it) }
                material.taken?.let {
                    putBoolean(TAKEN, true)
                    putString(AT, it.at?.toString())
                }
                when (val place = material.place) {
                    is Place.Page -> putInt(PAGE, place.page)
                    is Place.Slide -> {
                        putString(DECK, place.deck)
                        putLong(SLIDE, place.slide)
                    }
                    is Place.Time -> putLong(TIME, place.ms)
                    Place.Whole -> putBoolean(WHOLE, true)
                }
            },
        )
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
    val material = saved.getBundle(MATERIAL)?.let { of ->
        of.getString(KEY)?.let { key ->
            val deck = of.getString(DECK)
            val place = when {
                deck != null -> Place.Slide(deck, of.getLong(SLIDE))
                of.containsKey(TIME) -> Place.Time(of.getLong(TIME))
                of.getBoolean(WHOLE) -> Place.Whole
                else -> Place.Page(of.getInt(PAGE))
            }
            val unfound = if (of.containsKey(UNFOUND)) of.getLong(UNFOUND) else null
            val taken = if (of.getBoolean(TAKEN)) Taken(of.getString(AT)?.let(Instant::parse)) else null
            val pastEnd = if (of.containsKey(PAST_END)) of.getLong(PAST_END) else null
            OpenMaterial(key, of.getString(NAME), place, unfound, pastEnd, taken)
        }
    }
    return OpenLecture(session, saved.getString(TITLE).orEmpty(), note, material)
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
private const val WHOLE = "whole"
private const val TAKEN = "taken"
private const val AT = "at"
