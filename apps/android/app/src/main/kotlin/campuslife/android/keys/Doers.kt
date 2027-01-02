package campuslife.android.keys

import android.view.KeyEvent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * What does each act in the window now, and so what a key comes to (#310 decisions 1 and 2): what is on the screen says so as
 * long as it is there ([Does]), and knows no key. Of two that do one act the later is asked, and [doubled] names the act.
 */
class Doers(val shortcuts: Shortcuts) {
    private val doing: Map<Act, MutableList<() -> Unit>> = Act.entries.associateWith { mutableListOf() }

    /** The text field that has the keyboard. */
    private var typedIn by mutableStateOf<Any?>(null)

    /** A text field has the keyboard, and so what writes in it is its own. */
    val typing: Boolean get() = typedIn != null

    /** The acts more than one thing on the screen does: whose the key is would be by chance. */
    val doubled: Set<Act> get() = doing.filterValues { it.size > 1 }.keys

    /** Those of a dialog over this window, with the same keys. */
    fun ofDialog() = Doers(shortcuts)

    /** Whether [event] was taken: by an act, or by what the [window] itself makes of a key. Every key of the window comes here. */
    fun hears(event: KeyEvent, window: (KeyEvent) -> Boolean): Boolean = takeAhead(event) || window(event) || takeLeft(event)

    /** The same of a window that is Compose's own, on what holds all that is in it. */
    val hearing: Modifier = Modifier.onPreviewKeyEvent { takeAhead(it.nativeKeyEvent) }.onKeyEvent { takeLeft(it.nativeKeyEvent) }

    /** What Compose would move the focus or scroll with. */
    private fun takeAhead(event: KeyEvent): Boolean = take(event) { it.movesFocus }

    private fun takeLeft(event: KeyEvent): Boolean = take(event) { !it.movesFocus }

    private fun take(event: KeyEvent, mine: (KeyChord) -> Boolean): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        val chord = chordOf(event)?.takeIf(mine) ?: return false
        val act = shortcuts.table.value.actOf(chord, typing) ?: return false
        val does = doing.getValue(act).lastOrNull() ?: return false
        if (event.repeatCount == 0 || act.repeats) does()
        return true
    }

    internal fun begin(act: Act, does: () -> Unit) {
        doing.getValue(act) += does
    }

    internal fun end(act: Act, does: () -> Unit) {
        doing.getValue(act) -= does
    }

    internal fun typesIn(field: Any) {
        typedIn = field
    }

    internal fun leaves(field: Any) {
        if (typedIn === field) typedIn = null
    }
}

private val KeyChord.movesFocus: Boolean
    get() = code == KeyEvent.KEYCODE_PAGE_UP || code == KeyEvent.KEYCODE_PAGE_DOWN || code == KeyEvent.KEYCODE_ESCAPE

/** Those of the window; where there are none, as in a preview, nothing asks these. */
val LocalDoers = staticCompositionLocalOf { Doers(Shortcuts(MutableStateFlow(emptyMap()))) }

/** While this is on the screen and [enabled], [act] is [does]. */
@Composable
fun Does(act: Act, enabled: Boolean = true, does: () -> Unit) {
    val doers = LocalDoers.current
    val now by rememberUpdatedState(does)
    if (enabled) {
        DisposableEffect(doers, act) {
            val mine = { now() }
            doers.begin(act, mine)
            onDispose { doers.end(act, mine) }
        }
    }
}
