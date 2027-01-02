package campuslife.android.keys

import android.view.KeyEvent

/** A key with what is held beside it, and nothing else held. A digit or a sign of the number pad is that of the top row. */
data class KeyChord(val code: Int, val ctrl: Boolean = false, val shift: Boolean = false, val alt: Boolean = false, val meta: Boolean = false) {
    /** As it is printed on a keyboard, which no language changes. */
    val name: String
        get() = listOfNotNull("Ctrl".takeIf { ctrl }, "Alt".takeIf { alt }, "Shift".takeIf { shift }, "Command".takeIf { meta }, printed(code)).joinToString("+")

    /** Writes, or moves the cursor, in a text field. */
    internal val isForText: Boolean get() = !ctrl && code != KeyEvent.KEYCODE_ESCAPE

    /** With none of Ctrl, Alt and Command: a key that writes, if it is one. */
    internal val isBare: Boolean get() = !ctrl && !alt && !meta

    private companion object {
        fun printed(code: Int): String = when (code) {
            in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> "${'A' + (code - KeyEvent.KEYCODE_A)}"
            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> "${code - KeyEvent.KEYCODE_0}"
            in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 -> "F${code - KeyEvent.KEYCODE_F1 + 1}"
            else -> NAMES[code] ?: KeyEvent.keyCodeToString(code).removePrefix("KEYCODE_")
        }
    }
}

/** The signs of a keyboard, by their keys. */
internal val SIGNS = mapOf(
    KeyEvent.KEYCODE_LEFT_BRACKET to "[",
    KeyEvent.KEYCODE_RIGHT_BRACKET to "]",
    KeyEvent.KEYCODE_EQUALS to "=",
    KeyEvent.KEYCODE_MINUS to "-",
    KeyEvent.KEYCODE_COMMA to ",",
    KeyEvent.KEYCODE_PERIOD to ".",
    KeyEvent.KEYCODE_SLASH to "/",
    KeyEvent.KEYCODE_SEMICOLON to ";",
    KeyEvent.KEYCODE_APOSTROPHE to "'",
    KeyEvent.KEYCODE_GRAVE to "`",
)

private val NAMES = SIGNS + mapOf(
    KeyEvent.KEYCODE_BACKSLASH to "\\",
    KeyEvent.KEYCODE_SPACE to "Space",
    KeyEvent.KEYCODE_ESCAPE to "Esc",
    KeyEvent.KEYCODE_PAGE_UP to "PageUp",
    KeyEvent.KEYCODE_PAGE_DOWN to "PageDown",
    KeyEvent.KEYCODE_TAB to "Tab",
    KeyEvent.KEYCODE_ENTER to "Enter",
    KeyEvent.KEYCODE_DEL to "Backspace",
    KeyEvent.KEYCODE_FORWARD_DEL to "Delete",
    KeyEvent.KEYCODE_DPAD_UP to "↑",
    KeyEvent.KEYCODE_DPAD_DOWN to "↓",
    KeyEvent.KEYCODE_DPAD_LEFT to "←",
    KeyEvent.KEYCODE_DPAD_RIGHT to "→",
    KeyEvent.KEYCODE_MOVE_HOME to "Home",
    KeyEvent.KEYCODE_MOVE_END to "End",
    KeyEvent.KEYCODE_INSERT to "Insert",
)

/** What [event] presses. */
fun chordOf(event: KeyEvent): KeyChord {
    val code = when (val pressed = event.keyCode) {
        in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> KeyEvent.KEYCODE_0 + (pressed - KeyEvent.KEYCODE_NUMPAD_0)
        KeyEvent.KEYCODE_NUMPAD_ADD, KeyEvent.KEYCODE_PLUS -> KeyEvent.KEYCODE_EQUALS
        KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> KeyEvent.KEYCODE_MINUS
        KeyEvent.KEYCODE_NUMPAD_ENTER -> KeyEvent.KEYCODE_ENTER
        else -> pressed
    }
    return KeyChord(code, event.isCtrlPressed, event.isShiftPressed, event.isAltPressed, event.isMetaPressed)
}

/** [chords] as they are stored: what is held and the key's own code, which Android never changes, and nothing for none. */
internal fun writtenOf(chords: List<KeyChord>): String =
    chords.joinToString(" ") { (if (it.ctrl) "ctrl+" else "") + (if (it.shift) "shift+" else "") + it.code }

/** What [kept] says of each act by its name; what is no act, or says nothing that reads, is left out. */
internal fun readOf(kept: Map<String, *>): Map<Act, List<KeyChord>> = buildMap {
    for (act in Act.entries) {
        val written = (kept[act.name] as? String)?.split(" ")?.filter { it.isNotEmpty() } ?: continue
        val chords = written.mapNotNull(::chordIn)
        if (chords.isNotEmpty() || written.isEmpty()) put(act, chords)
    }
}

private val WRITTEN = Regex("(ctrl\\+)?(shift\\+)?([0-9]{1,4})")

private fun chordIn(written: String): KeyChord? = WRITTEN.matchEntire(written)?.destructured?.let { (ctrl, shift, code) ->
    KeyChord(code.toInt(), ctrl.isNotEmpty(), shift.isNotEmpty())
}
