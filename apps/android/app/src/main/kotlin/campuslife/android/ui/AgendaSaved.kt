package campuslife.android.ui

import android.os.Bundle
import campuslife.android.agenda.ItemChange
import campuslife.android.agenda.ItemCreate
import campuslife.android.data.UserData
import campuslife.wire.ItemKind
import java.time.Instant

/**
 * What was typed on a form that makes or changes an Item, as [toBundle] saved it: [of] is the Item it changes, null for a new one,
 * and [key] the form's ([ItemCreator.Form.key]). It was [began] with what was drawn then, but for the body of an Item.
 */
internal class TypedForm(
    val of: String?,
    val key: String?,
    val isOpen: Boolean,
    val draft: ItemCreate.Draft,
    val began: ItemCreate.Draft,
    val reminder: ItemCreator.Reminder,
    private val bodyTyped: Boolean,
) {
    /** What was typed, over [view] as it is now. */
    fun over(view: UserData.ItemView): ItemCreate.Draft {
        val over = ItemChange.retyped(draft, drawn = began, now = ItemChange.draftOf(view))
        return if (bodyTyped) over.copy(body = draft.body) else over
    }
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
        val says = form.began.title.length + form.draft.title.length + if (bodyTyped) form.draft.body.length else 0
        if (says > left) continue
        left -= says
        saved.putBundle("${saved.size()}", form.toBundle(bodyTyped, isOpen = form.id == open?.id))
    }
    return saved.takeUnless { it.isEmpty }
}

/** The body of an Item is left out while it is as it was drawn. */
private fun ItemCreator.Form.toBundle(bodyTyped: Boolean, isOpen: Boolean) = Bundle().apply {
    putString(OF, of?.id)
    putString(KEY, key)
    putBoolean(OPEN, isOpen)
    putBoolean(BODY_TYPED, bodyTyped)
    putStringArray(REMINDER, arrayOf(reminder.date, reminder.time))
    putBundle(DRAFT, draft.toBundle(draft.body.takeIf { bodyTyped }.orEmpty()))
    putBundle(BEGAN, began.toBundle(body = ""))
}

private fun ItemCreate.Draft.toBundle(body: String) = Bundle().also {
    it.putString(KIND, kind.value)
    it.putString(COURSE, courseId)
    it.putString(DATES, dates?.name)
    it.putString(LECTURE, lecture?.id)
    it.putString(LECTURE_TITLE, lecture?.title)
    it.putBoolean(REPEAT, repeat)
    it.putBoolean(MOVE, moveReminders)
    it.putStringArray(TEXTS, arrayOf(title, body, date, time, endDate, endTime, start, end, from, until))
    it.putIntArray(WEEKDAYS, weekdays.toIntArray())
    it.putLongArray(REMINDERS, reminders.map(Instant::toEpochMilli).toLongArray())
}

/** What [toBundle] saved, without what another build saved in another form. */
internal fun typedOf(saved: Bundle): List<TypedForm> = List(saved.size()) { saved.getBundle("$it")?.let(::formOf) }.filterNotNull()

private fun formOf(saved: Bundle): TypedForm? {
    val (date, time) = saved.getStringArray(REMINDER)?.takeIf { it.size == 2 } ?: return null
    return TypedForm(
        saved.getString(OF),
        saved.getString(KEY),
        saved.getBoolean(OPEN),
        draftOf(saved.getBundle(DRAFT)) ?: return null,
        draftOf(saved.getBundle(BEGAN)) ?: return null,
        ItemCreator.Reminder(date, time),
        saved.getBoolean(BODY_TYPED),
    )
}

private fun draftOf(saved: Bundle?): ItemCreate.Draft? {
    val texts = saved?.getStringArray(TEXTS)?.takeIf { it.size == TEXTS_SAVED } ?: return null
    return ItemCreate.Draft(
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
        moveReminders = saved.getBoolean(MOVE),
    )
}

/** The most the forms say in a saved state; all the states of the app share about a megabyte. */
private const val SAVED_CHARS = 100_000
private const val TEXTS_SAVED = 10
private const val OF = "of"
private const val KEY = "key"
private const val DRAFT = "draft"
private const val BEGAN = "began"
private const val REMINDER = "reminder"
private const val MOVE = "move"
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
