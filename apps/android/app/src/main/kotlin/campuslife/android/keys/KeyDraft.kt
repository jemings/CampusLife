package campuslife.android.keys

import android.view.KeyEvent

/**
 * The [keys] of [act] as the user changes them, before they are stored. A key pressed comes in the place [at], one past the last
 * to have one more; [told] is a key pressed that was not taken.
 */
internal data class KeyDraft(val act: Act, val keys: List<KeyChord>, val at: Int = 0, val told: KeyChord? = null) {
    val canAdd: Boolean get() = keys.size < act.most

    /** Why [told] was not taken; null where it is one of [keys] already. */
    val refusal: Refusal? get() = told?.let { refusalOf(it, act) }

    fun pressed(key: KeyChord): KeyDraft = when {
        keys.getOrNull(at) == key -> copy(told = null)
        key in keys || refusalOf(key, act) != null -> copy(told = key)
        else -> copy(keys = keys.take(at) + key + keys.drop(at + 1), told = null)
    }

    fun at(place: Int): KeyDraft = copy(at = place, told = null)

    fun withoutKey(): KeyDraft = (keys.take(at) + keys.drop(at + 1)).let { left -> copy(keys = left, at = at.coerceAtMost(maxOf(0, left.size - 1)), told = null) }

    fun back(): KeyDraft = KeyDraft(act, act.defaults)
}

/** What a key pressed while one is asked for is: the user's choice, or what the screen is gone through and left with all the same. */
internal enum class Pressed { CHOICE, LEAVES, GOES_ON;

    companion object {
        fun of(event: KeyEvent): Pressed {
            val chord = chordOf(event)
            return when {
                chord == KeyChord(KeyEvent.KEYCODE_ESCAPE) -> LEAVES
                KeyEvent.isModifierKey(event.keyCode) || event.isSystem -> GOES_ON
                chord.isBare && (chord.code in MOVING || chord.code in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT) -> GOES_ON
                else -> CHOICE
            }
        }
    }
}
