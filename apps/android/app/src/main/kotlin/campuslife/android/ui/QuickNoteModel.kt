package campuslife.android.ui

import android.util.Log
import campuslife.android.data.isTooLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * "빠른 기록" (#15 decision 6): the text being typed, which [keep] makes a Capture of its note alone. The text is the
 * app's, not the screen's: it stays as the window folds, and as the form closes, until it is kept.
 */
class QuickNoteModel(private val keep: (String) -> Unit, private val scope: CoroutineScope) {
    data class State(
        val open: Boolean = false,
        val text: String = "",
        val saving: Boolean = false,
        /** How the last save ended: true kept, false failed, its [text] still here; null nothing to say. */
        val kept: Boolean? = null,
    ) {
        /** Longer than a note may be: it stays as it was typed, to be made shorter. */
        val tooLong: Boolean get() = isTooLong(text)

        /** A note with no words is refused, as a share with none is. */
        val savable: Boolean get() = !saving && text.isNotBlank() && !tooLong
    }

    private val current = MutableStateFlow(State())

    val state: StateFlow<State> = current.asStateFlow()

    fun open() = current.update { it.copy(open = true, kept = null) }

    /** The form closes; what was typed waits for it to open again. */
    fun close() = current.update { it.copy(open = false) }

    /** While the text is stored it takes no typing. */
    fun type(text: String) = current.update { if (it.saving) it else it.copy(text = text) }

    /** Keeps the text as typed, once however often it is asked. */
    fun save() {
        val asked = current.value
        if (!asked.savable || !current.compareAndSet(asked, asked.copy(saving = true, kept = null))) return
        scope.launch {
            val kept = try {
                keep(asked.text)
                true
            } catch (failure: Exception) {
                Log.w(TAG, "a quick note was not kept", failure)
                false
            }
            current.update { if (kept) State(kept = true) else it.copy(saving = false, kept = false) }
        }
    }

    private companion object {
        const val TAG = "QuickNoteModel"
    }
}
