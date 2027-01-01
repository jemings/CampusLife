package campuslife.android.backup

import android.Manifest
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.CampusLifeApplication
import campuslife.android.MainActivity
import campuslife.android.awaitUpkeep
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/** The one notification of the backup (#312). */
@RunWith(AndroidJUnit4::class)
class LateBackupTest {
    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()
    private val notifications = app.getSystemService(NotificationManager::class.java)
    private val late = LateBackup(app)

    @Test
    fun `it is shown once until there is a backup, opens why, and a plan of the alarms leaves it`() {
        awaitUpkeep()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(late.tell())
        assertTrue(late.tell())

        thread { app.graph.alarms.replan() }.join()

        val shown = notifications.activeNotifications.single()
        assertEquals("backup", shown.notification.channelId)
        assertEquals("7일 넘게 백업하지 못했습니다", shown.notification.extras.getString("android.title"))
        assertEquals(MainActivity.ACTION_SHOW_BACKUP, shadowOf(shown.notification.contentIntent).savedIntent.action)
        late.over()
        assertEquals(0, notifications.activeNotifications.size)
    }

    @Test
    fun `where the user lets the app show nothing it says that it could not`() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertFalse(late.tell())
        assertNull(notifications.getNotificationChannel(LateBackup.CHANNEL))
    }
}
