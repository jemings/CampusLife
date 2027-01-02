package campuslife.android.keys

import android.view.KeyEvent
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onChildren
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.requestFocus
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.MainActivity
import campuslife.android.MainActivity.Destination
import campuslife.android.R
import campuslife.android.goTo
import campuslife.android.isPlace
import campuslife.android.search.SearchRig
import campuslife.android.search.Shelf
import campuslife.android.search.offMain
import campuslife.android.ui.AGENDA_LIST
import campuslife.android.ui.INBOX_LIST
import campuslife.android.ui.SEARCH_FIELD
import campuslife.android.ui.TEXT_TAG
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The keys on each screen of the app (#310): that one thing has each, and where the focus and an Esc go. */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = FOLDED_WITH_KEYBOARD, shadows = [WritingKeys::class])
open class PlaceKeysTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val rig = KeysRig(compose)
    private val graph get() = rig.graph

    /** Nothing in the app is any act's with this one; [KeysRig.press] looks whether two things have one. */
    private fun noKey() = assertFalse(rig.press(KeyEvent.KEYCODE_F5))

    @Test
    fun `every destination leaves each act to one thing, and an Esc there leaves it as it is`() {
        rig.put(HubRows.task(1, "트리 과제"), HubRows.lecture(2, "월요일 강의"), HubRows.captured(10, "2026-03-02T01:00:00.000Z"))
        for (each in Destination.entries) {
            compose.goTo(each)
            noKey()

            assertTrue(rig.press(KeyEvent.KEYCODE_ESCAPE))

            assertEquals(each, compose.activity.shown)
            assertFalse(compose.activity.isFinishing)
        }
    }

    @Test
    fun `a screen gone to by its number has the focus in it, after a touch too`() {
        rig.put(HubRows.task(1, "트리 과제"))
        compose.runOnUiThread { compose.activity.touchMode(true) }

        rig.press(KeyEvent.KEYCODE_4, CTRL)
        assertFalse(compose.activity.window.decorView.isInTouchMode)
        rig.press(KeyEvent.KEYCODE_TAB)

        compose.onNode(isFocused() and !isPlace).assertExists()
    }

    @Test
    fun `a wheel moves a list on`() {
        rig.put(*Array(60) { HubRows.task(it, "과제 $it") })
        compose.goTo(Destination.AGENDA)
        val list = rig.on(hasTestTag(AGENDA_LIST))
        fun at() = list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
        val top = at()

        list.performMouseInput {
            moveTo(center)
            scroll(5f)
        }
        compose.waitForIdle()

        assertTrue(at() > top)
    }

    @Test
    fun `Ctrl+S on a card of the Inbox makes an item of that card alone`() {
        val notes = mutableListOf<String>()
        offMain { for (at in 1..2) notes += Shelf(rig.app).note("메모 $at") }
        compose.goTo(Destination.INBOX)
        rig.on(hasTestTag(INBOX_LIST))
        rig.until { compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size == 2 }
        for ((at, note) in notes.withIndex()) rig.does { graph.inbox.type(note) { it.copy(title = "제목 $at", kind = "task") } }
        assertFalse("no card has the focus", rig.press(KeyEvent.KEYCODE_S, CTRL))

        rig.type(hasSetTextAction() and hasText("제목 1"), "!")
        assertTrue(rig.press(KeyEvent.KEYCODE_S, CTRL))

        var made = emptyList<String>()
        rig.until {
            offMain { made = graph.db.cache().rowsOf("item").map { it.data } }
            made.isNotEmpty()
        }
        assertEquals(1, made.size)
        assertTrue("$made", "!제목 1" in made.single())
    }

    @Test
    fun `a card of the Inbox with no kind is not made by Ctrl+S`() {
        var note = ""
        offMain { note = Shelf(rig.app).note("메모") }
        compose.goTo(Destination.INBOX)
        rig.until { compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size == 1 }
        rig.does { graph.inbox.type(note) { it.copy(title = "제목") } }
        rig.on(hasSetTextAction()).requestFocus()

        assertFalse(rig.press(KeyEvent.KEYCODE_S, CTRL))
    }

    /** The first lines of the text open. */
    private fun first(): String = compose.onNodeWithTag(TEXT_TAG).onChildren().onFirst().fetchSemanticsNode().config.toString()

    private fun openText(search: SearchRig) {
        offMain { Shelf(rig.app).file("트리.txt", (0 until 60).joinToString("\n") { "$it 번째 " + "가".repeat(900) }) }
        rig.press(KeyEvent.KEYCODE_F, CTRL)
        search.type("트리")
        search.press("트리.txt")
        rig.until { compose.onAllNodesWithTag(TEXT_TAG).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun `PageDown turns what is open outside a text field, and Ctrl with a bracket or with it anywhere`() {
        openText(SearchRig(compose, rig.app))
        if (compose.activity.doers.typing) rig.press(KeyEvent.KEYCODE_ESCAPE)
        val top = first()

        for ((next, back) in listOf(
            (KeyEvent.KEYCODE_PAGE_DOWN to 0) to (KeyEvent.KEYCODE_PAGE_UP to 0),
            (KeyEvent.KEYCODE_PAGE_DOWN to CTRL) to (KeyEvent.KEYCODE_PAGE_UP to CTRL),
            (KeyEvent.KEYCODE_RIGHT_BRACKET to CTRL) to (KeyEvent.KEYCODE_LEFT_BRACKET to CTRL),
        )) {
            assertTrue(rig.press(next.first, next.second))
            assertFalse("$next", first() == top)
            assertTrue(rig.press(back.first, back.second))
            assertEquals("$back", top, first())
        }
    }

    @Test
    fun `a page key held down goes on`() {
        openText(SearchRig(compose, rig.app))
        rig.press(KeyEvent.KEYCODE_RIGHT_BRACKET, CTRL)
        val one = first()
        rig.press(KeyEvent.KEYCODE_LEFT_BRACKET, CTRL)

        rig.press(KeyEvent.KEYCODE_RIGHT_BRACKET, CTRL, repeat = 5)

        assertNotEquals(one, first())
    }

    @Test
    fun `Ctrl+F from what is open goes back to the field with the words in it`() {
        openText(SearchRig(compose, rig.app))

        rig.press(KeyEvent.KEYCODE_F, CTRL)

        rig.on(hasTestTag(SEARCH_FIELD)).assertIsFocused().assertTextContains("트리")
        assertEquals("beside the results it stays open", isUnfolded, compose.onAllNodesWithTag(TEXT_TAG).fetchSemanticsNodes().isNotEmpty())
    }

    protected open val isUnfolded = false

    protected fun typingBesideText() {
        openText(SearchRig(compose, rig.app))
        rig.press(KeyEvent.KEYCODE_F, CTRL)
        val top = first()

        rig.press(KeyEvent.KEYCODE_PAGE_DOWN)
        assertEquals(top, first())
        rig.press(KeyEvent.KEYCODE_RIGHT_BRACKET, CTRL)
        assertFalse(first() == top)
        rig.press(KeyEvent.KEYCODE_PAGE_UP, CTRL)
        assertEquals(top, first())

        rig.on(hasTestTag(SEARCH_FIELD)).assertIsFocused().assertTextContains("트리")
    }

    @Test
    fun `Esc leaves what is open of the search, then the search`() {
        openText(SearchRig(compose, rig.app))

        if (compose.activity.doers.typing) rig.press(KeyEvent.KEYCODE_ESCAPE)
        rig.press(KeyEvent.KEYCODE_ESCAPE)
        compose.onNodeWithTag(TEXT_TAG).assertDoesNotExist()
        assertEquals("트리", graph.search.words.value)
        rig.on(hasTestTag(SEARCH_FIELD)).assertIsNotFocused()

        rig.press(KeyEvent.KEYCODE_ESCAPE)
        assertFalse(graph.search.searching.value)
    }
}

@Config(qualifiers = UNFOLDED_WITH_KEYBOARD, shadows = [WritingKeys::class])
class PlaceKeysUnfoldedTest : PlaceKeysTest() {
    override val isUnfolded = true

    @Test
    fun `while typing beside a text that is open only Ctrl turns it`() = typingBesideText()
}
