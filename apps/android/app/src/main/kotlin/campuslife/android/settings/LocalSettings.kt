package campuslife.android.settings

import android.content.SharedPreferences

/** This device's own settings of sync and local copies; none of them is synced. */
class LocalSettings(private val prefs: SharedPreferences) {
    /** Days a backed-up original stays here after its backup (decision 8). */
    var retentionDays: Int
        get() = 0
        set(@Suppress("UNUSED_PARAMETER") value) = Unit

    /** The user's leave for Blobs over 50 MB to go over a metered network (D7); off by default. */
    var largeBlobsOnMetered: Boolean
        get() = false
        set(@Suppress("UNUSED_PARAMETER") value) = Unit

    companion object {
        const val FILE = "sync"
        const val RETENTION_DAYS = "retention_days"
        const val LARGE_BLOBS_ON_METERED = "large_blobs_on_metered"
        const val DEFAULT_RETENTION_DAYS = 7
        const val MAX_RETENTION_DAYS = 365
    }
}
