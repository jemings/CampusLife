package campuslife.android.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.AppGraph
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalSettingsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val prefs = context.getSharedPreferences(AppGraph.SETTINGS, Context.MODE_PRIVATE)

    @Test
    fun `originals stay 7 days after their backup, and large files wait for an unmetered network, until the user says otherwise`() {
        val settings = LocalSettings(prefs)

        assertEquals(7, settings.retentionDays)
        assertEquals(false, settings.largeBlobsOnMetered)
    }

    @Test
    fun `what the user sets is kept, where the sync reads it`() {
        LocalSettings(prefs).apply {
            retentionDays = 30
            largeBlobsOnMetered = true
        }

        val again = LocalSettings(prefs)
        assertEquals(30, again.retentionDays)
        assertEquals(true, again.largeBlobsOnMetered)
        assertEquals(true, prefs.getBoolean(AppGraph.LARGE_BLOBS_ON_METERED, false))
    }

    @Test
    fun `a retention outside 1 to 365 days is kept at the nearer end, a 0 kept before too`() {
        val settings = LocalSettings(prefs)

        settings.retentionDays = 0
        assertEquals(1, settings.retentionDays)
        settings.retentionDays = 1000
        assertEquals(365, settings.retentionDays)
        prefs.edit().putInt(LocalSettings.RETENTION_DAYS, 0).commit()
        assertEquals(1, settings.retentionDays)
    }
}
