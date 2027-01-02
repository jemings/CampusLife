package campuslife.android.ui

import android.os.Bundle
import campuslife.android.agenda.ItemChange
import campuslife.android.agenda.ItemCreate
import campuslife.android.data.UserData
import campuslife.wire.ItemKind
import java.time.Instant

/**
 * What was typed on a form that makes or changes an Item, as [toBundle] saved it: [of] is the Item it changes, null for a new one.
 * It was [began] with what was drawn then, but for the body of an Item.
 */
internal class TypedForm(
    val of: String?,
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
 * null for none. One that would have them say more than the system keeps is left out ([kept]).
 */
internal fun List<ItemCreator.Form>.toBundle(open: ItemCreator.Form?): Bundle? {
    val saved = Bundle()
    map { form -> form.toBundle(bodyTyped = form.of == null || form.draft.body != ItemChange.draftOf(form.of).body, isOpen = form.id == open?.id) }
        .kept(SAVED_CHARS).forEachIndexed { at, form -> saved.putBundle("$at", form) }
    return saved.takeUnless { it.isEmpty }
}

/** The body of an Item is left out while it is as it was drawn. */
private fun ItemCreator.Form.toBundle(bodyTyped: Boolean, isOpen: Boolean) = Bundle().apply {
    putString(OF, of?.id)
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
    it.putStringArray(TEXTS, copy(body = body).texts.toTypedArray())
    it.putIntArray(WEEKDAYS, weekdays.toIntArray())
    it.putLongArray(REMINDERS, reminders.map(Instant::toEpochMilli).toLongArray())
}

/** What [toBundle] saved, without what another build saved in another form. */
internal fun typedOf(saved: Bundle): List<TypedForm> = List(saved.size()) { saved.getBundle("$it")?.let(::formOf) }.filterNotNull()

private fun formOf(saved: Bundle): TypedForm? {
    val (date, time) = saved.getStringArray(REMINDER)?.takeIf { it.size == 2 } ?: return null
    return TypedForm(
        saved.getString(OF),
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

/**
 * Those of these that say no more than [chars] letters together, whatever field or list they are in. What the app saves in all
 * may be about a megabyte, and with more it dies as it is put away; what is typed or pasted into a field has no such end.
 */
internal fun List<Bundle>.kept(chars: Int): List<Bundle> {
    var left = chars
    return filter { each -> (each.letters() <= left).also { if (it) left -= each.letters() } }
}

private fun Bundle.letters(): Int = keySet().sumOf { key ->
    @Suppress("DEPRECATION")
    when (val value = get(key)) {
        is Bundle -> value.letters()
        is String -> value.length
        is Array<*> -> value.sumOf { (it as? String)?.length ?: 0 }
        else -> 0
    }
}

/** The most the forms of a tab, or the titles typed on the Inbox, say in a saved state. */
internal const val SAVED_CHARS = 100_000

/** The most the one name, due time or reminder being typed, or the words of the search, say there. */
internal const val FIELD_CHARS = 10_000
private const val TEXTS_SAVED = 10
private const val OF = "of"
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
