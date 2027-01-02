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
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextReplacement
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
import campuslife.android.data.CachedRow
import campuslife.android.goTo
import campuslife.android.keys.press
import campuslife.android.ui.DETAIL_PANE
import campuslife.android.ui.ITEM_SCREEN
import campuslife.android.ui.LECTURE_PAGE
import campuslife.android.ui.LIST_PANE
import campuslife.android.ui.SEARCH_RESULTS
import campuslife.android.ui.SearchModel
import campuslife.wire.ItemKind
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
    private val rig = SearchRig(compose, app)
    private val graph get() = app.graph

    @Before
    fun open() = awaitUpkeep()

    @Test
    fun `the search opens at the top of every destination and back closes it`() = rig.launched {
        for (destination in Destination.entries) {
            compose.goTo(destination)
            rig.searchButton().performClick()
            compose.onNode(rig.field).assertIsDisplayed()
            rig.back(it)
            compose.onNode(rig.field).assertDoesNotExist()
        }
    }

    @Test
    fun `typing shows what matches, and back returns from it to the results with the words still there`() = rig.launched {
        offMain { shelf.task("트리 과제") }
        rig.searchButton().performClick()
        rig.type("트리")

        rig.press("트리 과제")
        rig.waitFor(hasTestTag(ITEM_SCREEN))
        compose.onNode(rig.field).assertDoesNotExist()

        rig.back(it)
        rig.waitFor(hasText("트리 과제") and hasAnyAncestor(hasTestTag(SEARCH_RESULTS)))
        assertEquals("트리", graph.search.words.value)

        rig.back(it)
        rig.searchButton().performClick()
        assertEquals("", graph.search.words.value)
    }

    @Test
    fun `a lecture, a file, a quick note and a card open where they live`() = rig.launched {
        offMain {
            val course = shelf.item(ItemKind.COURSE, "자료구조")
            shelf.item(ItemKind.LECTURE_SESSION, "3강 트리", fields = """{"course_id":"$course","date":{"date":"2026-03-02","tz":"Asia/Seoul"}}""")
            shelf.item(ItemKind.FLASHCARD, "트리의 뿌리", body = "맨 위")
            shelf.file("트리.txt", "파일 속의 글")
            shelf.note("트리를 물어보기")
        }
        rig.searchButton().performClick()
        rig.type("트리")

        rig.press("3강 트리")
        rig.waitFor(hasTestTag(LECTURE_PAGE))
        rig.back(it)
        rig.press("트리의 뿌리")
        rig.waitFor(hasTestTag(ITEM_SCREEN))
        rig.back(it)
        rig.press("트리.txt")
        rig.waitFor(hasText("파일 속의 글", substring = true))
        rig.back(it)
        rig.press("트리를 물어보기")
        rig.waitFor(hasText("트리를 물어보기") and hasAnyAncestor(hasTestTag(DETAIL_PANE)))
        rig.back(it)
        rig.waitFor(hasTestTag(SEARCH_RESULTS))
    }

    @Test
    fun `shared words say so, and open as the whole of them`() = rig.launched {
        offMain { shelf.shared("트리 문제" + "\n".repeat(3) + "끝 줄") }
        rig.searchButton().performClick()
        rig.type("트리")

        rig.waitFor(rig.result(app.getString(R.string.search_shared)))
        rig.press("트리 문제")

        rig.waitFor(hasText("끝 줄", substring = true) and hasAnyAncestor(hasTestTag(DETAIL_PANE)))
        rig.back(it)
        rig.waitFor(rig.result("트리 문제"))
    }

    @Test
    @Config(qualifiers = "w750dp-h832dp")
    fun `unfolded, the results stay beside what is open`() = rig.launched {
        offMain { shelf.task("트리 과제") }
        rig.searchButton().performClick()
        rig.type("트리")

        rig.press("트리 과제")

        rig.waitFor(hasTestTag(ITEM_SCREEN))
        compose.onNode(hasTestTag(LIST_PANE)).assertIsDisplayed()
        compose.onNode(hasText("트리 과제") and hasAnyAncestor(hasTestTag(SEARCH_RESULTS))).assertIsDisplayed()
    }

    @Test
    fun `nothing found says so, with what was looked through and what is not searched`() = rig.launched {
        offMain { shelf.task("과제") }
        rig.searchButton().performClick()
        rig.waitFor(hasText(app.getString(R.string.search_not_searched)))
        rig.type("없는말")

        rig.waitFor(hasText(app.getString(R.string.search_none)))
        rig.waitFor(hasText(app.getString(R.string.search_looked, 1, 0, 0, 0)))
        rig.waitFor(hasText(app.getString(R.string.search_not_searched)))

        compose.onNode(hasContentDescription(app.getString(R.string.search_clear))).performClick()
        assertEquals("", graph.search.words.value)
    }

    @Test
    fun `Tab, Enter and Esc reach the results, open one and go back`() = rig.launched {
        offMain { shelf.task("트리 과제") }
        rig.searchButton().performClick()
        rig.type("트리")

        compose.onNode(rig.field).performKeyInput { pressKey(Key.Enter) }
        compose.onNode(rig.result("트리 과제")).assertIsFocused()
        compose.onNode(rig.result("트리 과제")).performKeyInput { pressKey(Key.Enter) }
        rig.waitFor(hasTestTag(ITEM_SCREEN))

        esc(it)
        compose.onNode(hasTestTag(ITEM_SCREEN)).assertDoesNotExist()

        compose.onNode(rig.field).performClick()
        compose.onNode(rig.field).performKeyInput { pressKey(Key.Tab) }
        compose.onNode(rig.field).assertIsNotFocused()
        compose.onNode(rig.field).performClick()
        esc(it)
        compose.onNode(rig.field).assertIsNotFocused()
        esc(it)
        compose.onNode(rig.field).assertDoesNotExist()
    }

    /** Android makes a back of an Esc that nothing took, which would leave the app once nothing is open: the app takes each (#310). */
    private fun esc(scenario: ActivityScenario<MainActivity>) {
        compose.waitForIdle()
        scenario.onActivity { assertTrue(it.press(KeyEvent.KEYCODE_ESCAPE)) }
        compose.waitForIdle()
    }

    @Test
    fun `a thing deleted for good while it is open leaves the screen`() = rig.launched {
        var note = ""
        offMain { note = shelf.note("비밀 메모") }
        rig.searchButton().performClick()
        rig.type("비밀")
        rig.press("비밀 메모")
        rig.waitFor(hasTestTag(DETAIL_PANE))

        offMain { graph.owner.purgeCapture(note) {} }

        rig.waitFor(hasText(app.getString(R.string.search_none)))
    }

    @Test
    fun `a file that was open is open again after the process is gone`() {
        offMain { shelf.file("트리.txt", "파일 속의 글") }
        val first = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup()
        val saved = Bundle()
        try {
            rig.searchButton().performClick()
            rig.type("트리")
            rig.press("트리.txt")
            rig.waitFor(hasText("파일 속의 글", substring = true))
            first.pause().stop()
            first.saveInstanceState(saved)
        } finally {
            first.destroy()
        }
        ReflectionHelpers.setField(app, "graph\$delegate", lazyOf(AppGraph(app)))

        val again = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup(saved)
        try {
            rig.waitFor(hasText("파일 속의 글", substring = true))
            assertEquals("트리", graph.search.words.value)
        } finally {
            again.pause().stop().destroy()
        }
    }

    @Test
    fun `a destination pressed below the search leaves it`() = rig.launched {
        rig.searchButton().performClick()

        compose.goTo(Destination.AGENDA)

        compose.onNode(rig.field).assertDoesNotExist()
    }

    @Test
    fun `nothing is said to be absent while shared texts are still read`() {
        val rows = listOf(CachedRow("attachment", "two", 2, """{"capture_id":"c","role":"text","blob_sha256":"${"ab".repeat(32)}"}"""))
        val read = CountDownLatch(1)
        val model = SearchModel({ flowOf(rows) }, CoroutineScope(Dispatchers.Default)) {
            read.await()
            "트리 글"
        }
        ReflectionHelpers.setField(graph, "search\$delegate", lazyOf(model))
        try {
            rig.launched {
                rig.search("트리")
                rig.until { model.found.value?.query == "트리" }
                compose.onNode(hasText(app.getString(R.string.search_reading_shared))).assertIsDisplayed()
                compose.onNode(hasText(app.getString(R.string.search_none))).assertDoesNotExist()
            }
        } finally {
            read.countDown()
        }
    }

    private val many = (0 until 60).map { "트리 %02d".format(it) }

    /** Searches for what is [many], and scrolls the results to their middle; returns the place. */
    private fun searchToTheMiddle(): Int {
        offMain { many.forEach { shelf.task(it) } }
        rig.search("트리")
        rig.waitFor(rig.result(many.first()))
        rig.scrollTo(many[30])
        return rig.place().also { assertTrue("$it", it > 0) }
    }

    @Test
    fun `back from what was opened finds the results where they were`() = rig.launched {
        val before = searchToTheMiddle()
        rig.press(many[30])
        rig.waitFor(hasTestTag(ITEM_SCREEN))

        rig.back(it)

        rig.waitFor(hasTestTag(SEARCH_RESULTS))
        assertEquals(before, rig.place())
    }

    @Test
    fun `the results stay where they were as the window folds and unfolds, with a thing open too`() = rig.launched {
        val before = searchToTheMiddle()

        rig.becomes(it, SearchRig.UNFOLDED)
        assertEquals(before, rig.place())
        rig.press(many[30])
        rig.becomes(it, SearchRig.FOLDED)
        rig.back(it)
        rig.waitFor(hasTestTag(SEARCH_RESULTS))

        assertEquals(before, rig.place())
    }

    @Test
    fun `the keyboard comes as the search opens, and not again as the window folds`() = rig.launched {
        offMain { shelf.task("트리 과제") }
        rig.search("트리")
        compose.onNode(rig.field).assertIsFocused()
        rig.waitFor(rig.result("트리 과제"))
        compose.onNode(rig.field).performImeAction()

        rig.becomes(it, SearchRig.UNFOLDED)

        compose.onNode(rig.field).assertIsNotFocused()
    }

    @Test
    fun `other words begin at the top of what they find`() = rig.launched {
        searchToTheMiddle()

        compose.onNode(rig.field).performTextReplacement("트")
        rig.until { graph.search.found.value?.query == "트" }
        compose.waitForIdle()

        assertEquals(0, rig.place())
    }

    /** They are read anew, the texts other apps shared after the rest. */
    @Test
    fun `the results stay where they are as something else is deleted for good`() = rig.launched {
        var note = ""
        offMain {
            repeat(30) { n -> shelf.shared("트리 글 $n") }
            note = shelf.note("다른 메모")
        }
        val before = searchToTheMiddle()

        offMain { graph.owner.purgeCapture(note) {} }
        graph.search.forget()
        rig.until { graph.search.found.value?.pending == false }
        compose.waitForIdle()

        assertEquals(before, rig.place())
    }

    /** What is found before the shared texts are read is too short a list for the place. */
    @Test
    fun `the results among shared texts stay where they are while those are read anew`() {
        val shared = (10 until 50).map { CachedRow("attachment", "$it", it.toLong(), """{"capture_id":"c","role":"text","blob_sha256":"${"$it".repeat(32)}"}""") }
        val note = CachedRow("capture", "note", 1, """{"created_at":"2026-03-02T00:00:00Z","user_note":"트리 메모"}""")
        var read = CountDownLatch(0)
        val model = SearchModel({ flowOf(shared + note) }, CoroutineScope(Dispatchers.Default)) {
            read.await()
            "트리 글 ${it.take(2)}"
        }
        ReflectionHelpers.setField(graph, "search\$delegate", lazyOf(model))
        try {
            rig.launched {
                rig.search("트리")
                rig.until { model.found.value?.hits?.size == 41 }
                rig.scrollTo("트리 글 30")
                val before = rig.place()
                assertTrue("$before", before > 0)

                read = CountDownLatch(1)
                model.forget()
                rig.until { model.found.value?.pending == true }
                rig.waitFor(rig.result("트리 메모"))
                read.countDown()
                rig.until { model.found.value?.pending == false }
                compose.waitForIdle()

                assertEquals(before, rig.place())
            }
        } finally {
            read.countDown()
        }
    }
}
