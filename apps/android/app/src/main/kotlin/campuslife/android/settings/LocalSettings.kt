package campuslife.android.settings

import android.content.SharedPreferences

/** This device's own settings of sync and local copies; none of them is synced. */
class LocalSettings(private val prefs: SharedPreferences) {
    /**
     * Days a backed-up original stays here after its backup (decision 8); 1 to 365, 7 until the user sets it. Less than
     * a day is never taken, a 0 kept by an earlier build included (#3 PR8 review).
     */
    var retentionDays: Int
        get() = prefs.getInt(RETENTION_DAYS, DEFAULT_RETENTION_DAYS).coerceIn(MIN_RETENTION_DAYS, MAX_RETENTION_DAYS)
        set(value) {
            prefs.edit().putInt(RETENTION_DAYS, value.coerceIn(MIN_RETENTION_DAYS, MAX_RETENTION_DAYS)).apply()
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
        const val MIN_RETENTION_DAYS = 1
        const val MAX_RETENTION_DAYS = 365
    }
}
