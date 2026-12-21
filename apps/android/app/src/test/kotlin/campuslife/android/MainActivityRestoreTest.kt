package campuslife.android

import android.content.Intent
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
