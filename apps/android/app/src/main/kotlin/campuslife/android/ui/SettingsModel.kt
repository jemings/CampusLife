package campuslife.android.ui

import android.util.Log
import campuslife.android.data.StoreFolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * What the settings screen, and home while it is news, say of how safe the user's data is: whether the phone has a screen
 * lock (decision 12), the damaged databases that were moved aside, as [damaged] gives them once the database is open, and how
 * many originals no row names, as [unnamed] counts them. [markRead] keeps that the user read of them. The work runs in [scope], off the main thread in the app.
 */
class SettingsModel(
    private val deviceSecure: () -> Boolean,
    private val damaged: () -> List<StoreFolder.Damaged>,
    private val markRead: () -> Unit,
    private val unnamed: () -> Int,
    private val scope: CoroutineScope,
    private val replaced: () -> List<StoreFolder.Replaced> = { emptyList() },
) {
    data class State(
        /** False when the phone has no screen lock, so its storage is not encrypted under the user's credential. */
        val deviceSecure: Boolean = true,
        /** The latest first. */
        val damaged: List<StoreFolder.Damaged> = emptyList(),
        /** How many originals here no row names: they stay. */
        val unnamed: Int = 0,
        /** Whether there are databases that another took the place of (D60). */
        val isReplacedKept: Boolean = false,
    ) {
        /** Whether what is deleted for good stays in a database that was damaged and moved aside. */
        val isDamagedKept: Boolean get() = damaged.any { it.left }

        /** The databases moved aside that the user was not told of yet. */
        val news: List<StoreFolder.Damaged> get() = damaged.filterNot { it.read }
    }

    private val current = MutableStateFlow(State())

    val state: StateFlow<State> = current.asStateFlow()

    fun load() {
        work { deviceSecure().let { secure -> current.update { it.copy(deviceSecure = secure) } } }
        work(::readDamaged)
        work { replaced().isNotEmpty().let { kept -> current.update { it.copy(isReplacedKept = kept) } } }
        work { unnamed().let { count -> current.update { it.copy(unnamed = count) } } }
    }

    /** The user read that a database was moved aside. */
    fun dismissDamaged() = work {
        markRead()
        readDamaged()
    }

    private fun readDamaged() {
        val found = damaged()
        current.update { it.copy(damaged = found) }
    }

    /** Runs [step] in [scope]; what cannot be read now leaves the screen as it was, not the app dead. */
    private fun work(step: () -> Unit) {
        scope.launch {
            try {
                step()
            } catch (failure: Exception) {
                Log.w(TAG, "the settings screen could not read how the data stands", failure)
            }
        }
    }

    private companion object {
        const val TAG = "SettingsModel"
    }
}
