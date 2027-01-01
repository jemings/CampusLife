package campuslife.android.ui

import android.os.Bundle
import campuslife.android.agenda.ItemChange
import campuslife.android.agenda.ItemCreate
import campuslife.android.data.UserData
import campuslife.wire.ItemKind
import java.time.Instant

/** What was typed on a form that makes or changes an Item, as [toBundle] saved it: [of] is the Item it changes, null for a new one. */
internal class TypedForm(val of: String?, val isOpen: Boolean, val draft: ItemCreate.Draft, val reminder: ItemCreator.Reminder, private val bodyTyped: Boolean) {
    /** The draft over [view], whose body it has unless another was typed. */
    fun over(view: UserData.ItemView): ItemCreate.Draft = if (bodyTyped) draft else draft.copy(body = ItemChange.draftOf(view).body)
}

/**
 * The forms typed on, of which [open] is the one open, for a process the system kills to leave behind ([ItemCreator.restore]);
 * null for none. One that would have them say more than the system keeps is left out, as the app would die as it is put away.
 */
internal fun List<ItemCreator.Form>.toBundle(open: ItemCreator.Form?): Bundle? {
    val saved = Bundle()
    var left = SAVED_CHARS
    for (form in this) {
        val bodyTyped = form.of == null || form.draft.body != ItemChange.draftOf(form.of).body
        val says = form.draft.title.length + if (bodyTyped) form.draft.body.length else 0
        if (says > left) continue
        left -= says
        saved.putBundle("${saved.size()}", form.toBundle(bodyTyped, isOpen = form.id == open?.id))
    }
    return saved.takeUnless { it.isEmpty }
}

/** The body of an Item is left out while it is as it was drawn. */
private fun ItemCreator.Form.toBundle(bodyTyped: Boolean, isOpen: Boolean): Bundle {
    val body = draft.body.takeIf { bodyTyped }.orEmpty()
    return Bundle().apply {
        putString(OF, of?.id)
        putBoolean(OPEN, isOpen)
        putString(KIND, draft.kind.value)
        putString(COURSE, draft.courseId)
        putString(DATES, draft.dates?.name)
        putString(LECTURE, draft.lecture?.id)
        putString(LECTURE_TITLE, draft.lecture?.title)
        putBoolean(REPEAT, draft.repeat)
        putBoolean(BODY_TYPED, bodyTyped)
        putStringArray(
            TEXTS,
            with(draft) { arrayOf(title, body, date, time, endDate, endTime, start, end, from, until, reminder.date, reminder.time) },
        )
        putIntArray(WEEKDAYS, draft.weekdays.toIntArray())
        putLongArray(REMINDERS, draft.reminders.map(Instant::toEpochMilli).toLongArray())
    }
}

/** What [toBundle] saved, without what another build saved in another form. */
internal fun typedOf(saved: Bundle): List<TypedForm> = List(saved.size()) { saved.getBundle("$it")?.let(::formOf) }.filterNotNull()

private fun formOf(saved: Bundle): TypedForm? {
    val texts = saved.getStringArray(TEXTS)?.takeIf { it.size == TEXTS_SAVED } ?: return null
    val draft = ItemCreate.Draft(
        kind = ItemKind(saved.getString(KIND) ?: return null),
        title = texts[0],
        repeat = saved.getBoolean(REPEAT),
        date = texts[2],
        time = texts[3],
        endDate = texts[4],
        endTime = texts[5],
        reminders = saved.getLongArray(REMINDERS)?.map(Instant::ofEpochMilli).orEmpty(),
        weekdays = saved.getIntArray(WEEKDAYS)?.toSet().orEmpty(),
        start = texts[6],
        end = texts[7],
        from = texts[8],
        until = texts[9],
        body = texts[1],
        courseId = saved.getString(COURSE),
        lecture = saved.getString(LECTURE)?.let { ItemCreate.OfLecture(it, saved.getString(LECTURE_TITLE).orEmpty()) },
        dates = saved.getString(DATES)?.let { name -> ItemCreate.Dates.entries.find { it.name == name } },
    )
    return TypedForm(saved.getString(OF), saved.getBoolean(OPEN), draft, ItemCreator.Reminder(texts[10], texts[11]), saved.getBoolean(BODY_TYPED))
}

/** The most the forms say in a saved state; all the states of the app share about a megabyte. */
private const val SAVED_CHARS = 100_000
private const val TEXTS_SAVED = 12
private const val OF = "of"
private const val OPEN = "open"
private const val KIND = "kind"
private const val COURSE = "course"
private const val DATES = "dates"
private const val LECTURE = "lecture"
private const val LECTURE_TITLE = "lecture_title"
private const val REPEAT = "repeat"
private const val BODY_TYPED = "body_typed"
private const val TEXTS = "texts"
private const val WEEKDAYS = "weekdays"
private const val REMINDERS = "reminders"
