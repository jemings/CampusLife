package campuslife.android

import android.content.Intent
import android.os.Bundle
import android.os.Parcel
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.ui.InboxModel
import campuslife.wire.Cell
import campuslife.wire.CellValue
import campuslife.wire.Priority
import campuslife.wire.Progress
import java.time.LocalDate
import java.time.LocalTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric

/** The activity made again, as a turned screen or a process the system killed: no compose rule, as ShareActivityTest. */
@RunWith(AndroidJUnit4::class)
class MainActivityRestoreTest {
    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()

    /** The tab is saved by name (#117 경계): a tab added to the row moves no screen a restore shows. */
    @Test
    fun `the tab shown is kept by its name when the screen is made again`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup()
        try {
            controller.get().openItem(ITEM)
            assertEquals(MainActivity.Destination.AGENDA, controller.get().shown)

            controller.recreate()

            assertEquals(MainActivity.Destination.AGENDA, controller.get().shown)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    /** A process the system killed keeps only the saved state: the tab by its name and the Item open by its id. */
    @Test
    fun `the tab by its name and the Item open by its id come back after the process is gone`() {
        val first = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup()
        val saved = Bundle()
        try {
            first.get().openItem(ITEM)
            first.pause().stop()
            first.saveInstanceState(saved)
        } finally {
            first.destroy()
        }
        assertEquals("AGENDA", saved.getString("destination"))
        assertEquals(ITEM, saved.getString("open_item"))
        // The new process's model has no Item open.
        app.graph.agenda.close()

        val again = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup(saved)
        try {
            assertEquals(MainActivity.Destination.AGENDA, again.get().shown)
            assertEquals(ITEM, app.graph.agenda.openItem.value)
        } finally {
            again.pause().stop().destroy()
        }
    }

    /** What was typed on the Inbox is the model's too, and goes with the process unless the activity saves it. */
    @Test
    fun `what was being typed on the Inbox comes back after the process is gone, and not over what a live one holds`() {
        val inbox = app.graph.inbox
        val first = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup()
        val saved = Bundle()
        inbox.edit(OTHER, "장학금")
        inbox.change { it.copy(changes = mapOf(Cell.DUE_TEXT to CellValue.Text("3월 말"))) }
        inbox.edit(ITEM, "세미나")
        val typed = mapOf(
            Cell.TITLE to CellValue.Text("고친 제목"),
            Cell.ALL_DAY to CellValue.Flag(false),
            Cell.STARTS_AT to CellValue.When(LocalDate.of(2026, 3, 9), LocalTime.of(10, 0)),
            Cell.BODY to CellValue.Empty,
            Cell.PROGRESS to CellValue.OfProgress(Progress.IN_PROGRESS),
            Cell.PRIORITY to CellValue.OfPriority(Priority.HIGH),
        )
        inbox.change { it.copy(changes = typed, ownCategory = true) }
        inbox.type(OTHER, InboxModel.Make("3주차 판서", "note"))
        inbox.decideAgain(OTHER)
        val before = inbox.begun.value
        try {
            first.pause().stop()
            first.saveInstanceState(saved)
        } finally {
            first.destroy()
        }
        // As the system keeps it, by its bytes.
        val parcel = Parcel.obtain()
        saved.writeToParcel(parcel, 0)
        parcel.setDataPosition(0)
        val kept = Bundle.CREATOR.createFromParcel(parcel)

        // The new process's model holds nothing.
        for (id in listOf(ITEM, OTHER)) inbox.forget(id)
        assertEquals(InboxModel.Begun(), inbox.begun.value)
        val again = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup(kept)
        assertEquals(before, inbox.begun.value)
        again.pause().stop().destroy()

        inbox.close()
        val live = inbox.begun.value
        Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup(kept).pause().stop().destroy()
        assertEquals(live, inbox.begun.value)
        for (id in listOf(ITEM, OTHER)) inbox.forget(id)
    }

    @Test
    fun `a saved name reads back as its tab, and a name this build lacks reads as none`() {
        assertEquals(MainActivity.Destination.AGENDA, MainActivity.destinationNamed("AGENDA"))
        assertEquals(MainActivity.Destination.LINK, MainActivity.destinationNamed("LINK"))
        // An index, as the build before #117 saved, is no name.
        assertNull(MainActivity.destinationNamed("5"))
        assertNull(MainActivity.destinationNamed("agenda"))
    }

    private companion object {
        const val ITEM = "00000004-0000-4000-8000-000000000004"
        const val OTHER = "00000005-0000-4000-8000-000000000005"
    }
}
