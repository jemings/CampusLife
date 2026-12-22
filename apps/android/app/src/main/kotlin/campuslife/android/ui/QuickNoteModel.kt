package campuslife.android.ui

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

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
        /** A note with no words is refused, as a share with none is. */
        val savable: Boolean get() = !saving && text.isNotBlank()
    }

    private val current = MutableStateFlow(State())

    val state: StateFlow<State> = current.asStateFlow()

    fun open() = Unit

    fun close() = Unit

    fun type(text: String) = Unit

    fun save() = Unit
}
