package campuslife.android

import android.content.Intent
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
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
    }
}
