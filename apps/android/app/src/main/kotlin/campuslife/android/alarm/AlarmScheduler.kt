package campuslife.android.alarm

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import campuslife.android.MainActivity
import campuslife.android.R
import campuslife.android.campus.Campus
import campuslife.android.data.UserData
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Sets the plan's alarms with AlarmManager (decision 9): exact ones when SCHEDULE_EXACT_ALARM is granted, otherwise
 * two for each moment, one within [APPROXIMATE_WINDOW] after it and one that also goes off in Doze, and a wake
 * [REPLAN_EVERY] to plan again while nothing else does. The two of a moment post one notification, and the first to go
 * off takes the other off. The alarms set are kept with their moments, so a plan in a later process takes off the ones
 * an earlier process set, except those whose moment has passed: such an alarm may not have gone off yet, and it goes
 * off once.
 */
class AlarmScheduler(
    private val context: Context,
    private val items: () -> List<UserData.ItemView>,
    private val settings: AlarmSettings,
    private val clock: Clock,
) {
    private val alarms: AlarmManager = context.getSystemService(AlarmManager::class.java)
    private val notifications: NotificationManager = context.getSystemService(NotificationManager::class.java)
    private val kept = context.getSharedPreferences(SET, Context.MODE_PRIVATE)

    /**
     * Replaces the alarms set by the last plan with those the Items shown ask for now. Of an Item no longer shown, no alarm and no
     * notification says anything any more.
     */
    @Synchronized
    fun replan() {
        val now = clock.instant()
        val shown = items()
        val ids = shown.mapTo(HashSet()) { it.id }
        val plan = AlarmPlanner.plan(shown, settings.classAlarms(), now)
        val keys = plan.map { it.key }.toSet()
        for (entry in kept.getStringSet(KEYS, emptySet()).orEmpty()) {
            val at = entry.substringBefore(AT_KEY, "").toLongOrNull()
            val key = entry.substringAfter(AT_KEY)
            if (key !in keys && (at == null || at > now.toEpochMilli() || AlarmPlanner.itemOf(key) !in ids)) {
                alarms.cancel(operation(Intent(ACTION_FIRE), key))
                alarms.cancel(operation(Intent(ACTION_FIRE), key, DOZE))
            }
        }
        for (posted in notifications.activeNotifications) posted.tag?.let { if (AlarmPlanner.itemOf(it) !in ids) notifications.cancel(it, posted.id) }
        for (alarm in plan) set(alarm)
        kept.edit().putStringSet(KEYS, plan.map { "${it.at.toEpochMilli()}$AT_KEY${it.key}" }.toSet()).apply()
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, (now + REPLAN_EVERY).toEpochMilli(), operation(Intent(ACTION_REPLAN), WAKE))
    }

    /** An alarm of the plan went off: its notification, then the next plan. */
    fun fired(intent: Intent) {
        if (intent.action == ACTION_FIRE) {
            if (items().any { it.id == intent.getStringExtra(EXTRA_ITEM_ID) }) notify(intent)
            intent.data?.let { alarms.cancel(operation(Intent(ACTION_FIRE), it.schemeSpecificPart, if (it.fragment == null) DOZE else null)) }
        }
        replan()
    }

    private fun set(alarm: Alarm) {
        val fire = Intent(ACTION_FIRE)
            .putExtra(EXTRA_KIND, alarm.kind.name)
            .putExtra(EXTRA_ITEM_ID, alarm.itemId)
            .putExtra(EXTRA_TITLE, alarm.title)
            .putExtra(EXTRA_DETAIL, alarm.detail)
        alarm.startsAt?.let { fire.putExtra(EXTRA_STARTS_AT, it.toEpochMilli()) }
        val operation = operation(fire, alarm.key)
        val inDoze = operation(Intent(fire), alarm.key, DOZE)
        val at = alarm.at.toEpochMilli()
        if (alarms.canScheduleExactAlarms()) {
            try {
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, operation)
                alarms.cancel(inDoze)
                return
            } catch (_: SecurityException) {
                // The permission went between the check and the call: the alarm is set approximate below.
            }
        }
        // setWindow keeps the moment within the window but waits out Doze; an inexact alarm goes off in Doze but may
        // come up to an hour late on Android 12 and later. Each covers what the other misses.
        alarms.setWindow(AlarmManager.RTC_WAKEUP, at, APPROXIMATE_WINDOW.toMillis(), operation)
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, inDoze)
    }

    /**
     * One PendingIntent per [key] and [fragment]: its data names the alarm, so setting the key again replaces the alarm;
     * the one that goes off in Doze has the fragment [DOZE].
     */
    private fun operation(intent: Intent, key: String, fragment: String? = null): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            0,
            intent.setClass(context, AlarmReceiver::class.java).setData(Uri.fromParts(SCHEME, key, fragment)),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private fun notify(intent: Intent) {
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val itemId = intent.getStringExtra(EXTRA_ITEM_ID) ?: return
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        val isClass = intent.getStringExtra(EXTRA_KIND) == AlarmKind.CLASS.name
        val channel = if (isClass) CHANNEL_CLASS else CHANNEL_REMINDER
        notifications.createNotificationChannel(
            NotificationChannel(
                channel,
                context.getString(if (isClass) R.string.alarm_channel_class else R.string.alarm_channel_reminder),
                NotificationManager.IMPORTANCE_HIGH,
            ),
        )
        val opens = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (isClass) {
            opens.setAction(ACTION_RECORD).putExtra(EXTRA_COURSE_ID, itemId)
        } else {
            opens.setAction(ACTION_SHOW_ITEM).putExtra(EXTRA_ITEM_ID, itemId)
        }
        val key = intent.data?.schemeSpecificPart ?: itemId
        val notification = Notification.Builder(context, channel)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle(if (isClass) context.getString(R.string.alarm_class_title, title) else title)
            .setContentText(if (isClass) classText(intent) else null)
            .setContentIntent(
                PendingIntent.getActivity(
                    context,
                    0,
                    opens.setData(Uri.fromParts(SCHEME, key, null)),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setCategory(if (isClass) Notification.CATEGORY_EVENT else Notification.CATEGORY_REMINDER)
            .build()
        notifications.notify(key, 0, notification)
    }

    /** "09:00 · 공학관 301": the start in the display zone (D11), and the room. */
    private fun classText(intent: Intent): String? {
        val start = intent.getLongExtra(EXTRA_STARTS_AT, -1).takeIf { it >= 0 }?.let {
            Instant.ofEpochMilli(it).atZone(ZoneId.of(Campus.DISPLAY_ZONE)).format(DateTimeFormatter.ofPattern("HH:mm"))
        }
        return listOfNotNull(start, intent.getStringExtra(EXTRA_DETAIL)).joinToString(" · ").ifEmpty { null }
    }

    companion object {
        const val ACTION_FIRE = "campuslife.android.alarm.FIRE"
        const val ACTION_REPLAN = "campuslife.android.alarm.REPLAN"

        /** What a pre-class notification opens: recording for the course in [EXTRA_COURSE_ID], to start with a tap (D19). */
        const val ACTION_RECORD = "campuslife.android.action.RECORD"
        const val EXTRA_COURSE_ID = "course_id"

        /** What a reminder's notification opens: the "할 일" tab on the Item in [EXTRA_ITEM_ID] (#117 decision 8). */
        const val ACTION_SHOW_ITEM = "campuslife.android.action.SHOW_ITEM"
        const val EXTRA_ITEM_ID = "item_id"
        const val CHANNEL_CLASS = "class"
        const val CHANNEL_REMINDER = "reminder"
        val REPLAN_EVERY: Duration = Duration.ofDays(1)

        /** The window of an approximate alarm: within it, a class alarm 10 minutes or more ahead goes off before the class. */
        val APPROXIMATE_WINDOW: Duration = Duration.ofMinutes(10)

        private const val SET = "alarms"
        private const val KEYS = "set"
        private const val AT_KEY = "|"
        private const val WAKE = "replan"
        private const val DOZE = "doze"
        private const val SCHEME = "campuslife-alarm"
        private const val EXTRA_KIND = "kind"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_DETAIL = "detail"
        private const val EXTRA_STARTS_AT = "starts_at"
    }
}
