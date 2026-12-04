package campuslife.android.settings

import android.content.SharedPreferences

/** This device's own settings of sync and local copies; none of them is synced. */
class LocalSettings(private val prefs: SharedPreferences) {
    /** Days a backed-up original stays here after its backup (decision 8); 0 to 365, 7 until the user sets it. */
    var retentionDays: Int
        get() = prefs.getInt(RETENTION_DAYS, DEFAULT_RETENTION_DAYS).coerceIn(0, MAX_RETENTION_DAYS)
        set(value) {
            prefs.edit().putInt(RETENTION_DAYS, value.coerceIn(0, MAX_RETENTION_DAYS)).apply()
        }

    /** The user's leave for Blobs over 50 MB to go over a metered network (D7); off by default. */
    var largeBlobsOnMetered: Boolean
        get() = prefs.getBoolean(LARGE_BLOBS_ON_METERED, false)
        set(value) {
            prefs.edit().putBoolean(LARGE_BLOBS_ON_METERED, value).apply()
        }

    companion object {
        const val FILE = "sync"
        const val RETENTION_DAYS = "retention_days"
        const val LARGE_BLOBS_ON_METERED = "large_blobs_on_metered"
        const val DEFAULT_RETENTION_DAYS = 7
        const val MAX_RETENTION_DAYS = 365
    }
}
