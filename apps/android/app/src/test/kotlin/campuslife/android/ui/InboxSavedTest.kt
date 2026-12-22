package campuslife.android.ui

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.ui.InboxModel.Begun
import campuslife.android.ui.InboxModel.Edit
import campuslife.android.ui.InboxModel.Make
import campuslife.wire.Cell
import campuslife.wire.CellValue
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** What another build saved, read as the app starts: the build is updated while the process is gone. */
@RunWith(AndroidJUnit4::class)
class InboxSavedTest {
    @Test
    fun `a cell, a value and a kind this build does not know are left out, and the rest is there`() {
        val saved = Begun(
            open = FIRST,
            edits = mapOf(FIRST to Edit("세미나", TITLE), SECOND to Edit("장학금", TITLE)),
            makes = mapOf(FIRST to Make("3주차 판서", "note")),
        ).toBundle()
        saved.of("edits", FIRST).putStringArrayList(
            "changes",
            arrayListOf("TITLE=T고친 제목", "MOOD=Tgood", "PROGRESS=PHALF_DONE", "PRIORITY=Tnot a priority", "BODY=Z?", "URL=", "STARTS_AT=Wnoon", "no value"),
        )
        saved.of("makes", FIRST).putString("kind", "hologram")

        assertEquals(
            Begun(
                open = FIRST,
                edits = mapOf(FIRST to Edit("세미나", TITLE), SECOND to Edit("장학금", TITLE)),
                makes = mapOf(FIRST to Make("3주차 판서")),
            ),
            begunOf(saved),
        )
    }

    private fun Bundle.of(part: String, id: String): Bundle = getBundle(part)!!.getBundle(id)!!

    private companion object {
        val FIRST = HubRows.id(1)
        val SECOND = HubRows.id(2)
        val TITLE = mapOf(Cell.TITLE to CellValue.Text("고친 제목"))
    }
}
