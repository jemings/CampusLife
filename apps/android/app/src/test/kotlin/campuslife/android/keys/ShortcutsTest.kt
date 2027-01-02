package campuslife.android.keys

import android.view.KeyEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/** The one table of the keys (#310 decisions 3 and 13). */
@RunWith(AndroidJUnit4::class)
class ShortcutsTest {
    private val shortcuts = Shortcuts()

    private fun act(code: Int, meta: Int = 0, typing: Boolean = false): Act? =
        shortcuts.table.value.actOf(chordOf(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, code, 0, meta)), typing)

    @Test
    fun `each key of the table has its act, and the names of the acts are what will be stored`() {
        val table = listOf(
            "SAVE" to (KeyEvent.KEYCODE_S to CTRL),
            "GO_HOME" to (KeyEvent.KEYCODE_1 to CTRL),
            "GO_RECORD" to (KeyEvent.KEYCODE_2 to CTRL),
            "GO_CAPTURE" to (KeyEvent.KEYCODE_3 to CTRL),
            "GO_AGENDA" to (KeyEvent.KEYCODE_4 to CTRL),
            "GO_INBOX" to (KeyEvent.KEYCODE_5 to CTRL),
            "GO_LECTURES" to (KeyEvent.KEYCODE_6 to CTRL),
            "GO_NOTES" to (KeyEvent.KEYCODE_7 to CTRL),
            "SEARCH" to (KeyEvent.KEYCODE_F to CTRL),
            "PAGE_PREVIOUS" to (KeyEvent.KEYCODE_LEFT_BRACKET to CTRL),
            "PAGE_PREVIOUS" to (KeyEvent.KEYCODE_PAGE_UP to CTRL),
            "PAGE_PREVIOUS" to (KeyEvent.KEYCODE_PAGE_UP to 0),
            "PAGE_NEXT" to (KeyEvent.KEYCODE_RIGHT_BRACKET to CTRL),
            "PAGE_NEXT" to (KeyEvent.KEYCODE_PAGE_DOWN to CTRL),
            "PAGE_NEXT" to (KeyEvent.KEYCODE_PAGE_DOWN to 0),
            "ZOOM_IN" to (KeyEvent.KEYCODE_EQUALS to CTRL),
            "ZOOM_OUT" to (KeyEvent.KEYCODE_MINUS to CTRL),
            "ZOOM_RESET" to (KeyEvent.KEYCODE_0 to CTRL),
            "CARD_REVEAL" to (KeyEvent.KEYCODE_SPACE to 0),
            "CARD_AGAIN" to (KeyEvent.KEYCODE_1 to 0),
            "CARD_HARD" to (KeyEvent.KEYCODE_2 to 0),
            "CARD_GOOD" to (KeyEvent.KEYCODE_3 to 0),
            "CARD_EASY" to (KeyEvent.KEYCODE_4 to 0),
            "BACK" to (KeyEvent.KEYCODE_ESCAPE to 0),
        )

        assertEquals(table, table.map { (_, key) -> act(key.first, key.second)?.name to key })
        assertEquals(table.size, Act.entries.sumOf { shortcuts.table.value.keysOf(it).size })
        assertEquals(table.map { it.first }.toSet(), Act.entries.map { it.name }.toSet())
    }

    @Test
    fun `while typing only a key with Ctrl, and Esc, is an act, and none of a card's`() {
        assertNull(act(KeyEvent.KEYCODE_SPACE, typing = true))
        for (digit in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_4) assertNull(act(digit, typing = true))
        assertNull(act(KeyEvent.KEYCODE_PAGE_DOWN, typing = true))
        assertNull(act(KeyEvent.KEYCODE_PAGE_UP, typing = true))

        assertEquals(Act.PAGE_NEXT, act(KeyEvent.KEYCODE_PAGE_DOWN, CTRL, typing = true))
        assertEquals(Act.PAGE_PREVIOUS, act(KeyEvent.KEYCODE_LEFT_BRACKET, CTRL, typing = true))
        assertEquals(Act.SAVE, act(KeyEvent.KEYCODE_S, CTRL, typing = true))
        assertEquals(Act.BACK, act(KeyEvent.KEYCODE_ESCAPE, typing = true))
        shortcuts.give(mapOf(Act.CARD_REVEAL to listOf(KeyChord(KeyEvent.KEYCODE_J, ctrl = true))))
        assertNull(act(KeyEvent.KEYCODE_J, CTRL, typing = true))
    }

    @Test
    fun `no key with Alt or Meta held is an act, nor one with a Shift too many`() {
        for (act in Act.entries) for (key in shortcuts.table.value.keysOf(act)) for (held in listOf(ALT, META, SHIFT, KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON)) {
            assertNull("$act", act(key.code, held or if (key.ctrl) CTRL else 0))
        }
        // The locks are no modifier: Num Lock is on for the number pad.
        assertEquals(Act.SAVE, act(KeyEvent.KEYCODE_S, CTRL or KeyEvent.META_CAPS_LOCK_ON or KeyEvent.META_NUM_LOCK_ON))
    }

    @Test
    fun `the number pad is the row above the letters`() {
        assertEquals(
            listOf(Act.CARD_AGAIN, Act.CARD_HARD, Act.CARD_GOOD, Act.CARD_EASY),
            (KeyEvent.KEYCODE_NUMPAD_1..KeyEvent.KEYCODE_NUMPAD_4).map { act(it) },
        )
        assertEquals(Act.GO_HOME, act(KeyEvent.KEYCODE_NUMPAD_1, CTRL))
        assertEquals(Act.ZOOM_RESET, act(KeyEvent.KEYCODE_NUMPAD_0, CTRL))
        assertEquals(Act.ZOOM_IN, act(KeyEvent.KEYCODE_NUMPAD_ADD, CTRL))
        assertEquals(Act.ZOOM_OUT, act(KeyEvent.KEYCODE_NUMPAD_SUBTRACT, CTRL))
    }

    @Test
    fun `a change of the user's holds at once, takes the key from a default, and leaves Esc`() {
        shortcuts.give(mapOf(
            Act.SAVE to listOf(KeyChord(KeyEvent.KEYCODE_F, ctrl = true)),
            Act.GO_HOME to emptyList(),
            Act.BACK to listOf(KeyChord(KeyEvent.KEYCODE_J, ctrl = true)),
        ))

        assertEquals(Act.SAVE, act(KeyEvent.KEYCODE_F, CTRL))
        assertEquals(emptyList<KeyChord>(), shortcuts.table.value.keysOf(Act.SEARCH))
        assertNull(act(KeyEvent.KEYCODE_S, CTRL))
        assertNull(act(KeyEvent.KEYCODE_1, CTRL))
        assertEquals(Act.BACK, act(KeyEvent.KEYCODE_ESCAPE))
        assertNull(act(KeyEvent.KEYCODE_J, CTRL))
    }

    /** What is asked takes those that could be an act's; this holds whatever it takes. */
    @Test
    fun `while a key is asked for none does an act, and one that is not taken goes on to the window`() {
        val doers = Doers(shortcuts)
        val done = mutableListOf<Act>()
        for (act in Act.entries) doers.begin(act) { done += act }
        val asked = mutableListOf<Int>()
        val onWindow = mutableListOf<Int>()
        val choose = { event: KeyEvent -> false.also { asked += event.keyCode } }
        val keys = Act.entries.flatMap { shortcuts.table.value.keysOf(it) }
        fun pressAll() = keys.forEach { key -> doers.hears(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, key.code, 0, if (key.ctrl) CTRL else 0)) { event -> false.also { onWindow += event.keyCode } } }

        doers.ask(choose)
        pressAll()
        assertEquals(emptyList<Act>(), done)
        assertEquals(listOf(keys.map { it.code }, keys.map { it.code }), listOf(asked, onWindow))

        doers.askNoMore(choose)
        pressAll()
        assertEquals(keys.size, done.size)
    }

    @Test
    fun `Esc given to another act stays what goes back`() {
        val escape = shortcuts.table.value.keysOf(Act.BACK)
        shortcuts.give(mapOf(Act.SAVE to escape + KeyChord(KeyEvent.KEYCODE_J, ctrl = true), Act.SEARCH to escape))

        assertEquals(Act.BACK, act(KeyEvent.KEYCODE_ESCAPE))
        assertEquals(Act.BACK, act(KeyEvent.KEYCODE_ESCAPE, typing = true))
        assertEquals(listOf(listOf(KeyChord(KeyEvent.KEYCODE_J, ctrl = true)), Act.SEARCH.defaults, escape), listOf(Act.SAVE, Act.SEARCH, Act.BACK).map { shortcuts.table.value.keysOf(it) })
    }

    @Test
    fun `a key is called as it is printed`() {
        assertEquals(listOf("Ctrl+[", "Ctrl+PageUp", "PageUp"), shortcuts.table.value.keysOf(Act.PAGE_PREVIOUS).map { it.name })
        assertEquals(
            listOf("Ctrl+S", "Ctrl+1", "Ctrl+=", "Ctrl+-", "Space", "Esc"),
            listOf(Act.SAVE, Act.GO_HOME, Act.ZOOM_IN, Act.ZOOM_OUT, Act.CARD_REVEAL, Act.BACK).map { shortcuts.table.value.keysOf(it).first().name },
        )
        assertEquals("Ctrl+Shift+R", KeyChord(KeyEvent.KEYCODE_R, ctrl = true, shift = true).name)
    }
}
