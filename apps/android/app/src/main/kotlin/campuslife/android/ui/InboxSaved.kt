package campuslife.android.ui

import android.os.Bundle
import campuslife.android.data.Review
import campuslife.android.ui.InboxModel.Begun
import campuslife.android.ui.InboxModel.Edit
import campuslife.android.ui.InboxModel.Make
import campuslife.wire.Cell
import campuslife.wire.CellValue
import campuslife.wire.ItemKind
import campuslife.wire.Priority
import campuslife.wire.Progress
import java.time.LocalDateTime
import java.time.format.DateTimeParseException

/**
 * What the user typed and chose on the Inbox, for a process the system kills to leave behind ([InboxModel.restore]). What is
 * being stored is saved as such: the process may go before the store has it, or after.
 */
internal fun Begun.toBundle(): Bundle = Bundle().also { out ->
    out.putString(OPEN, open)
    out.putStringArrayList(AGAIN, ArrayList(again))
    out.putBundle(ASKED, Bundle().apply { for ((id, at) in asked + storing) putLong(id, at) })
    out.putBundle(
        EDITS,
        bundled(edits) { edit ->
            putString(NAME, edit.name)
            edit.ownCategory?.let { putBoolean(OWN, it) }
            putStringArrayList(CHANGES, ArrayList(edit.changes.map { (cell, value) -> cell.name + "=" + saved(value) }))
        },
    )
    out.putBundle(
        MAKES,
        bundled(makes) { make ->
            putString(NAME, make.title)
            putString(KIND, make.kind)
        },
    )
}

/** What [toBundle] saved, by this build or another: a cell, a value or a kind this one does not know is left out. */
internal fun begunOf(saved: Bundle): Begun = Begun(
    open = saved.getString(OPEN),
    again = saved.getStringArrayList(AGAIN).orEmpty().toSet(),
    asked = saved.getBundle(ASKED)?.let { asked -> asked.keySet().associateWith { asked.getLong(it) } }.orEmpty(),
    edits = unbundled(saved.getBundle(EDITS)) {
        Edit(
            getString(NAME).orEmpty(),
            getStringArrayList(CHANGES).orEmpty().mapNotNull(::changeOf).toMap(),
            if (containsKey(OWN)) getBoolean(OWN) else null,
        )
    },
    makes = unbundled(saved.getBundle(MAKES)) { Make(getString(NAME).orEmpty(), getString(KIND)?.takeIf { ItemKind(it) in Review.MADE_KINDS }) },
)

private fun <T> bundled(of: Map<String, T>, put: Bundle.(T) -> Unit): Bundle =
    Bundle().also { out -> for ((id, each) in of) out.putBundle(id, Bundle().apply { put(each) }) }

private fun <T : Any> unbundled(saved: Bundle?, read: Bundle.() -> T): Map<String, T> =
    saved?.keySet().orEmpty().mapNotNull { id -> saved?.getBundle(id)?.read()?.let { id to it } }.toMap()

private const val OPEN = "open"
private const val AGAIN = "again"
private const val ASKED = "asked"
private const val EDITS = "edits"
private const val MAKES = "makes"
private const val NAME = "name"
private const val OWN = "own"
private const val CHANGES = "changes"
private const val KIND = "kind"

private fun saved(value: CellValue): String = when (value) {
    CellValue.Empty -> "E"
    is CellValue.Text -> "T" + value.text
    is CellValue.When -> "W" + LocalDateTime.of(value.date, value.time)
    is CellValue.Flag -> "F" + value.on
    is CellValue.OfProgress -> "P" + value.progress.name
    is CellValue.OfPriority -> "R" + value.priority.name
}

/** The change a line of [CHANGES] holds; null when this build does not know its cell, or not take its value there. */
private fun changeOf(line: String): Pair<Cell, CellValue>? {
    val cell = Cell.entries.firstOrNull { it.name == line.substringBefore("=") } ?: return null
    val value = restored(line.substringAfter("=", "")) ?: return null
    return (cell to value).takeIf { value == CellValue.Empty || cell.takes(value) }
}

/** Whether [value] is of the kind this cell takes, which AcceptForm requires of a change. */
private fun Cell.takes(value: CellValue): Boolean = when (this) {
    Cell.STARTS_AT, Cell.DUE_AT, Cell.ENDS_AT -> value is CellValue.When
    Cell.ALL_DAY -> value is CellValue.Flag
    Cell.PROGRESS -> value is CellValue.OfProgress
    Cell.PRIORITY -> value is CellValue.OfPriority
    Cell.TITLE, Cell.BODY, Cell.CATEGORY, Cell.PLACE_TEXT, Cell.URL, Cell.DUE_TEXT, Cell.ELIGIBILITY_TEXT, Cell.DOCUMENTS_TEXT,
    Cell.SCOPE_TEXT, Cell.SUBMISSION,
    -> value is CellValue.Text
}

private fun restored(saved: String): CellValue? {
    val text = saved.drop(1)
    return when (saved.firstOrNull()) {
        'E' -> CellValue.Empty
        'T' -> CellValue.Text(text)
        'W' -> whenOf(text)
        'F' -> text.toBooleanStrictOrNull()?.let(CellValue::Flag)
        'P' -> Progress.entries.firstOrNull { it.name == text }?.let(CellValue::OfProgress)
        'R' -> Priority.entries.firstOrNull { it.name == text }?.let(CellValue::OfPriority)
        else -> null
    }
}

private fun whenOf(text: String): CellValue.When? = try {
    LocalDateTime.parse(text).let { CellValue.When(it.toLocalDate(), it.toLocalTime()) }
} catch (_: DateTimeParseException) {
    null
}
