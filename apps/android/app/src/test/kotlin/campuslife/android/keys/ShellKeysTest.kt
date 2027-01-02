package campuslife.android.keys

import android.view.KeyEvent
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.requestFocus
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.MainActivity
import campuslife.android.MainActivity.Destination
import campuslife.android.R
import campuslife.android.search.SearchRig
import campuslife.android.ui.SEARCH_FIELD
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The keys that work on every screen (#310 decision 3), from the window as they come. */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = WITH_KEYBOARD, shadows = [WritingKeys::class])
class ShellKeysTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val rig = KeysRig(compose)
    private val app = rig.app
    private val field = hasTestTag(SEARCH_FIELD)

    private fun press(code: Int, meta: Int = 0, repeat: Int = 0): Boolean = rig.press(code, meta, repeat)

    private fun openSearch() {
        SearchRig(compose, app).searchButton().performClick()
        compose.waitForIdle()
    }

    @Test
    fun `Ctrl with 1 to 6 goes to each screen, from a text field of the search too`() {
        val screens = listOf(Destination.HOME, Destination.RECORD, Destination.CAPTURE, Destination.AGENDA, Destination.INBOX, Destination.LECTURES)
        for ((at, screen) in screens.withIndex().reversed()) {
            assertTrue(press(KeyEvent.KEYCODE_1 + at, CTRL))
            assertEquals(screen, compose.activity.shown)
        }
        openSearch()
        compose.onNode(field).assertIsFocused()

        press(KeyEvent.KEYCODE_4, CTRL)

        assertFalse(app.graph.search.searching.value)
        assertEquals(Destination.AGENDA, compose.activity.shown)
    }

    @Test
    fun `a number takes the focus off the way to another screen`() {
        rig.untouched()
        compose.onAllNodes(hasText(app.getString(R.string.tab_inbox)) and hasClickAction()).onFirst().requestFocus()
        compose.onNode(isFocused()).assertExists()

        press(KeyEvent.KEYCODE_4, CTRL)

        compose.onNode(isFocused()).assertDoesNotExist()
    }

    @Test
    fun `digits and Space typed in a text field are its text, with a card beside it too`() {
        openSearch()
        val rated = mutableListOf<Act>()
        for (act in listOf(Act.CARD_REVEAL, Act.CARD_AGAIN, Act.CARD_HARD, Act.CARD_GOOD, Act.CARD_EASY)) {
            compose.runOnIdle { compose.activity.doers.begin(act) { rated += act } }
        }

        for (code in listOf(KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_4)) press(code)
        press(KeyEvent.KEYCODE_NUMPAD_2, KeyEvent.META_NUM_LOCK_ON)

        compose.onNode(field).assertTextContains("1 42")
        assertEquals(emptyList<Act>(), rated)
    }

    @Test
    fun `Ctrl+F opens the search, and pressed again goes back to its field with what was typed`() {
        press(KeyEvent.KEYCODE_F, CTRL)
        compose.onNode(field).assertIsFocused().performTextInput("트리")
        press(KeyEvent.KEYCODE_ESCAPE)
        compose.onNode(field).assertIsNotFocused()

        press(KeyEvent.KEYCODE_F, CTRL)

        compose.onNode(field).assertIsFocused().assertTextContains("트리")
    }

    @Test
    fun `Esc leaves the text field first, and then what is open as Back does`() {
        press(KeyEvent.KEYCODE_6, CTRL)
        openSearch()
        compose.onNode(field).performTextInput("트리")

        press(KeyEvent.KEYCODE_ESCAPE)
        compose.onNode(field).assertIsNotFocused().assertTextContains("트리")
        assertTrue(app.graph.search.searching.value)

        press(KeyEvent.KEYCODE_ESCAPE)
        assertFalse(app.graph.search.searching.value)
        assertEquals(Destination.LECTURES, compose.activity.shown)
    }

    /** Taken each time, so that no system can make a back of it, which would leave the app. */
    @Test
    fun `Esc with nothing open leaves the app as it is, and is taken`() {
        repeat(3) { assertTrue(press(KeyEvent.KEYCODE_ESCAPE)) }

        assertFalse(compose.activity.isFinishing)
        assertEquals(Destination.HOME, compose.activity.shown)
    }

    @Test
    fun `a key with Alt, and Shift with Space, do nothing and are left to the system`() {
        assertFalse(press(KeyEvent.KEYCODE_4, CTRL or ALT))
        assertFalse(press(KeyEvent.KEYCODE_F, CTRL or META))
        assertFalse(press(KeyEvent.KEYCODE_ESCAPE, ALT))
        press(KeyEvent.KEYCODE_SPACE, SHIFT)

        assertEquals(Destination.HOME, compose.activity.shown)
        assertFalse(app.graph.search.searching.value)
    }
}
