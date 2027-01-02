package campuslife.android.keys

import android.view.KeyEvent
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.requestFocus
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import campuslife.android.MainActivity
import campuslife.android.MainActivity.Destination
import campuslife.android.R
import campuslife.android.goTo
import campuslife.android.ui.SHORTCUT_SAID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers

/** The user changes the keys in "설정" (#310 decision 13), by keys alone and by touch alone. */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = UNFOLDED_WITH_KEYBOARD, shadows = [WritingKeys::class])
class ChangeKeysScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val rig = KeysRig(compose)
    private val shortcuts get() = rig.graph.shortcuts
    private val j = KeyChord(KeyEvent.KEYCODE_J, ctrl = true)
    private val k = KeyChord(KeyEvent.KEYCODE_K, ctrl = true)
    private val s = Act.SAVE.defaults.single()

    private fun words(text: Int, vararg with: Any) = rig.app.getString(text, *with)

    private fun row(act: Act) = hasText(words(act.label)) and hasClickAction()

    private fun inDialog(what: SemanticsMatcher) = what and hasAnyAncestor(isDialog())

    private fun button(text: Int) = inDialog(rig.button(text))

    private fun chip(key: KeyChord) = inDialog(hasText(key.name) and hasClickAction())

    private val store = button(R.string.item_save)
    private val giveUp = button(R.string.item_cancel)

    private fun keys(act: Act) = shortcuts.table.value.keysOf(act)

    @Before
    fun openList() {
        compose.goTo(Destination.SETTINGS)
        rig.on(rig.button(R.string.keyboard_shortcuts_show)).performScrollTo().performClick()
    }

    private fun open(act: Act) {
        rig.on(row(act)).performScrollTo().performClick()
        rig.on(giveUp)
    }

    /** In the window that has the keyboard, which the dialog is. */
    private fun press(code: Int, meta: Int = 0, repeat: Int = 0): Boolean {
        compose.waitForIdle()
        return compose.runOnIdle { ShadowDialog.getLatestDialog().press(code, meta, repeat) }.also { compose.waitForIdle() }
    }

    private fun said(): List<String> = compose.onNode(hasTestTag(SHORTCUT_SAID)).fetchSemanticsNode().config[SemanticsProperties.Text].map { it.text }

    private fun isOpen(): Boolean = compose.onAllNodes(isDialog()).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun `by keys alone a line is opened, a key pressed and stored, and it does its act at once`() {
        rig.untouched()
        rig.on(row(Act.SEARCH)).performScrollTo().requestFocus().assertIsFocused()
        rig.press(KeyEvent.KEYCODE_ENTER)
        rig.on(giveUp)

        assertTrue(press(j.code, CTRL))
        rig.on(store).assertIsFocused()
        assertTrue(press(KeyEvent.KEYCODE_ENTER))

        assertFalse(isOpen())
        assertEquals(listOf(j), keys(Act.SEARCH))
        rig.on(row(Act.SEARCH) and hasText("Ctrl+J")).assertExists()
        assertFalse(rig.press(KeyEvent.KEYCODE_F, CTRL))
        assertTrue(rig.press(j.code, CTRL))
        assertTrue(rig.graph.search.searching.value)
        assertEquals(mapOf("SEARCH" to "ctrl+38"), rig.app.getSharedPreferences("shortcuts", 0).all)
    }

    @Test
    fun `while a key is asked for no key does an act, in the window nor in the dialog`() {
        val done = mutableListOf<Act>()
        open(Act.SAVE)
        compose.runOnIdle { for (act in Act.entries) compose.activity.doers.begin(act) { done += act } }

        for (act in Act.entries.filter { !it.isFixed }) for (key in act.defaults) {
            val meta = if (key.ctrl) CTRL else 0
            compose.runOnIdle { compose.activity.press(key.code, meta) }
            press(key.code, meta)
            press(key.code, meta, repeat = 2)
        }

        assertEquals(emptyList<Act>(), done)
        assertTrue(isOpen())
        assertEquals(Destination.SETTINGS, compose.activity.shown)
        rig.on(giveUp).performClick()
        compose.runOnIdle { compose.activity.press(KeyEvent.KEYCODE_F, CTRL) }
        assertEquals("and after it they do", listOf(Act.SEARCH), done)
    }

    @Test
    fun `Esc gives up what was chosen, and Tab and Enter reach what stores it and what gives it up`() {
        open(Act.SAVE)
        press(j.code, CTRL)
        assertTrue(press(KeyEvent.KEYCODE_ESCAPE))
        assertFalse(isOpen())
        assertEquals(listOf(s), keys(Act.SAVE))

        for ((button, after) in listOf(giveUp to listOf(s), store to listOf(j))) {
            open(Act.SAVE)
            press(j.code, CTRL)
            var presses = 0
            while (compose.onAllNodes(button and isFocused()).fetchSemanticsNodes().isEmpty()) {
                check(presses++ < 12) { "no Tab reaches it" }
                press(KeyEvent.KEYCODE_TAB, if (presses % 7 == 0) SHIFT else 0)
            }
            press(KeyEvent.KEYCODE_ENTER)
            assertFalse(isOpen())
            assertEquals(after, keys(Act.SAVE))
        }
    }

    @Test
    fun `while a key is asked for the arrows go through the dialog, and Back leaves it`() {
        open(Act.SAVE)
        press(j.code, CTRL)
        rig.on(store).assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        rig.on(giveUp).assertIsFocused()
        assertFalse("the phone's own", press(KeyEvent.KEYCODE_VOLUME_UP))
        assertEquals(listOf(words(R.string.key_now, "Ctrl+J")), said())

        press(KeyEvent.KEYCODE_BACK)

        assertFalse(isOpen())
        assertEquals(listOf(s), keys(Act.SAVE))
    }

    @Test
    fun `the key it has is told to be its own, in its place too`() {
        open(Act.SAVE)

        press(s.code, CTRL)

        assertEquals(listOf(words(R.string.key_now, "Ctrl+S"), words(R.string.key_already, "Ctrl+S")), said())
        rig.on(store).assertIsNotEnabled()
    }

    /** A key is the act's once it is stored, and the question is whether to. */
    @Test
    fun `a key pressed again before it is stored is not said to be the act's already`() {
        open(Act.SAVE)
        press(KeyEvent.KEYCODE_F, CTRL)
        val asked = said()
        press(KeyEvent.KEYCODE_F, CTRL)
        assertEquals(asked, said())

        press(KeyEvent.KEYCODE_J, CTRL)
        press(KeyEvent.KEYCODE_J, CTRL)
        assertEquals(listOf(words(R.string.key_now, "Ctrl+J")), said())
    }

    @Test
    fun `a key of another act moves once that is stored, and what that act has left is told before`() {
        open(Act.SAVE)
        press(KeyEvent.KEYCODE_F, CTRL)
        assertEquals(
            listOf(
                words(R.string.key_now, "Ctrl+F"),
                words(R.string.key_of_another, "Ctrl+F", words(Act.SEARCH.label)),
                words(R.string.key_other_none, words(Act.SEARCH.label)),
            ),
            said(),
        )
        press(KeyEvent.KEYCODE_LEFT_BRACKET, CTRL)
        assertEquals(words(R.string.key_other_left, words(Act.PAGE_PREVIOUS.label), "Ctrl+PageUp, PageUp"), said().last())
        press(KeyEvent.KEYCODE_F, CTRL)
        assertEquals(Act.SEARCH.defaults, keys(Act.SEARCH))

        rig.on(store).performClick()

        rig.until { !isOpen() }
        assertEquals(Act.SEARCH.defaults to emptyList<KeyChord>(), keys(Act.SAVE) to keys(Act.SEARCH))
        rig.on(row(Act.SEARCH) and hasText(words(R.string.keyboard_shortcuts_none))).assertExists()
    }

    @Test
    fun `a key that may not be chosen is told with why, and the one before stays`() {
        open(Act.SAVE)
        press(j.code, CTRL)
        val cases = listOf(
            (KeyEvent.KEYCODE_J to ALT) to "Alt+J" to Refusal.ALT_OR_COMMAND,
            (KeyEvent.KEYCODE_C to CTRL) to "Ctrl+C" to Refusal.FOR_TEXT,
            (KeyEvent.KEYCODE_SPACE to SHIFT) to "Shift+Space" to Refusal.LANGUAGE,
            (KeyEvent.KEYCODE_ENTER to CTRL) to "Ctrl+Enter" to Refusal.MOVES,
            (KeyEvent.KEYCODE_PAGE_DOWN to 0) to "PageDown" to Refusal.PAGES_ONLY,
            (KeyEvent.KEYCODE_J to 0) to "J" to Refusal.NEEDS_CTRL,
        )
        for ((pressed, why) in cases) {
            val (key, name) = pressed
            assertTrue(name, press(key.first, key.second))
            assertEquals(listOf(words(R.string.key_now, "Ctrl+J"), words(R.string.key_refused, name, words(why.why))), said())
        }
        assertEquals(listOf(s), keys(Act.SAVE))
        press(k.code, CTRL)
        press(j.code, CTRL)
        for (held in listOf(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT, KeyEvent.KEYCODE_ALT_RIGHT)) press(held)
        assertEquals("what is held on the way to a key is none", listOf(words(R.string.key_now, "Ctrl+J")), said())
    }

    @Test
    fun `by touch alone a key is taken away, another place chosen, and the first values are back, of one and of all`() {
        compose.runOnUiThread { compose.activity.touchMode(true) }
        open(Act.PAGE_NEXT)
        compose.onNode(button(R.string.key_add)).assertDoesNotExist()
        rig.on(chip(Act.PAGE_NEXT.defaults[1])).performClick().assertIsSelected()
        rig.on(button(R.string.key_take_away)).performClick()
        rig.on(store).performClick()
        rig.until { !isOpen() }
        assertEquals(Act.PAGE_NEXT.defaults - Act.PAGE_NEXT.defaults[1], keys(Act.PAGE_NEXT))

        open(Act.SAVE)
        rig.on(store).assertIsNotEnabled()
        rig.on(button(R.string.key_take_away)).performClick().assertIsNotEnabled()
        assertEquals(listOf(words(R.string.key_none_left)), said())
        rig.on(store).performClick()
        rig.until { !isOpen() }
        assertEquals(emptyList<KeyChord>(), keys(Act.SAVE))

        open(Act.SAVE)
        rig.on(button(R.string.key_back)).performClick().assertIsNotEnabled()
        rig.on(store).performClick()
        rig.until { !isOpen() }
        assertEquals(listOf(s), keys(Act.SAVE))

        rig.on(rig.button(R.string.keyboard_shortcuts_all_back)).performScrollTo().performClick()
        rig.on(inDialog(hasText(words(R.string.keyboard_shortcuts_all_back_ask)))).assertExists()
        assertEquals(2, keys(Act.PAGE_NEXT).size)
        rig.on(button(R.string.key_back)).performClick()
        rig.until { !isOpen() }
        for (act in Act.entries) assertEquals("$act", act.defaults, keys(act))
        compose.onNode(rig.button(R.string.keyboard_shortcuts_all_back)).assertDoesNotExist()
    }

    /** In a window where nothing has the focus no key is heard. */
    @Test
    fun `a key is heard after a touch, and as the button that had the focus goes off`() {
        // A window that opens after a touch gives the focus to nothing.
        InstrumentationRegistry.getInstrumentation().setInTouchMode(true)
        open(Act.SAVE)
        compose.runOnUiThread { ShadowDialog.getLatestDialog().window!!.decorView.touchMode(true) }
        press(j.code, CTRL)
        assertEquals(words(R.string.key_now, "Ctrl+J"), said().single())
        rig.on(store).assertIsFocused()

        rig.on(button(R.string.key_take_away)).requestFocus().assertIsFocused()
        press(KeyEvent.KEYCODE_ENTER)
        rig.on(button(R.string.key_take_away)).assertIsNotEnabled()
        press(k.code, CTRL)
        assertEquals(words(R.string.key_now, "Ctrl+K"), said().single())
    }

    @Test
    fun `a second key is added beside the first, and each is changed alone`() {
        open(Act.SAVE)
        rig.on(chip(s)).assertIsSelected()
        rig.on(button(R.string.key_add)).performClick().assertIsSelected()
        press(j.code, CTRL)
        assertEquals(words(R.string.key_now, "Ctrl+S, Ctrl+J"), said().single())
        compose.onNode(button(R.string.key_add)).assertDoesNotExist()
        press(k.code, CTRL)
        press(s.code, CTRL)
        assertEquals(listOf(words(R.string.key_now, "Ctrl+S, Ctrl+K"), words(R.string.key_already, "Ctrl+S")), said())
        rig.on(chip(s)).performClick()
        press(j.code, CTRL)
        rig.on(store).performClick()

        rig.until { !isOpen() }
        assertEquals(listOf(j, k), keys(Act.SAVE))

        // The one left takes the place of the one taken away, and the next key its own.
        open(Act.SAVE)
        rig.on(chip(k)).performClick()
        rig.on(button(R.string.key_take_away)).performClick()
        rig.on(chip(j)).assertIsSelected()
        press(s.code, CTRL)
        assertEquals(listOf(words(R.string.key_now, "Ctrl+S")), said())
    }

    @Test
    fun `a fold keeps what was chosen, and the key is asked for still`() {
        open(Act.SAVE)
        press(j.code, CTRL)

        compose.activityRule.scenario.recreate()

        rig.on(chip(j))
        press(k.code, CTRL)
        assertEquals(words(R.string.key_now, "Ctrl+K"), said().single())
        compose.runOnIdle { compose.activity.press(KeyEvent.KEYCODE_2, CTRL) }
        assertEquals(Destination.SETTINGS, compose.activity.shown)
    }

    @Test
    fun `a fold keeps the place chosen`() {
        open(Act.SAVE)
        rig.on(button(R.string.key_add)).performClick()
        press(j.code, CTRL)

        compose.activityRule.scenario.recreate()

        rig.on(chip(j)).assertIsSelected()
        press(k.code, CTRL)
        assertEquals(listOf(words(R.string.key_now, "Ctrl+S, Ctrl+K")), said())
    }

    /** The app with keys that are stored only while this [holds]. */
    private fun storedWhile(holds: () -> Boolean) {
        ReflectionHelpers.setField(rig.graph, "shortcuts\$delegate", lazyOf(Shortcuts { holds() }))
        compose.activityRule.scenario.recreate()
    }

    @Test
    fun `what all back could not store is told until it is tried again or anything is stored`() {
        var isFull = false
        val told = hasText(words(R.string.keyboard_shortcuts_not_stored))
        val allBack = rig.button(R.string.keyboard_shortcuts_all_back)
        storedWhile { !isFull }
        rig.does { shortcuts.change(Act.SAVE, listOf(j)) }
        fun fail() {
            isFull = true
            rig.on(allBack).performScrollTo().performClick()
            rig.on(button(R.string.key_back)).performClick()
            rig.until { !isOpen() }
            rig.on(told).assertExists()
            assertEquals(listOf(j), keys(Act.SAVE))
        }

        fail()
        rig.on(allBack).performScrollTo().performClick()
        compose.onNode(told).assertDoesNotExist()
        rig.on(giveUp).performClick()

        fail()
        isFull = false
        open(Act.SEARCH)
        press(k.code, CTRL)
        rig.on(store).performClick()
        rig.until { !isOpen() }
        assertEquals(listOf(k), keys(Act.SEARCH))
        compose.onNode(told).assertDoesNotExist()
    }

    @Test
    fun `what could not be stored is told, and the keys are as before`() {
        storedWhile { false }
        open(Act.SAVE)
        press(j.code, CTRL)

        rig.on(store).performClick()

        assertEquals(words(R.string.keyboard_shortcuts_not_stored), said().last())
        rig.on(store).assertIsEnabled()
        assertEquals(listOf(s), keys(Act.SAVE))
        press(k.code, CTRL)
        assertEquals("and no longer than until the next key", listOf(words(R.string.key_now, "Ctrl+K")), said())
    }

    @Test
    fun `a screen reader is told what a press on a line does, and each change as it comes`() {
        val does = compose.onNode(row(Act.SAVE)).fetchSemanticsNode().config[SemanticsActions.OnClick]
        assertEquals(words(R.string.keyboard_shortcuts_change), does.label)
        compose.onNode(row(Act.BACK)).assertDoesNotExist()
        rig.on(hasText(words(Act.BACK.label)) and hasText("Esc")).assertExists()
        open(Act.SAVE)
        assertEquals(LiveRegionMode.Polite, compose.onNode(hasTestTag(SHORTCUT_SAID)).fetchSemanticsNode().config[SemanticsProperties.LiveRegion])
        rig.on(inDialog(hasText(words(R.string.key_never_comes)))).assertExists()
    }

    @Test
    @Config(qualifiers = "w411dp-h960dp-keyshidden-nokeys")
    fun `without a keyboard it says so, and what a touch can do is done`() {
        open(Act.SAVE)
        rig.on(inDialog(hasText(words(R.string.key_press_no_keyboard)))).assertExists()
        compose.onNode(hasText(words(R.string.key_never_comes))).assertDoesNotExist()
        rig.on(button(R.string.key_take_away)).performClick()
        rig.on(store).performClick()
        rig.until { !isOpen() }
        assertEquals(emptyList<KeyChord>(), keys(Act.SAVE))
    }
}
