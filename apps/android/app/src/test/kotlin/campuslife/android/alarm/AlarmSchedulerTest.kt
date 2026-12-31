package campuslife.android.alarm

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.MainActivity
import campuslife.android.data.UserData
import campuslife.wire.CourseFields
import campuslife.wire.ItemFields
import campuslife.wire.ItemKind
import campuslife.wire.LocalTimeRule
import campuslife.wire.Progress
import campuslife.wire.TaskFields
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import java.util.TimeZone
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowAlarmManager

@RunWith(AndroidJUnit4::class)
class AlarmSchedulerTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val alarmManager = context.getSystemService(AlarmManager::class.java)
    private val notifications = context.getSystemService(NotificationManager::class.java)

    /** Monday 2026-03-02 08:00 in Seoul. */
    private val now = Instant.parse("2026-03-01T23:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val prefs = context.getSharedPreferences("alarms-test", Context.MODE_PRIVATE)
    private var items = listOf<UserData.ItemView>()
    private lateinit var scheduler: AlarmScheduler

    private val course = view(ItemKind.COURSE, "자료구조", CourseFields(room = "공학관 301", scheduleSlots = listOf(SLOT)))
    private val task = view(ItemKind.TASK, "보고서", TaskFields(Progress.PLANNED, reminders = listOf(Instant.parse("2026-03-02T03:00:00Z"))))

    @Before
    fun open() {
        scheduler = AlarmScheduler(context, { items }, AlarmSettings(prefs), clock)
    }

    @Test
    fun `with exact alarms allowed each alarm is exact, and the wake that plans again is not`() {
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        items = listOf(course)

        scheduler.replan()

        assertEquals(
            listOf(
                Triple("2026-03-01T23:50:00Z", EXACT, true),
                Triple("2026-03-03T23:50:00Z", EXACT, true),
                Triple("2026-03-08T23:50:00Z", EXACT, true),
                Triple("2026-03-02T23:00:00Z", APPROXIMATE, true),
            ),
            scheduled(),
        )
        assertTrue(shadowOf(alarmManager).scheduledAlarms.all { it.type == AlarmManager.RTC_WAKEUP })
    }

    @Test
    fun `without the exact-alarm permission each moment has an alarm within 10 minutes and one that goes off in Doze`() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        items = listOf(course)

        scheduler.replan()

        assertEquals(
            listOf(
                Triple("2026-03-01T23:50:00Z", TEN_MINUTES, false),
                Triple("2026-03-01T23:50:00Z", APPROXIMATE, true),
                Triple("2026-03-03T23:50:00Z", TEN_MINUTES, false),
                Triple("2026-03-03T23:50:00Z", APPROXIMATE, true),
                Triple("2026-03-08T23:50:00Z", TEN_MINUTES, false),
                Triple("2026-03-08T23:50:00Z", APPROXIMATE, true),
                Triple("2026-03-02T23:00:00Z", APPROXIMATE, true),
            ),
            scheduled(),
        )
    }

    @Test
    fun `an approximate alarm whose moment passed but has not gone off is not taken off by the next plan`() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        items = listOf(task)
        scheduler.replan()

        // a pass ended five minutes after the moment, before the inexact alarm was delivered
        AlarmScheduler(context, { items }, AlarmSettings(prefs), Clock.fixed(Instant.parse("2026-03-02T03:05:00Z"), ZoneOffset.UTC)).replan()

        assertEquals(
            listOf(Triple("2026-03-02T03:00:00Z", TEN_MINUTES, false), Triple("2026-03-02T03:00:00Z", APPROXIMATE, true)),
            scheduled().filter { it.first == "2026-03-02T03:00:00Z" },
        )
    }

    @Test
    fun `a plan takes off the alarms of the one before it, also one a previous process set`() {
        items = listOf(course, task)
        scheduler.replan()
        items = listOf(task)

        AlarmScheduler(context, { items }, AlarmSettings(prefs), clock).replan()

        assertEquals(listOf("2026-03-02T03:00:00Z", "2026-03-02T03:00:00Z", "2026-03-02T23:00:00Z"), scheduled().map { it.first })
    }

    @Test
    fun `the alarm that goes off in Doze first takes off the one within the window`() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        items = listOf(task)
        scheduler.replan()
        val (window, doze) = firing()
        val after = AlarmScheduler(context, { items }, AlarmSettings(prefs), Clock.fixed(Instant.parse("2026-03-02T03:01:00Z"), ZoneOffset.UTC))

        after.fired(doze)

        assertTrue(firing().none { it.filterEquals(window) })
        assertTrue(shadowOf(notifications).allNotifications.single().flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
    }

    @Test
    fun `a plan takes off both alarms of an approximate moment, and an exact plan leaves neither`() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        items = listOf(task)
        scheduler.replan()
        assertEquals(2, firing().size)

        items = emptyList()
        AlarmScheduler(context, { items }, AlarmSettings(prefs), clock).replan()
        assertEquals(emptyList<Intent>(), firing())

        items = listOf(task)
        scheduler.replan()
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        scheduler.replan()
        assertEquals(listOf(Triple("2026-03-02T03:00:00Z", EXACT, true)), scheduled().dropLast(1))
    }

    @Test
    fun `the two alarms of an approximate moment post one notification, and the first to go off takes the other off`() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        items = listOf(task)
        scheduler.replan()
        val fires = firing()
        assertEquals(2, fires.size)
        val after = AlarmScheduler(context, { items }, AlarmSettings(prefs), Clock.fixed(Instant.parse("2026-03-02T03:01:00Z"), ZoneOffset.UTC))

        after.fired(fires[0])
        assertTrue(firing().none { it.filterEquals(fires[1]) })
        after.fired(fires[1])

        assertEquals(listOf("보고서"), shadowOf(notifications).allNotifications.map { it.extras.getCharSequence(Notification.EXTRA_TITLE).toString() })
    }

    @Test
    fun `the pre-class setting is kept on the device and the next plan follows it`() {
        val settings = AlarmSettings(prefs)
        assertEquals(ClassAlarms(enabled = true, leadMinutes = 10), settings.classAlarms())
        items = listOf(course)

        settings.setClassAlarms(ClassAlarms(leadMinutes = 30))
        scheduler.replan()
        assertEquals("2026-03-01T23:30:00Z", scheduled().first().first)

        AlarmSettings(prefs).setClassAlarms(ClassAlarms(enabled = false))
        scheduler.replan()
        assertEquals(listOf("2026-03-02T23:00:00Z"), scheduled().map { it.first })
    }

    @Test
    fun `a class alarm posts a notification that opens recording for its course, its start in the display zone`() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        items = listOf(course)
        scheduler.replan()
        val deviceZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))

        try {
            scheduler.fired(intentOf(scheduled = 0))
        } finally {
            TimeZone.setDefault(deviceZone)
        }

        val posted = shadowOf(notifications).allNotifications.single()
        assertEquals(AlarmScheduler.CHANNEL_CLASS, posted.channelId)
        assertEquals("09:00 · 공학관 301", posted.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertTrue(posted.extras.getCharSequence(Notification.EXTRA_TITLE).toString().contains("자료구조"))
        val opens = shadowOf(posted.contentIntent).savedIntent
        assertEquals(AlarmScheduler.ACTION_RECORD, opens.action)
        assertEquals(course.id, opens.getStringExtra(AlarmScheduler.EXTRA_COURSE_ID))
        assertEquals(null, MainActivity.itemFor(opens))
        assertEquals(ComponentName(context, MainActivity::class.java), opens.component)
    }

    @Test
    fun `a reminder posts its item's title on the reminder channel`() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        items = listOf(task)
        scheduler.replan()

        scheduler.fired(intentOf(scheduled = 0))

        val posted = shadowOf(notifications).allNotifications.single()
        assertEquals(AlarmScheduler.CHANNEL_REMINDER, posted.channelId)
        assertEquals("보고서", posted.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
    }

    /** #117 decision 8: the notification names its Item, and MainActivity reads the tab and the id from it. */
    @Test
    fun `a reminder's notification opens the 할 일 tab on its item`() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        items = listOf(task)
        scheduler.replan()

        scheduler.fired(intentOf(scheduled = 0))

        val opens = shadowOf(shadowOf(notifications).allNotifications.single().contentIntent).savedIntent
        assertEquals(AlarmScheduler.ACTION_SHOW_ITEM, opens.action)
        assertEquals(task.id, opens.getStringExtra(AlarmScheduler.EXTRA_ITEM_ID))
        assertEquals(ComponentName(context, MainActivity::class.java), opens.component)
        assertEquals(MainActivity.Destination.AGENDA to task.id, MainActivity.tabFor(opens) to MainActivity.itemFor(opens))
    }

    @Test
    fun `without leave to post notifications an alarm posts nothing and still plans again`() {
        shadowOf(context).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        items = listOf(task)
        scheduler.replan()
        val fired = intentOf(scheduled = 0)
        items = emptyList()

        scheduler.fired(fired)

        assertEquals(emptyList<Notification>(), shadowOf(notifications).allNotifications)
        assertEquals(listOf("2026-03-02T23:00:00Z"), scheduled().map { it.first })
    }

    /** What a notification or an alarm says of an Item goes with it, and its alarm may be on its way as it does (D53). */
    @Test
    fun `an Item that is gone is told of no more, not by an alarm whose moment has passed either`() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        val other = view(ItemKind.TASK, "남은 일", TaskFields(Progress.PLANNED, reminders = listOf(Instant.parse("2026-03-02T03:00:00Z"))))
        items = listOf(task, other)
        scheduler.replan()
        val fires = firing()
        val after = AlarmScheduler(context, { items }, AlarmSettings(prefs), Clock.fixed(Instant.parse("2026-03-02T03:01:00Z"), ZoneOffset.UTC))
        fires.forEach(after::fired)
        assertEquals(setOf("보고서", "남은 일"), posted())

        items = listOf(other)
        after.replan()

        assertEquals(setOf("남은 일"), posted())
        fires.forEach(after::fired)
        assertEquals(setOf("남은 일"), posted())
    }

    @Test
    fun `an alarm of an Item that is gone is taken off though its moment has passed`() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        items = listOf(task)
        scheduler.replan()
        items = emptyList()

        AlarmScheduler(context, { items }, AlarmSettings(prefs), Clock.fixed(Instant.parse("2026-03-02T03:01:00Z"), ZoneOffset.UTC)).replan()

        assertEquals(emptyList<Intent>(), firing())
    }

    private fun posted(): Set<String> = notifications.activeNotifications.map { it.notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString() }.toSet()

    @Test
    fun `the wake plans again and posts nothing`() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        scheduler.replan()
        val wake = intentOf(scheduled = 0)
        items = listOf(task)

        scheduler.fired(wake)

        assertEquals(emptyList<Notification>(), shadowOf(notifications).allNotifications)
        assertEquals(listOf("2026-03-02T03:00:00Z", "2026-03-02T03:00:00Z", "2026-03-02T23:00:00Z"), scheduled().map { it.first })
    }

    @Test
    fun `the app plans again after a boot, a clock or zone change, an update and a change of the exact-alarm permission`() {
        val actions = listOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED,
        )

        for (action in actions) {
            val receivers = context.packageManager.queryBroadcastReceivers(Intent(action).setPackage(context.packageName), 0)
            assertEquals(action, listOf(RescheduleReceiver::class.java.name), receivers.map { it.activityInfo.name })
        }
        val asked = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty()
        for (permission in listOf(Manifest.permission.SCHEDULE_EXACT_ALARM, Manifest.permission.RECEIVE_BOOT_COMPLETED, Manifest.permission.POST_NOTIFICATIONS)) {
            assertTrue(permission, permission in asked)
        }
        val alarmReceiver = context.packageManager.getReceiverInfo(ComponentName(context, AlarmReceiver::class.java), 0)
        assertEquals(false, alarmReceiver.exported)
    }

    /** (trigger, window, allowed while idle) of each alarm set, soonest first; the wake last. */
    private fun scheduled(): List<Triple<String, Long, Boolean>> =
        shadowOf(alarmManager).scheduledAlarms
            .sortedWith(soonest)
            .map { Triple(Instant.ofEpochMilli(it.triggerAtMs).toString(), it.windowLengthMs, it.isAllowWhileIdle) }

    /** The broadcast the [scheduled]th alarm, soonest first and the wake last, sends when it goes off. */
    private fun intentOf(scheduled: Int): Intent =
        shadowOf(alarmManager).scheduledAlarms
            .sortedWith(soonest)[scheduled]
            .let { shadowOf(it.operation).savedIntent }

    /** The broadcasts of the alarms set for the plan's moments, soonest first, the one within a window before the other. */
    private fun firing(): List<Intent> =
        shadowOf(alarmManager).scheduledAlarms.sortedWith(soonest)
            .map { shadowOf(it.operation).savedIntent }
            .filter { it.action == AlarmScheduler.ACTION_FIRE }

    /** The plan's alarms by their moment, the one within a window before the one allowed while idle; the wake last. */
    private val soonest = compareBy<ShadowAlarmManager.ScheduledAlarm>(
        { if (shadowOf(it.operation).savedIntent.action == AlarmScheduler.ACTION_REPLAN) 1 else 0 },
        { it.triggerAtMs },
        { it.isAllowWhileIdle },
    )

    private fun view(kind: ItemKind, title: String, fields: ItemFields): UserData.ItemView {
        val id = UUID.randomUUID().toString()
        val row = JsonObject(
            mapOf(
                "id" to JsonPrimitive(id),
                "kind" to JsonPrimitive(kind.value),
                "title" to JsonPrimitive(title),
                "fields" to fields.toJson(),
            ),
        )
        return UserData.ItemView(id, kind, row)
    }

    private companion object {
        val EXACT = ShadowAlarmManager.WINDOW_EXACT
        val APPROXIMATE = ShadowAlarmManager.WINDOW_HEURISTIC
        const val TEN_MINUTES = 600_000L

        val SLOT = LocalTimeRule(
            weekdays = listOf(1, 3),
            start = LocalTime.of(9, 0),
            end = LocalTime.of(10, 15),
            tz = "Asia/Seoul",
            fromDate = LocalDate.of(2026, 3, 2),
            untilDate = LocalDate.of(2026, 6, 19),
        )
    }
}
