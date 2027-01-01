package campuslife.android.search

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.AppGraph
import campuslife.android.CampusLifeApplication
import campuslife.android.MainActivity
import campuslife.android.MainActivity.Destination
import campuslife.android.R
import campuslife.android.awaitUpkeep
import campuslife.android.goTo
import campuslife.android.ui.ITEM_SCREEN
import campuslife.android.ui.LECTURE_PAGE
import campuslife.android.ui.SEARCH_FIELD
import campuslife.android.ui.SEARCH_RESULTS
import campuslife.android.ui.DETAIL_PANE
import campuslife.android.ui.LIST_PANE
import campuslife.wire.ItemKind
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/** The search as the user has it, over every destination (#311 decision 11). */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w411dp-h960dp")
class SearchScreenTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()
    private val shelf = Shelf(app)
    private val graph get() = app.graph

    @Before
    fun open() = awaitUpkeep()

    @Test
    fun `the search opens at the top of every destination and back closes it`() = launched {
        for (destination in Destination.entries) {
            compose.goTo(destination)
            searchButton().performClick()
            compose.onNode(field).assertIsDisplayed()
            back(it)
            compose.onNode(field).assertDoesNotExist()
        }
    }

    @Test
    fun `typing shows what matches, and back returns from it to the results with the words still there`() = launched {
        offMain { shelf.task("트리 과제") }
        searchButton().performClick()
        type("트리")

        press("트리 과제")
        waitFor(hasTestTag(ITEM_SCREEN))
        compose.onNode(field).assertDoesNotExist()

        back(it)
        waitFor(hasText("트리 과제") and hasAnyAncestor(hasTestTag(SEARCH_RESULTS)))
        assertEquals("트리", graph.search.words.value)

        back(it)
        searchButton().performClick()
        assertEquals("", graph.search.words.value)
    }

    @Test
    fun `a lecture, a file, a quick note and a card open where they live`() = launched {
        offMain {
            val course = shelf.item(ItemKind.COURSE, "자료구조")
            shelf.item(ItemKind.LECTURE_SESSION, "3강 트리", fields = """{"course_id":"$course","date":{"date":"2026-03-02","tz":"Asia/Seoul"}}""")
            shelf.item(ItemKind.FLASHCARD, "트리의 뿌리", body = "맨 위")
            shelf.file("트리.txt", "파일 속의 글")
            shelf.note("트리를 물어보기")
        }
        searchButton().performClick()
        type("트리")

        press("3강 트리")
        waitFor(hasTestTag(LECTURE_PAGE))
        back(it)
        press("트리의 뿌리")
        waitFor(hasTestTag(ITEM_SCREEN))
        back(it)
        press("트리.txt")
        waitFor(hasText("파일 속의 글", substring = true))
        back(it)
        press("트리를 물어보기")
        waitFor(hasText("트리를 물어보기") and hasAnyAncestor(hasTestTag(DETAIL_PANE)))
        back(it)
        waitFor(hasTestTag(SEARCH_RESULTS))
    }

    @Test
    fun `shared words say so, and open as the whole of them`() = launched {
        offMain { shelf.shared("트리 문제" + "\n".repeat(3) + "끝 줄") }
        searchButton().performClick()
        type("트리")

        waitFor(result(app.getString(R.string.search_shared)))
        press("트리 문제")

        waitFor(hasText("끝 줄", substring = true) and hasAnyAncestor(hasTestTag(DETAIL_PANE)))
        back(it)
        waitFor(result("트리 문제"))
    }

    @Test
    @Config(qualifiers = "w750dp-h832dp")
    fun `unfolded, the results stay beside what is open`() = launched {
        offMain { shelf.task("트리 과제") }
        searchButton().performClick()
        type("트리")

        press("트리 과제")

        waitFor(hasTestTag(ITEM_SCREEN))
        compose.onNode(hasTestTag(LIST_PANE)).assertIsDisplayed()
        compose.onNode(hasText("트리 과제") and hasAnyAncestor(hasTestTag(SEARCH_RESULTS))).assertIsDisplayed()
    }

    @Test
    fun `nothing found says so, with what was looked through and what is not searched`() = launched {
        offMain { shelf.task("과제") }
        searchButton().performClick()
        waitFor(hasText(app.getString(R.string.search_not_searched)))
        type("없는말")

        waitFor(hasText(app.getString(R.string.search_none)))
        waitFor(hasText(app.getString(R.string.search_looked, 1, 0, 0, 0)))
        waitFor(hasText(app.getString(R.string.search_not_searched)))

        compose.onNode(hasContentDescription(app.getString(R.string.search_clear))).performClick()
        assertEquals("", graph.search.words.value)
    }

    @Test
    fun `Tab, Enter and Esc reach the results, open one and go back`() = launched {
        offMain { shelf.task("트리 과제") }
        searchButton().performClick()
        type("트리")

        compose.onNode(field).performKeyInput { pressKey(Key.Enter) }
        compose.onNode(result("트리 과제")).assertIsFocused()
        compose.onNode(result("트리 과제")).performKeyInput { pressKey(Key.Enter) }
        waitFor(hasTestTag(ITEM_SCREEN))

        assertLeftToTheSystem(it)
        back(it)

        compose.onNode(field).performClick()
        compose.onNode(field).performKeyInput { pressKey(Key.Tab) }
        compose.onNode(field).assertIsNotFocused()
        compose.onNode(field).performClick()
        assertLeftToTheSystem(it)
    }

    /** Android makes a back of an Esc that nothing took; no test here has the system that does it. */
    private fun assertLeftToTheSystem(scenario: ActivityScenario<MainActivity>) {
        compose.waitForIdle()
        scenario.onActivity {
            for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                assertFalse(it.dispatchKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_ESCAPE)))
            }
        }
    }

    @Test
    fun `a thing deleted for good while it is open leaves the screen`() = launched {
        var note = ""
        offMain { note = shelf.note("비밀 메모") }
        searchButton().performClick()
        type("비밀")
        press("비밀 메모")
        waitFor(hasTestTag(DETAIL_PANE))

        offMain { graph.owner.purgeCapture(note) {} }

        waitFor(hasText(app.getString(R.string.search_none)))
    }

    @Test
    fun `a file that was open is open again after the process is gone`() {
        offMain { shelf.file("트리.txt", "파일 속의 글") }
        val first = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup()
        val saved = Bundle()
        try {
            searchButton().performClick()
            type("트리")
            press("트리.txt")
            waitFor(hasText("파일 속의 글", substring = true))
            first.pause().stop()
            first.saveInstanceState(saved)
        } finally {
            first.destroy()
        }
        ReflectionHelpers.setField(app, "graph\$delegate", lazyOf(AppGraph(app)))

        val again = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup(saved)
        try {
            waitFor(hasText("파일 속의 글", substring = true))
            assertEquals("트리", graph.search.words.value)
        } finally {
            again.pause().stop().destroy()
        }
    }

    private val field = hasTestTag(SEARCH_FIELD)

    private fun searchButton() = compose.onNode(hasContentDescription(app.getString(R.string.search)))

    private fun result(text: String) = hasText(text, substring = true) and hasAnyAncestor(hasTestTag(SEARCH_RESULTS)) and
        androidx.compose.ui.test.hasClickAction()

    private fun type(words: String) {
        compose.onNode(field).performTextInput(words)
    }

    private fun press(text: String) {
        waitFor(result(text))
        compose.onNode(result(text)).performClick()
    }

    private fun back(scenario: ActivityScenario<MainActivity>) {
        compose.waitForIdle()
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    private fun waitFor(matcher: androidx.compose.ui.test.SemanticsMatcher) =
        compose.waitUntil(10_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }

    private fun launched(work: (ActivityScenario<MainActivity>) -> Unit) = ActivityScenario.launch(MainActivity::class.java).use(work)

    /** Room refuses the main thread. */
    private fun offMain(work: () -> Unit) {
        var failure: Throwable? = null
        thread { failure = runCatching(work).exceptionOrNull() }.join()
        failure?.let { throw it }
    }
}
