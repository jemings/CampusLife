package campuslife.android.keys

import android.content.res.Resources
import android.view.KeyEvent
import android.view.KeyboardShortcutInfo

/** Every act and each of its keys, for the system's own list of them. */
fun Shortcuts.listed(resources: Resources): List<KeyboardShortcutInfo> = Act.entries.flatMap { act ->
    keysOf(act).map { KeyboardShortcutInfo(resources.getString(act.label), it.code, it.held) }
}

private val KeyChord.held: Int get() = (if (ctrl) KeyEvent.META_CTRL_ON else 0) or (if (shift) KeyEvent.META_SHIFT_ON else 0)
