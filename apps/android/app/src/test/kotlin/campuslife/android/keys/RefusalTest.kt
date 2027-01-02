package campuslife.android.keys

import android.view.KeyEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/** Which keys the user may choose (#310 decision 13), of all there are. */
@RunWith(AndroidJUnit4::class)
class RefusalTest {
    private val cards = setOf(Act.CARD_REVEAL, Act.CARD_AGAIN, Act.CARD_HARD, Act.CARD_GOOD, Act.CARD_EASY)
    private val pages = setOf(Act.PAGE_PREVIOUS, Act.PAGE_NEXT)

    private fun letters(but: String) = (KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z).filter { 'A' + (it - KeyEvent.KEYCODE_A) !in but }

    private val digits = (KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) + (KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9)
    private val signs = listOf(
        KeyEvent.KEYCODE_LEFT_BRACKET, KeyEvent.KEYCODE_RIGHT_BRACKET, KeyEvent.KEYCODE_EQUALS, KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_COMMA,
        KeyEvent.KEYCODE_PERIOD, KeyEvent.KEYCODE_SLASH, KeyEvent.KEYCODE_SEMICOLON, KeyEvent.KEYCODE_APOSTROPHE, KeyEvent.KEYCODE_GRAVE,
        KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_NUMPAD_ADD, KeyEvent.KEYCODE_NUMPAD_SUBTRACT,
    )
    private val turning = listOf(KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN)
    private val always = digits + signs + turning + (KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12)

    /** The keys that may be [act]'s with exactly [meta] held, as the decision lists them. */
    private fun allowed(act: Act, meta: Int): Set<Int> = when {
        act == Act.BACK -> emptySet()
        meta == CTRL -> always + letters(but = "ACHVXYZ")
        meta == (CTRL or SHIFT) -> always + letters(but = "Z")
        meta == 0 && act in cards -> digits + signs + letters(but = "") + KeyEvent.KEYCODE_SPACE
        meta == 0 && act in pages -> turning
        else -> emptyList()
    }.toSet()

    private val helds = listOf(0, CTRL).flatMap { listOf(it, it or SHIFT) }.flatMap { listOf(it, it or ALT) }.flatMap { listOf(it, it or META) }

    private fun chord(code: Int, meta: Int = 0) = chordOf(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, code, 0, meta))

    @Test
    fun `of every key with everything that may be held beside it, those of the decision may be chosen and no other`() {
        val codes = 0..KeyEvent.getMaxKeyCode()
        assertEquals(16, helds.toSet().size)

        for (act in Act.entries) for (meta in helds) {
            assertEquals("$act with $meta", allowed(act, meta), codes.filter { refusalOf(chord(it, meta), act) == null }.toSet())
        }
    }

    @Test
    fun `a key held with one the user may not choose does nothing, whatever is stored`() {
        for (act in Act.entries) for (meta in helds) for (code in 0..KeyEvent.getMaxKeyCode()) {
            val key = chord(code, meta)
            if (refusalOf(key, act) == null || key in act.defaults) continue
            val table = KeyTable(mapOf(act to listOf(key)))
            assertEquals("$act, ${key.name}", act.defaults, table.keysOf(act))
        }
    }

    @Test
    fun `while typing no key there is to choose writes and does its act too`() {
        for (act in Act.entries) for (code in 0..KeyEvent.getMaxKeyCode()) for (meta in listOf(0, SHIFT)) {
            val key = chord(code, meta)
            if (refusalOf(key, act) == null) assertNull("$act, ${key.name}", KeyTable(mapOf(act to listOf(key))).actOf(key, typing = true))
        }
    }

    @Test
    fun `what a refusal tells the user to press may be chosen`() {
        for (act in Act.entries) for (code in 0..KeyEvent.getMaxKeyCode()) for (meta in helds) {
            val key = chord(code, meta)
            // The one says so, and the other that it is only without Ctrl that it may not be.
            if (refusalOf(key, act) in setOf(Refusal.NEEDS_CTRL, Refusal.PAGES_ONLY)) assertNull("$act, ${key.name}", refusalOf(key.copy(ctrl = true), act))
        }
    }

    @Test
    fun `each refusal says why`() {
        fun why(code: Int, meta: Int = CTRL, act: Act = Act.SAVE) = refusalOf(chord(code, meta), act)
        for (meta in listOf(ALT, META, CTRL or ALT, CTRL or SHIFT or META)) assertEquals(Refusal.ALT_OR_COMMAND, why(KeyEvent.KEYCODE_J, meta))
        for (meta in listOf(0, CTRL, SHIFT)) assertEquals(Refusal.FIXED, why(KeyEvent.KEYCODE_ESCAPE, meta))
        assertEquals(Refusal.FIXED, why(KeyEvent.KEYCODE_J, act = Act.BACK))
        for (meta in listOf(CTRL, SHIFT)) assertEquals(Refusal.LANGUAGE, why(KeyEvent.KEYCODE_SPACE, meta, Act.CARD_REVEAL))
        for (code in listOf(KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)) for (meta in listOf(0, CTRL)) assertEquals(Refusal.MOVES, why(code, meta))
        for (letter in "CVXZYAH") assertEquals("$letter", Refusal.FOR_TEXT, why(KeyEvent.KEYCODE_A + (letter - 'A')))
        assertEquals(Refusal.FOR_TEXT, why(KeyEvent.KEYCODE_Z, CTRL or SHIFT))
        for (code in listOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_FORWARD_DEL, KeyEvent.KEYCODE_BACKSLASH, KeyEvent.KEYCODE_MOVE_END)) {
            assertEquals(KeyEvent.keyCodeToString(code), Refusal.FOR_TEXT, why(code))
        }
        for (act in listOf(Act.SAVE, Act.CARD_GOOD)) assertEquals(Refusal.PAGES_ONLY, why(KeyEvent.KEYCODE_PAGE_UP, 0, act))
        assertEquals(Refusal.NEEDS_CTRL, why(KeyEvent.KEYCODE_J, 0))
        assertEquals("as it may be with Ctrl", Refusal.NEEDS_CTRL, why(KeyEvent.KEYCODE_C, SHIFT))
        assertEquals("as it may not be with Ctrl either", Refusal.FOR_TEXT, why(KeyEvent.KEYCODE_C, 0))
        assertEquals(Refusal.LANGUAGE, why(KeyEvent.KEYCODE_SPACE, 0))
        assertEquals(Refusal.NEEDS_CTRL, why(KeyEvent.KEYCODE_J, SHIFT, Act.CARD_GOOD))
        assertEquals(Refusal.NO_KEY, why(KeyEvent.KEYCODE_VOLUME_UP))
    }
}
