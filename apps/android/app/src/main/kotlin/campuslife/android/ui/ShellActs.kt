package campuslife.android.ui

import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.platform.LocalInputModeManager
import campuslife.android.MainActivity.Destination
import campuslife.android.keys.Act
import campuslife.android.keys.Doers
import campuslife.android.keys.Does
import campuslife.android.keys.LocalDoers

/** All that the window shows, dialogs too, where [doers] says what a key comes to. */
@Composable
internal fun AppWindow(doers: Doers, content: @Composable () -> Unit) =
    CompositionLocalProvider(LocalDoers provides doers) { MaterialTheme(content = content) }

private val PLACES = mapOf(
    Act.GO_HOME to Destination.HOME,
    Act.GO_RECORD to Destination.RECORD,
    Act.GO_CAPTURE to Destination.CAPTURE,
    Act.GO_AGENDA to Destination.AGENDA,
    Act.GO_INBOX to Destination.INBOX,
    Act.GO_LECTURES to Destination.LECTURES,
)

/** What a key does on every destination (#310 decision 3); what has the focus is [focus]. */
@Composable
internal fun ShellActs(focus: ShellFocus, onGo: (Destination) -> Unit, onSearch: (() -> Unit)?) {
    val mode = LocalInputModeManager.current
    for ((act, destination) in PLACES) {
        Does(act) {
            // After a touch no button takes the focus, until this.
            mode.requestInputMode(InputMode.Keyboard)
            focus.content.requestFocus()
            onGo(destination)
        }
    }
    if (onSearch != null) Does(Act.SEARCH, does = onSearch)
    val doers = LocalDoers.current
    val system = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    Does(Act.BACK) {
        if (doers.typing) {
            mode.requestInputMode(InputMode.Keyboard)
            focus.content.requestFocus()
        } else if (system?.hasEnabledCallbacks() == true) {
            system.onBackPressed()
        }
    }
}

/**
 * What a key does in a dialog: it is a window of its own, which no key of another comes to, and what is under it keeps its acts.
 * [dialog] is given what hears them.
 */
@Composable
internal fun OfDialog(dialog: @Composable (Modifier) -> Unit) {
    val window = LocalDoers.current
    val own = remember(window) { window.ofDialog() }
    CompositionLocalProvider(LocalDoers provides own) { dialog(Modifier.onKeyEvent { own.take(it.nativeKeyEvent) }) }
}
