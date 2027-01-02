package campuslife.android.keys

import android.view.KeyEvent
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextRange
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.MainActivity
import campuslife.android.MainActivity.Destination
import campuslife.android.R
import campuslife.android.ui.NOTE_BODY
import campuslife.android.ui.NOTE_TITLE
import campuslife.android.ui.ime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** In native graphics, as the legacy ones have no lines for an arrow to go by. A note written with the keys alone (#310 decisions 5, 9 and 11). */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = FOLDED_WITH_KEYBOARD, shadows = [WritingKeys::class])
open class NoteKeysTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val rig = KeysRig(compose)
    private val model get() = rig.graph.notes
    private val title = hasTestTag(NOTE_TITLE)
    private val body = hasTestTag(NOTE_BODY)

    private fun press(code: Int, meta: Int = 0) = assertTrue("$code", rig.press(code, meta))

    private fun new() {
        press(KeyEvent.KEYCODE_7, CTRL)
        assertEquals(Destination.NOTES, compose.activity.shown)
        rig.on(rig.button(R.string.notes_new)).performClick()
        rig.on(body).assertIsFocused()
    }

    private fun type(text: String) {
        rig.on(body).performTextInput(text)
        compose.waitForIdle()
    }

    private fun text() = compose.runOnIdle { model.open.value!!.body.text.toString() }

    private fun cursor() = compose.runOnIdle { model.open.value!!.body.selection }

    private fun stored(): List<String> {
        var found = emptyList<String>()
        kotlin.concurrent.thread { found = rig.graph.items.items().map { "${it.row["title"]} ${it.row["body"]}" } }.join()
        return found
    }

    @Test
    fun `a note is begun in its text, stored with Ctrl+S, and left with two Esc and nothing lost`() {
        new()
        type("힙의 조건")
        press(KeyEvent.KEYCODE_S, CTRL)
        rig.on(hasText(rig.app.getString(R.string.note_stored)))
        assertEquals(listOf("\"힙의 조건\" \"힙의 조건\""), stored())
        rig.on(body).assertIsFocused()

        type(" 둘")
        press(KeyEvent.KEYCODE_ESCAPE)
        rig.on(body).assertIsNotFocused()
        assertEquals("힙의 조건 둘", text())
        press(KeyEvent.KEYCODE_ESCAPE)

        rig.until { model.open.value == null && stored() == listOf("\"힙의 조건 둘\" \"힙의 조건 둘\"") }
        rig.on(hasText("힙의 조건 둘") and hasClickAction()).performClick()
        rig.on(body).assertIsFocused().assertTextContains("힙의 조건 둘")
        assertEquals("typing goes on after it", TextRange(7), cursor())
    }

    @Test
    fun `an undo takes back what was typed before Ctrl+S, and a redo brings it again`() {
        new()
        type("하나")
        press(KeyEvent.KEYCODE_S, CTRL)
        rig.until { stored().isNotEmpty() }

        press(KeyEvent.KEYCODE_Z, CTRL)
        assertEquals("", text())
        press(KeyEvent.KEYCODE_Z, CTRL or SHIFT)
        assertEquals("하나", text())
    }

    @Test
    fun `the arrows and the page keys move in the text, and stay in it`() {
        new()
        type((1..200).joinToString("\n") { "$it 줄" })
        rig.does { model.open.value!!.body.edit { selection = TextRange(0) } }
        assertEquals(TextRange(0), cursor())
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertEquals(TextRange(4), cursor())
        press(KeyEvent.KEYCODE_PAGE_DOWN)
        val down = cursor()
        assertTrue("$down", down.start > 30)
        press(KeyEvent.KEYCODE_PAGE_UP)

        assertTrue("${cursor()}", cursor().start < down.start)
        rig.on(body).assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_RIGHT, SHIFT)
        val selected = cursor()
        press(KeyEvent.KEYCODE_S, CTRL)
        rig.until { stored().isNotEmpty() }
        assertEquals("what is selected stays so", selected, cursor())
    }

    @Test
    fun `an Enter in the title goes to the text`() {
        new()
        rig.on(title).performClick()
        rig.on(title).performTextInput("3주차")
        press(KeyEvent.KEYCODE_ENTER)

        rig.on(body).assertIsFocused()
        assertEquals("3주차", compose.runOnIdle { model.open.value!!.title.text.toString() })
    }

    /** A syllable is made of two or three keys, and any of what this does may come between them. */
    @Test
    fun `a syllable half composed goes on over Ctrl+S, a draft and a store`() {
        new()
        val view = compose.activity.window.decorView.let { it.findFocus() ?: it }
        compose.ime(view) { setComposingText("하", 1) }
        press(KeyEvent.KEYCODE_S, CTRL)
        rig.until { stored() == listOf("\"하\" \"하\"") }
        assertEquals(TextRange(0, 1), composed())
        rig.does { model.leave() }
        Thread.sleep(400)
        compose.waitForIdle()
        assertEquals(TextRange(0, 1), composed())
        compose.ime(view) { setComposingText("한", 1) }
        compose.ime(view) { finishComposingText() }

        assertEquals("한", text())
        assertNull(composed())
        press(KeyEvent.KEYCODE_S, CTRL)
        rig.until { stored() == listOf("\"한\" \"한\"") }
    }

    private fun composed(): TextRange? = compose.runOnIdle { model.open.value!!.body.composition }

    @Test
    fun `another place by its number leaves the note as it is, stored, and comes back to it`() {
        new()
        type("힙")
        press(KeyEvent.KEYCODE_4, CTRL)
        assertEquals(Destination.AGENDA, compose.activity.shown)
        rig.until { stored().size == 1 }
        assertFalse(rig.press(KeyEvent.KEYCODE_S, CTRL))

        press(KeyEvent.KEYCODE_7, CTRL)
        rig.on(body).assertTextContains("힙")
    }

    @Test
    fun `a letter typed on a note is no act's`() {
        new()
        rig.press(KeyEvent.KEYCODE_1)
        rig.press(KeyEvent.KEYCODE_SPACE)

        assertEquals("1 ", text())
        assertTrue(rig.on(body).fetchSemanticsNode().config[SemanticsProperties.Focused])
    }
}

/** The same with the list beside the note. */
@Config(qualifiers = UNFOLDED_WITH_KEYBOARD, shadows = [WritingKeys::class])
class UnfoldedNoteKeysTest : NoteKeysTest()
