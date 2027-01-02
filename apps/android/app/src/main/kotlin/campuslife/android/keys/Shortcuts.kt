package campuslife.android.keys

import android.view.KeyEvent
import androidx.annotation.StringRes
import campuslife.android.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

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
    GO_NOTES(R.string.tab_notes, ctrl(KeyEvent.KEYCODE_7)),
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

/** The most keys an act may have: two, or as many as it has at first. */
internal val Act.most: Int get() = maxOf(2, defaults.size)

private fun ctrl(vararg codes: Int): List<KeyChord> = codes.map { KeyChord(it, ctrl = true) }

/**
 * Which keys each act has: its defaults, but for what the user changed, whose key is no other act's any more. This never changes: a
 * change of the user's makes another of [Shortcuts.table]. What [asked] breaks a rule ([refusalOf]) is in none.
 */
class KeyTable internal constructor(asked: Map<Act, List<KeyChord>> = emptyMap()) {
    /** What the user gave each act, less what other acts were given since. */
    internal val changes: Map<Act, List<KeyChord>> = allowedOf(asked)

    private val keys: Map<Act, List<KeyChord>> = Act.entries.associateWith { keysOf(it, changes) }

    fun keysOf(act: Act): List<KeyChord> = keys.getValue(act)

    /** What [chord] does; while [typing] in a text field, what writes there or moves its cursor does nothing else. */
    fun actOf(chord: KeyChord, typing: Boolean): Act? {
        val act = keys.entries.firstOrNull { (_, its) -> chord in its }?.key ?: return null
        return act.takeIf { !typing || (act.whileTyping && !chord.isForText) }
    }

    /** What the other acts have left where [act] is given [to]: those alone that lose a key by it. */
    fun leftBy(act: Act, to: List<KeyChord>): Map<Act, List<KeyChord>> =
        keys.filter { (other, its) -> other != act && its.any { it in to } }.mapValues { (_, its) -> its - to.toSet() }

    /**
     * This with [act] given [to], each of which is its own alone then. Its first keys end its change; nothing else does, or a key
     * taken away would be back once another act had it for a while.
     */
    internal fun with(act: Act, to: List<KeyChord>): KeyTable {
        val others = changes.mapValues { (_, its) -> its - to.toSet() } - act
        return KeyTable(if (to == act.defaults) others else others + (act to to))
    }

    private companion object {
        fun keysOf(act: Act, changes: Map<Act, List<KeyChord>>): List<KeyChord> = changes[act] ?: (act.defaults - changes.values.flatten().toSet())

        /** Of two acts given one key the first has it. An act none of whose keys may be its is as it was at first. */
        fun allowedOf(asked: Map<Act, List<KeyChord>>): Map<Act, List<KeyChord>> = buildMap {
            for (act in Act.entries.filter { !it.isFixed }) {
                val its = asked[act] ?: continue
                val allowed = its.distinct().filter { chord -> refusalOf(chord, act) == null && values.none { chord in it } }.take(act.most)
                if (allowed.isNotEmpty() || its.isEmpty()) put(act, allowed)
            }
        }
    }
}

/**
 * The keys of the app. All that handles, lists or names a key has it from [table], and the user's changes come in here alone:
 * [kept] is what was stored of them, and [store] stores all of them, or tells that it could not. Any thread may
 * change them: one change is stored and holds before the next is made of it.
 */
class Shortcuts(kept: Map<String, *> = emptyMap<String, String>(), private val store: (Map<String, String?>) -> Boolean = { true }) {
    private val now = MutableStateFlow(KeyTable(readOf(kept)))

    /** As it is now, for a key that is pressed; what shows keys collects it, and so shows each change. */
    val table: StateFlow<KeyTable> = now.asStateFlow()

    /** Gives [act] the keys [to], and takes them from any other; false where that was not stored, and nothing is changed. */
    fun change(act: Act, to: List<KeyChord>): Boolean = put { it.with(act, to) }

    /** Gives every act the keys it had at first; false where that was not stored, and nothing is changed. */
    fun changeBack(): Boolean = put { KeyTable() }

    /** What the user changed, as [putBack] takes it: for a backup (#312). */
    fun kept(): Map<String, String> = now.value.changes.entries.associate { (act, its) -> act.name to writtenOf(its) }

    /** Has the changes a backup [kept] in place of those there are, but for what is no act or may not be its key. */
    fun putBack(kept: Map<String, String>): Boolean = put { KeyTable(readOf(kept)) }

    @Synchronized
    private fun put(nextOf: (KeyTable) -> KeyTable): Boolean {
        val next = nextOf(now.value)
        val isStored = store(Act.entries.associate { act -> act.name to next.changes[act]?.let(::writtenOf) })
        if (isStored) now.value = next
        return isStored
    }
}
