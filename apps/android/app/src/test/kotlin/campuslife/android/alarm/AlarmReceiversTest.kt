package campuslife.android.alarm

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.CampusLifeApplication
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.Progress
import campuslife.wire.TaskFields
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/** The receivers' own bodies, called as Android calls them, over the app's graph. */
@RunWith(AndroidJUnit4::class)
class AlarmReceiversTest {
    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()
    private val alarmManager = app.getSystemService(AlarmManager::class.java)

    @Test
    fun `a boot plans the alarms again`() {
        assertEquals(0, shadowOf(alarmManager).scheduledAlarms.size)

        RescheduleReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))

        waitFor { shadowOf(alarmManager).scheduledAlarms.any { it.operation.let { op -> shadowOf(op).savedIntent.action } == AlarmScheduler.ACTION_REPLAN } }
    }

    @Test
    fun `an alarm going off posts its notification`() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val at = Instant.now().plus(Duration.ofHours(1)).truncatedTo(ChronoUnit.MILLIS)
        offMain { app.graph.items.create(ItemData(kind = ItemKind.TASK, title = "보고서", fields = TaskFields(Progress.PLANNED, reminders = listOf(at)).toJson())) }
        val fire = shadowOf(alarmManager).scheduledAlarms
            .map { shadowOf(it.operation).savedIntent }
            .single { it.action == AlarmScheduler.ACTION_FIRE }

        AlarmReceiver().onReceive(app, fire)

        val notifications = app.getSystemService(NotificationManager::class.java)
        waitFor { shadowOf(notifications).allNotifications.isNotEmpty() }
        assertEquals("보고서", shadowOf(notifications).allNotifications.single().extras.getCharSequence("android.title").toString())
    }

    /** Runs [block] on a thread of its own, as the app's writes and passes run: Room refuses the main thread. */
    private fun <T> offMain(block: () -> T): T {
        var result: Result<T>? = null
        thread { result = runCatching(block) }.join()
        return result!!.getOrThrow()
    }

    private fun waitFor(condition: () -> Boolean) {
        val until = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        while (!condition()) {
            assertTrue("timed out", System.nanoTime() < until)
            Thread.sleep(20)
        }
    }
}
