package campuslife.android.keys

import android.view.KeyEvent
import androidx.annotation.StringRes
import campuslife.android.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/** A key with what is held beside it. A digit or a sign of the number pad is that of the top row. */
data class KeyChord(val code: Int, val ctrl: Boolean = false, val shift: Boolean = false) {
    /** As it is printed on a keyboard, which no language changes. */
    val name: String
        get() = listOfNotNull("Ctrl".takeIf { ctrl }, "Shift".takeIf { shift }, printed(code)).joinToString("+")

    /** Writes, or moves the cursor, in a text field. */
    internal val isForText: Boolean get() = !ctrl && code != KeyEvent.KEYCODE_ESCAPE

    private companion object {
        val NAMES = mapOf(
            KeyEvent.KEYCODE_SPACE to "Space",
            KeyEvent.KEYCODE_ESCAPE to "Esc",
            KeyEvent.KEYCODE_PAGE_UP to "PageUp",
            KeyEvent.KEYCODE_PAGE_DOWN to "PageDown",
            KeyEvent.KEYCODE_LEFT_BRACKET to "[",
            KeyEvent.KEYCODE_RIGHT_BRACKET to "]",
            KeyEvent.KEYCODE_EQUALS to "=",
            KeyEvent.KEYCODE_MINUS to "-",
        )

        fun printed(code: Int): String = when (code) {
            in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> "${'A' + (code - KeyEvent.KEYCODE_A)}"
            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> "${code - KeyEvent.KEYCODE_0}"
            else -> NAMES[code] ?: KeyEvent.keyCodeToString(code).removePrefix("KEYCODE_")
        }
    }
}

/**
 * What [event] presses; null with Alt or Meta held, as a right Alt that switches the language may come to the app as one (#310
 * decision 13).
 */
fun chordOf(event: KeyEvent): KeyChord? {
    if (event.isAltPressed || event.isMetaPressed) return null
    val code = when (val pressed = event.keyCode) {
        in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> KeyEvent.KEYCODE_0 + (pressed - KeyEvent.KEYCODE_NUMPAD_0)
        KeyEvent.KEYCODE_NUMPAD_ADD, KeyEvent.KEYCODE_PLUS -> KeyEvent.KEYCODE_EQUALS
        KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> KeyEvent.KEYCODE_MINUS
        else -> pressed
    }
    return KeyChord(code, event.isCtrlPressed, event.isShiftPressed)
}

/**
 * What a key does (#310 decision 3), in the order the lists show. The names are stored with the keys the user chose, so none is
 * ever renamed.
 */
enum class Act(
    @param:StringRes val label: Int,
    internal val defaults: List<KeyChord>,
    /** Whether its keys with Ctrl work in a text field too. */
    internal val whileTyping: Boolean = true,
    /** Whether a key held down does it again and again. */
    internal val repeats: Boolean = false,
    /** The user cannot give it another key. */
    val isFixed: Boolean = false,
) {
    SAVE(R.string.act_save, ctrl(KeyEvent.KEYCODE_S)),
    GO_HOME(R.string.tab_home, ctrl(KeyEvent.KEYCODE_1)),
    GO_RECORD(R.string.tab_record, ctrl(KeyEvent.KEYCODE_2)),
    GO_CAPTURE(R.string.tab_capture, ctrl(KeyEvent.KEYCODE_3)),
    GO_AGENDA(R.string.tab_agenda, ctrl(KeyEvent.KEYCODE_4)),
    GO_INBOX(R.string.tab_inbox, ctrl(KeyEvent.KEYCODE_5)),
    GO_LECTURES(R.string.tab_lectures, ctrl(KeyEvent.KEYCODE_6)),
    SEARCH(R.string.search, ctrl(KeyEvent.KEYCODE_F)),
    PAGE_PREVIOUS(R.string.act_page_previous, ctrl(KeyEvent.KEYCODE_LEFT_BRACKET, KeyEvent.KEYCODE_PAGE_UP) + KeyChord(KeyEvent.KEYCODE_PAGE_UP), repeats = true),
    PAGE_NEXT(R.string.act_page_next, ctrl(KeyEvent.KEYCODE_RIGHT_BRACKET, KeyEvent.KEYCODE_PAGE_DOWN) + KeyChord(KeyEvent.KEYCODE_PAGE_DOWN), repeats = true),
    ZOOM_IN(R.string.act_zoom_in, ctrl(KeyEvent.KEYCODE_EQUALS), repeats = true),
    ZOOM_OUT(R.string.act_zoom_out, ctrl(KeyEvent.KEYCODE_MINUS), repeats = true),
    ZOOM_RESET(R.string.act_zoom_reset, ctrl(KeyEvent.KEYCODE_0)),
    CARD_REVEAL(R.string.act_card_reveal, listOf(KeyChord(KeyEvent.KEYCODE_SPACE)), whileTyping = false),
    CARD_AGAIN(R.string.act_card_again, listOf(KeyChord(KeyEvent.KEYCODE_1)), whileTyping = false),
    CARD_HARD(R.string.act_card_hard, listOf(KeyChord(KeyEvent.KEYCODE_2)), whileTyping = false),
    CARD_GOOD(R.string.act_card_good, listOf(KeyChord(KeyEvent.KEYCODE_3)), whileTyping = false),
    CARD_EASY(R.string.act_card_easy, listOf(KeyChord(KeyEvent.KEYCODE_4)), whileTyping = false),
    BACK(R.string.act_back, listOf(KeyChord(KeyEvent.KEYCODE_ESCAPE)), isFixed = true),
}

private fun ctrl(vararg codes: Int): List<KeyChord> = codes.map { KeyChord(it, ctrl = true) }

/**
 * Which keys each act has. This never changes: a change of the user's makes another of [Shortcuts.table]. An act that is fixed has
 * its keys alone, whatever the changes are.
 */
class KeyTable internal constructor(changes: Map<Act, List<KeyChord>>) {
    private val keys: Map<Act, List<KeyChord>> = changes.filterKeys { !it.isFixed }.mapValues { (_, its) -> its - FIXED }.let { changed ->
        val taken = changed.values.flatten().toSet()
        Act.entries.associateWith { act -> if (act.isFixed) act.defaults else changed[act] ?: (act.defaults - taken) }
    }

    fun keysOf(act: Act): List<KeyChord> = keys.getValue(act)

    /** What [chord] does; while [typing] in a text field, what writes there or moves its cursor does nothing else. */
    fun actOf(chord: KeyChord, typing: Boolean): Act? {
        val act = keys.entries.firstOrNull { (_, its) -> chord in its }?.key ?: return null
        return act.takeIf { !typing || (act.whileTyping && !chord.isForText) }
    }

    private companion object {
        val FIXED = Act.entries.filter { it.isFixed }.flatMap { it.defaults }.toSet()
    }
}

/**
 * The keys of the app: the defaults of each act but for the [changes] of the user, whose key is no other act's default any more.
 * All that handles, lists or names a key has it from [table].
 */
class Shortcuts(changes: StateFlow<Map<Act, List<KeyChord>>>) {
    /** As it is now, for a key that is pressed; what shows keys collects it, and so shows each change. It changes with [changes], and not after. */
    val table: StateFlow<KeyTable> = changes.map(::KeyTable).stateIn(CoroutineScope(Dispatchers.Unconfined), SharingStarted.Eagerly, KeyTable(changes.value))
}
