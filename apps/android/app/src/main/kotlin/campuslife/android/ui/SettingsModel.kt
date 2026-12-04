package campuslife.android.ui

import campuslife.android.data.LocalCleanup
import campuslife.android.settings.LocalSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What the settings screen shows: local copies, large uploads, and whether the phone has a screen lock (decision 12). */
class SettingsModel(
    private val settings: LocalSettings,
    private val cleanup: LocalCleanup,
    private val deviceSecure: () -> Boolean,
    private val scope: CoroutineScope,
) {
    data class State(
        val retentionDays: Int = LocalSettings.DEFAULT_RETENTION_DAYS,
        val largeBlobsOnMetered: Boolean = false,
        /** False when the phone has no screen lock, so its storage is not encrypted under the user's credential. */
        val deviceSecure: Boolean = true,
        /** What "free up space" would drop, while the user is asked; null otherwise. */
        val freeing: LocalCleanup.Plan? = null,
        /** How many copies the last "free up space" dropped. */
        val freed: Int? = null,
        /** Copies committed but in no Hub backup yet, which are never dropped by themselves. */
        val waitingForBackup: Int = 0,
    )

    private val current = MutableStateFlow(State())

    val state: StateFlow<State> = current.asStateFlow()

    fun load() = Unit

    fun setRetentionDays(days: Int) = Unit

    fun setLargeBlobsOnMetered(on: Boolean) = Unit

    /** Shows what "free up space" would drop, and its warnings, before anything goes. */
    fun askToFree() = Unit

    fun confirmFree() = Unit

    fun cancelFree() = Unit
}
