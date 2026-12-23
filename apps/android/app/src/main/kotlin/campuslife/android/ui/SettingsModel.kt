package campuslife.android.ui

import android.util.Log
import campuslife.android.data.LocalCleanup
import campuslife.android.settings.LocalSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * What the settings screen shows: local copies (decision 8), large uploads (D7), whether the phone has a screen lock
 * (decision 12), and "clear downloaded material", which [clearCopies] does (#76 decision 5). The work runs in [scope],
 * off the main thread in the app.
 */
class SettingsModel(
    private val settings: LocalSettings,
    private val cleanup: LocalCleanup,
    private val clearCopies: () -> Unit,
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
        /** The copies fetched from the Hub to be opened were cleared. */
        val copiesCleared: Boolean = false,
    )

    private val current = MutableStateFlow(State())

    val state: StateFlow<State> = current.asStateFlow()

    fun load() {
        work {
            val waiting = cleanup.plan().notBackedUp.size
            current.update {
                it.copy(
                    retentionDays = settings.retentionDays,
                    largeBlobsOnMetered = settings.largeBlobsOnMetered,
                    deviceSecure = deviceSecure(),
                    waitingForBackup = waiting,
                )
            }
        }
    }

    fun setRetentionDays(days: Int) {
        settings.retentionDays = days
        current.update { it.copy(retentionDays = settings.retentionDays) }
    }

    fun setLargeBlobsOnMetered(on: Boolean) {
        settings.largeBlobsOnMetered = on
        current.update { it.copy(largeBlobsOnMetered = on) }
    }

    /** Shows what "free up space" would drop, and its warnings, before anything goes. */
    fun askToFree() {
        work {
            val plan = cleanup.plan()
            current.update { it.copy(freeing = plan, freed = null) }
        }
    }

    /** The user confirmed [plan], the one the dialog showed them; nothing goes unless they are being asked. */
    fun confirmFree(plan: LocalCleanup.Plan) {
        val plan = current.value.freeing ?: return
        current.update { it.copy(freeing = null) }
        work {
            val freed = cleanup.free(plan)
            val waiting = cleanup.plan().notBackedUp.size
            current.update { it.copy(freed = freed, waitingForBackup = waiting) }
        }
    }

    fun cancelFree() {
        current.update { it.copy(freeing = null) }
    }

    /** Drops every copy fetched from the Hub to be opened; the originals kept here stay. */
    fun clearDownloaded() {
        work {
            clearCopies()
            current.update { it.copy(copiesCleared = true) }
        }
    }

    /** Runs [step] in [scope]; a store that cannot be read now leaves the screen as it was, not the app dead. */
    private fun work(step: () -> Unit) {
        scope.launch {
            try {
                step()
            } catch (failure: Exception) {
                Log.w(TAG, "the settings screen could not read or clean the local copies", failure)
            }
        }
    }

    private companion object {
        const val TAG = "SettingsModel"
    }
}
