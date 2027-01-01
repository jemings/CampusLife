package campuslife.android.ui

import android.os.Bundle
import campuslife.android.data.Review
import campuslife.android.ui.InboxModel.Begun
import campuslife.android.ui.InboxModel.Make
import campuslife.wire.ItemKind

/**
 * What the user typed and chose on the Inbox, for a process the system kills to leave behind ([InboxModel.restore]). What is
 * being stored is saved as such: the process may go before the store has it, or after. A title that would have them say more than
 * the system keeps is left out ([kept]).
 */
internal fun Begun.toBundle(): Bundle = Bundle().also { out ->
    out.putStringArrayList(ASKED, ArrayList(asked + storing))
    out.putBundle(
        MAKES,
        Bundle().also { all ->
            makes.map { (id, make) -> Bundle().apply { putBundle(id, make.toBundle()) } }.kept(SAVED_CHARS).forEach(all::putAll)
        },
    )
}

private fun Make.toBundle() = Bundle().also {
    it.putString(TITLE, title)
    it.putString(KIND, kind)
    it.putString(COURSE, course)
}

/** What [toBundle] saved, by this build or another: a kind this one does not know is left out. */
internal fun begunOf(saved: Bundle): Begun {
    val makes = saved.getBundle(MAKES)
    return Begun(
        asked = saved.getStringArrayList(ASKED).orEmpty().toSet(),
        makes = makes?.keySet().orEmpty().mapNotNull { id -> makes?.getBundle(id)?.let { id to makeOf(it) } }.toMap(),
    )
}

private fun makeOf(saved: Bundle) =
    Make(saved.getString(TITLE).orEmpty(), saved.getString(KIND)?.takeIf { ItemKind(it) in Review.MADE_KINDS }, saved.getString(COURSE))

private const val ASKED = "asked"
private const val MAKES = "makes"
private const val TITLE = "name"
private const val KIND = "kind"
private const val COURSE = "course"
