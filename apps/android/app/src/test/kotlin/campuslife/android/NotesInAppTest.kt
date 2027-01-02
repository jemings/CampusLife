package campuslife.android

import android.content.Context
import android.os.Bundle
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.MainActivity.Destination
import campuslife.android.search.Shelf
import campuslife.android.ui.NOTE_BODY
import campuslife.android.ui.NOTE_TITLE
import campuslife.android.ui.SEARCH_FIELD
import campuslife.wire.ItemKind
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers

/** "노트" in the app as it is held, with no keyboard: a tap to write, and nothing lost as it folds, is left or dies. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NotesInAppTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()
    private val body = hasTestTag(NOTE_BODY)
    private val new = hasText(app.getString(R.string.notes_new)) and hasClickAction()

    @Before
    fun started() {
        RuntimeEnvironment.setQualifiers(FOLDED)
        awaitUpkeep()
    }

    private fun button(text: Int) = (hasText(app.getString(text)) or hasContentDescription(app.getString(text))) and hasClickAction()

    private fun on(what: SemanticsMatcher) = compose.run {
        waitUntil(10_000) { onAllNodes(what).fetchSemanticsNodes().isNotEmpty() }
        onNode(what)
    }

    private fun until(holds: () -> Boolean) {
        compose.waitUntil(10_000, holds)
        compose.waitForIdle()
    }

    private fun <T> offMain(read: () -> T): T {
        var found: Result<T>? = null
        thread { found = runCatching(read) }.join()
        return found!!.getOrThrow()
    }

    private fun stored(): List<String> = offMain { app.graph.items.items().filter { it.kind == ItemKind.NOTE }.map { it.row["body"].toString().trim('"') } }

    private fun inApp(act: (ActivityScenario<MainActivity>) -> Unit) = ActivityScenario.launch(MainActivity::class.java).use(act)

    private fun begin(text: String) {
        compose.goTo(Destination.NOTES)
        on(new).performClick()
        on(body).assertIsFocused().performTextInput(text)
        compose.waitForIdle()
    }

    @Test
    fun `one tap makes a note and has its text take the letters, and one opened waits for a tap`() = inApp {
        begin("힙의 조건")
        assertTrue("the soft keyboard is there", shadowOf(app.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).isSoftInputVisible)
        on(button(R.string.note_close)).performClick()
        until { stored() == listOf("힙의 조건") }

        on(hasText("힙의 조건") and hasClickAction()).performClick()
        on(body).assertIsNotFocused()
        compose.onNode(body).performClick().assertIsFocused()
    }

    @Test
    fun `a fold keeps the text, the cursor and the writing`() = inApp { scenario ->
        begin("힙의 조건")
        compose.runOnIdle { app.graph.notes.open.value!!.body.edit { selection = TextRange(1) } }

        for (window in listOf(UNFOLDED, FOLDED)) {
            RuntimeEnvironment.setQualifiers(window)
            scenario.recreate()
            on(body).assertIsFocused().assertTextContains("힙의 조건")
            assertEquals(TextRange(1), compose.runOnIdle { app.graph.notes.open.value!!.body.selection })
        }
    }

    @Test
    fun `the app left stores the note, and what the process that follows opens is what was typed`() {
        val saved = Bundle()
        val first = Robolectric.buildActivity(MainActivity::class.java).setup()
        compose.waitForIdle()
        begin("힙의 조건")
        first.pause().stop().saveInstanceState(saved)
        until { stored() == listOf("힙의 조건") }
        first.destroy()
        ReflectionHelpers.setField(app, "graph\$delegate", lazyOf(AppGraph(app)))

        val again = Robolectric.buildActivity(MainActivity::class.java).setup(saved)

        on(body).assertTextContains("힙의 조건")
        assertEquals(Destination.NOTES, again.get().shown)
        again.pause().stop().destroy()
    }

    /** As of a call that comes: the app may not come back, and is not stopped yet. */
    @Test
    fun `as another app comes over this one the draft is written at once`() = inApp { scenario ->
        begin("힙의 조건")
        scenario.moveToState(Lifecycle.State.STARTED)

        assertTrue(generateSequence { Thread.sleep(5) }.take(40).any { drafts().any { "힙의 조건" in it } })
    }

    private fun drafts() = app.filesDir.resolve(AppGraph.NOTE_DRAFTS).listFiles().orEmpty().map { it.readText() }

    @Test
    fun `what is typed is above the soft keyboard in each window, with large letters too`() {
        for ((window, keyboard) in listOf(FOLDED to 360, UNFOLDED to 330, "w960dp-h411dp-land" to 200, "w411dp-h832dp" to 360)) for (letters in listOf(1f, 2f)) {
            RuntimeEnvironment.setQualifiers(window)
            RuntimeEnvironment.setFontScale(letters)
            inApp { scenario ->
                begin("첫 줄")
                scenario.keyboard(keyboard)
                compose.waitForIdle()
                on(body).performTextInput((1..60).joinToString("") { "\n$it 줄" })
                compose.waitForIdle()

                val shown = on(body).fetchSemanticsNode()
                val floor = compose.onRoot().fetchSemanticsNode().size.height - keyboard
                assertTrue("$window $letters: the text ends at ${shown.boundsInRoot.bottom}, over $floor", shown.boundsInRoot.bottom <= floor)
                assertTrue("$window $letters: ${shown.boundsInRoot} shows no line whole", shown.boundsInRoot.height >= 1.5 * 24 * letters)
                on(body).assertIsDisplayed()
                on(button(R.string.item_save)).assertExists()
                scenario.keyboard(0)
                compose.runOnIdle { app.graph.notes.close() }
                compose.waitForIdle()
            }
        }
    }

    @Test
    fun `the search finds a note and opens it to be written on, and the trash takes it and gives it back`() = inApp {
        offMain { Shelf(app).item(ItemKind.NOTE, "힙", fields = "{}") }
        on(button(R.string.search)).performClick()
        on(hasTestTag(SEARCH_FIELD)).performTextReplacement("힙")
        on(hasText("힙") and hasClickAction() and !hasSetTextAction()).performClick()
        on(body).performClick().performTextInput("더 적은 글")
        on(button(R.string.trash_throw)).performClick()
        until { app.graph.notes.open.value == null && stored().isEmpty() }

        on(button(R.string.agenda_undo)).performClick()

        until { stored() == listOf("더 적은 글") }
    }

    @Test
    fun `with no note the list says so, and a note is there by its title and how it begins`() = inApp {
        compose.goTo(Destination.NOTES)
        on(hasText(app.getString(R.string.notes_empty)))
        on(new).performClick()
        on(body).performTextInput("# 힙의 조건\n\n부모가 더 크다")
        on(hasText("힙의 조건"))
        on(button(R.string.note_close)).performClick()

        on(hasText("힙의 조건") and hasText("부모가 더 크다") and hasClickAction())
        assertFalse(compose.onAllNodes(hasText(app.getString(R.string.notes_empty))).fetchSemanticsNodes().isNotEmpty())
        on(hasText("힙의 조건") and hasClickAction()).performClick()
        on(hasTestTag(NOTE_TITLE)).performTextReplacement("3주차")
        on(button(R.string.item_save)).performClick()
        on(hasText(app.getString(R.string.note_stored)))
        assertEquals(listOf("3주차"), offMain { app.graph.items.items().map { it.title } })
    }

    private companion object {
        const val FOLDED = "w411dp-h960dp"
        const val UNFOLDED = "w832dp-h750dp-land"
    }
}
