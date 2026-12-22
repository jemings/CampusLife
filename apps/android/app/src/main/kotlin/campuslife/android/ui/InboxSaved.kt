package campuslife.android.ui

import android.os.Bundle
import campuslife.android.ui.InboxModel.Begun
import campuslife.android.ui.InboxModel.Edit
import campuslife.android.ui.InboxModel.Make
import campuslife.wire.Cell
import campuslife.wire.CellValue
import campuslife.wire.Priority
import campuslife.wire.Progress
import java.time.LocalDateTime

/** What the user typed and chose on the Inbox, for a process the system kills to leave behind ([InboxModel.restore]). */
internal fun Begun.toBundle(): Bundle = Bundle().also { out ->
    out.putString(OPEN, open)
    out.putStringArrayList(AGAIN, ArrayList(again))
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

internal fun begunOf(saved: Bundle): Begun = Begun(
    open = saved.getString(OPEN),
    again = saved.getStringArrayList(AGAIN).orEmpty().toSet(),
    edits = unbundled(saved.getBundle(EDITS)) {
        Edit(
            getString(NAME).orEmpty(),
            getStringArrayList(CHANGES).orEmpty().associate { line ->
                val (cell, value) = line.split("=", limit = 2)
                Cell.valueOf(cell) to restored(value)
            },
            if (containsKey(OWN)) getBoolean(OWN) else null,
        )
    },
    makes = unbundled(saved.getBundle(MAKES)) { Make(getString(NAME).orEmpty(), getString(KIND)) },
)

private fun <T> bundled(of: Map<String, T>, put: Bundle.(T) -> Unit): Bundle =
    Bundle().also { out -> for ((id, each) in of) out.putBundle(id, Bundle().apply { put(each) }) }

private fun <T> unbundled(saved: Bundle?, read: Bundle.() -> T): Map<String, T> =
    saved?.keySet().orEmpty().associateWith { id -> saved!!.getBundle(id)!!.read() }

private const val OPEN = "open"
private const val AGAIN = "again"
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

private fun restored(saved: String): CellValue {
    val text = saved.substring(1)
    return when (saved[0]) {
        'E' -> CellValue.Empty
        'T' -> CellValue.Text(text)
        'W' -> LocalDateTime.parse(text).let { CellValue.When(it.toLocalDate(), it.toLocalTime()) }
        'F' -> CellValue.Flag(text.toBooleanStrict())
        'P' -> CellValue.OfProgress(Progress.valueOf(text))
        'R' -> CellValue.OfPriority(Priority.valueOf(text))
        else -> error("not a saved cell value: $saved")
    }
}
