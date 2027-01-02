package campuslife.android.ui

import android.view.View
import android.view.inputmethod.InputConnection
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.text.TextRange
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.keys.LocalDoers
import campuslife.android.keys.doers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** A field tells its owner each text the user made, and none that its owner made. */
@RunWith(AndroidJUnit4::class)
class DraftFieldTest {
    @get:Rule
    val compose = createComposeRule()

    private lateinit var view: View
    private lateinit var focus: FocusManager
    private var text by mutableStateOf("")
    private var shown by mutableStateOf(true)

    /** What the owner makes of a text it is told. */
    private var kept: (String) -> String = { it }
    private val told = mutableListOf<String>()

    private val field get() = compose.onNode(hasSetTextAction())

    @Composable
    private fun Form() {
        view = LocalView.current
        focus = LocalFocusManager.current
        if (!shown) return
        DraftField(text, { told += it; text = kept(it) }, label = { Text("시작") })
    }

    /** Shows [before] in the field and taps it. */
    private fun begin(before: String = "") {
        text = before
        compose.setContent { Form() }
        field.performClick()
    }

    private fun ime(act: InputConnection.() -> Unit) = compose.ime(view, act)

    private fun own(to: String) {
        compose.runOnIdle { text = to }
        compose.waitForIdle()
    }

    /** The field leaves the screen in focus, as one does whose editor closes. */
    private fun leave() {
        compose.runOnIdle { shown = false }
        compose.waitForIdle()
    }

    /** Keys with letters go to the field while it is there, and to the app as it goes, however that is. */
    @Test
    fun `the typing ends as the field leaves, as a row, in a list and with its whole screen, and as it takes no more`() {
        val doers = doers()
        val ways = listOf<@Composable (Boolean) -> Unit>(
            { there -> if (there) DraftField("", {}, label = {}) },
            { there -> LazyColumn { if (there) item { DraftField("", {}, label = {}) } } },
            { there -> key(there) { if (there) Column { Text("화면"); DraftField("", {}, label = {}) } else Text("다른 화면") } },
            { there -> DraftField("", {}, label = {}, enabled = there) },
        )
        var at by mutableStateOf(0)
        var there by mutableStateOf(true)
        compose.setContent { CompositionLocalProvider(LocalDoers provides doers) { key(at) { ways[at](there) } } }
        for (way in ways.indices) {
            there = true
            at = way
            compose.waitForIdle()
            field.performClick()
            compose.runOnIdle { assertTrue("$way", doers.typing) }

            there = false
            compose.runOnIdle { assertFalse("$way", doers.typing) }
        }
    }

    @Test
    fun `a text its owner set is not told back as the field leaves the screen`() {
        begin("09:00")
        ime { setComposingRegion(0, 5) }

        own("13:00")
        leave()

        assertEquals(emptyList<String>(), told)
        assertEquals("13:00", text)
    }

    @Test
    fun `a text its owner set is not told back as the field loses focus`() {
        begin("09:00")
        ime { setComposingRegion(0, 5) }

        own("13:00")
        compose.runOnIdle { focus.clearFocus() }
        compose.waitForIdle()

        assertEquals(emptyList<String>(), told)
    }

    @Test
    fun `a text its owner set is not told back as the cursor moves in it`() {
        begin("09:00")

        own("13:00")
        field.performTextInputSelection(TextRange(2))
        compose.waitForIdle()

        assertEquals(emptyList<String>(), told)
    }

    /** Its owner has the text, and two of a long one are more than the system keeps. */
    @Test
    fun `the cursor stays where it was as the screen is made again, and the text is not saved`() {
        val again = StateRestorationTester(compose)
        text = "보고서 초안"
        again.setContent { Form() }
        field.performTextInputSelection(TextRange(3))
        compose.waitForIdle()

        compose.runOnIdle { text = "보고서" }
        again.emulateSavedInstanceStateRestore()

        val field = field.fetchSemanticsNode().config
        assertEquals("보고서" to TextRange(3), field[SemanticsProperties.EditableText].text to field[SemanticsProperties.TextSelectionRange])
    }

    @Test
    fun `a text its owner cleared is not told back`() {
        begin()
        ime { setComposingText("보고서", 1) }

        own("")
        leave()

        assertEquals(listOf("보고서"), told)
    }

    @Test
    fun `a text its owner cut is not told back`() {
        kept = { it.take(3) }
        begin()

        ime { setComposingText("가나다라", 1) }
        leave()

        assertEquals(listOf("가나다라"), told)
        assertEquals("가나다", text)
    }

    /** The owner's text is the same before and after, so nothing but its drawing says that it answered. */
    @Test
    fun `a text its owner filtered to what it was is not told back`() {
        kept = { typed -> typed.filter(Char::isDigit) }
        begin("1")

        ime { setComposingText("a", 1) }
        leave()

        assertEquals(1, told.size)
        assertEquals("1", text)
    }

    /** The second refusal leaves the field as the first did, which is no change to draw it again for. */
    @Test
    fun `a text its owner filtered twice to what it was is not told back`() {
        kept = { typed -> typed.filter(Char::isDigit) }
        begin("1")

        repeat(2) { ime { setComposingText("a", 1) } }
        leave()

        assertEquals(2, told.size)
        assertEquals("1", text)
    }

    @Test
    fun `a cursor moved is no typing`() {
        begin("중간 보고서")

        for (at in listOf(0, 3, 6)) field.performTextInputSelection(TextRange(at))
        ime { setSelection(1, 4) }
        leave()

        assertEquals(emptyList<String>(), told)
    }

    /** Several keys in one frame: the last text of the second frame is the one drawn before it. */
    @Test
    fun `typing faster than the owner draws loses nothing`() {
        begin()

        ime {
            commitText("a", 1)
            commitText("b", 1)
            deleteSurroundingText(1, 0)
        }
        ime {
            commitText("c", 1)
            deleteSurroundingText(1, 0)
        }

        assertEquals(listOf("a", "ab", "a", "ac", "a"), told)
        assertEquals("a", text)
    }

    @Test
    fun `a Korean syllable being composed goes on over each redraw`() {
        begin("중간 ")
        field.performTextInputSelection(TextRange(3))

        for (syllable in listOf("ㅂ", "보", "복")) ime { setComposingText(syllable, 1) }
        ime {
            setComposingText("보", 1)
            finishComposingText()
            setComposingText("고", 1)
        }

        assertEquals("중간 보고", text)
        assertEquals(listOf("중간 ㅂ", "중간 보", "중간 복", "중간 보", "중간 보고"), told)
    }

    @Test
    fun `the cursor stays where it was as the window folds, and is at the end as the field opens again`() {
        val restoration = StateRestorationTester(compose)
        text = "중간 보고서"
        restoration.setContent { Form() }
        field.performTextInputSelection(TextRange(3))

        restoration.emulateSavedInstanceStateRestore()
        field.performTextInput("고사 ")
        compose.waitForIdle()
        assertEquals("중간 고사 보고서", text)

        leave()
        compose.runOnIdle { shown = true }
        field.performTextInput(" 제출")
        compose.waitForIdle()
        assertEquals("중간 고사 보고서 제출", text)
    }
}
