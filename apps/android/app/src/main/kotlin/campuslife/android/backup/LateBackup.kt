package campuslife.android.backup

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import campuslife.android.MainActivity
import campuslife.android.R

/** The one notification that there was no backup for long. It opens "데이터 백업", which says why. */
class LateBackup(private val context: Context) : LateNotice {
    private val notifications = context.getSystemService(NotificationManager::class.java)

    override fun tell(): Boolean {
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.backup_channel), NotificationManager.IMPORTANCE_DEFAULT))
        val opens = Intent(context, MainActivity::class.java)
            .setAction(MainActivity.ACTION_SHOW_BACKUP)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_settings)
            .setContentTitle(context.getString(R.string.backup_late_title))
            .setContentText(context.getString(R.string.backup_late_text))
            .setContentIntent(PendingIntent.getActivity(context, 0, opens, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
        notifications.notify(ID, notification)
        return true
    }

    override fun over() = notifications.cancel(ID)

    companion object {
        const val CHANNEL = "backup"
        const val ID = 312
    }
}
