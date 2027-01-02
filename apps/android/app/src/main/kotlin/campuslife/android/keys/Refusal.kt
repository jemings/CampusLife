package campuslife.android.keys

import android.view.KeyEvent
import androidx.annotation.StringRes
import campuslife.android.R

/** Why a key may not be an act's (#310 decision 13). */
enum class Refusal(@param:StringRes val why: Int) {
    /** The phone's own, and a right Alt that switches the language may come to the app as one. */
    ALT_OR_COMMAND(R.string.key_refused_alt),
    FIXED(R.string.key_refused_fixed),
    LANGUAGE(R.string.key_refused_language),
    MOVES(R.string.key_refused_moves),
    FOR_TEXT(R.string.key_refused_text),
    PAGES_ONLY(R.string.key_refused_pages),
    NEEDS_CTRL(R.string.key_refused_needs_ctrl),
    NO_KEY(R.string.key_refused_no_key),
}

/** Why [chord] may not be a key of [act]; null where it may. This alone says so: of a key pressed and of one stored. */
fun refusalOf(chord: KeyChord, act: Act): Refusal? = when {
    chord.alt || chord.meta -> Refusal.ALT_OR_COMMAND
    act.isFixed || chord.code == KeyEvent.KEYCODE_ESCAPE -> Refusal.FIXED
    chord.code in MOVING -> Refusal.MOVES
    chord.code in WRITING || (chord.ctrl && chord.isOfField) -> Refusal.FOR_TEXT
    chord.code == KeyEvent.KEYCODE_SPACE && (chord.ctrl || chord.shift) -> Refusal.LANGUAGE
    !chord.code.isOfActs -> Refusal.NO_KEY
    chord.ctrl -> null
    chord.code in PAGES && !chord.shift -> Refusal.PAGES_ONLY.takeUnless { act == Act.PAGE_PREVIOUS || act == Act.PAGE_NEXT }
    chord.shift || chord.code in FUNCTIONS || act.whileTyping -> refusalOf(chord.copy(ctrl = true), act) ?: Refusal.NEEDS_CTRL
    else -> null
}

/** With Ctrl a text field takes it for itself, or for what was typed. */
private val KeyChord.isOfField: Boolean get() = code in EDITING || (!shift && code in EDITING_ALONE)

private val Int.isOfActs: Boolean
    get() = this in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z || this in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 ||
        this in SIGNS || this in PAGES || this in FUNCTIONS || this == KeyEvent.KEYCODE_SPACE

private val PAGES = setOf(KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN)

private val FUNCTIONS = KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12

/** Goes through the screen, or presses what has the focus. */
internal val MOVING = setOf(KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_CENTER)

/** Takes away in a text field, or goes through it. */
private val WRITING = setOf(
    KeyEvent.KEYCODE_DEL,
    KeyEvent.KEYCODE_FORWARD_DEL,
    KeyEvent.KEYCODE_INSERT,
    KeyEvent.KEYCODE_MOVE_HOME,
    KeyEvent.KEYCODE_MOVE_END,
    KeyEvent.KEYCODE_DPAD_UP,
    KeyEvent.KEYCODE_DPAD_DOWN,
    KeyEvent.KEYCODE_DPAD_LEFT,
    KeyEvent.KEYCODE_DPAD_RIGHT,
)

private val EDITING = setOf(KeyEvent.KEYCODE_Z, KeyEvent.KEYCODE_BACKSLASH)

private val EDITING_ALONE = setOf(KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_C, KeyEvent.KEYCODE_H, KeyEvent.KEYCODE_V, KeyEvent.KEYCODE_X, KeyEvent.KEYCODE_Y)
