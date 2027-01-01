package campuslife.android.ui

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.HubRows.id
import campuslife.android.R
import campuslife.android.data.Binding
import campuslife.android.data.Lectures
import campuslife.android.data.PhoneTime
import campuslife.android.data.UserData
import campuslife.android.data.memoryDatabase
import campuslife.android.data.ownerOf
import campuslife.android.lectures.Stock
import java.time.Duration
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** "강의에 묶기" in a list, over the store. */
@RunWith(AndroidJUnit4::class)
class BindsThingTest {
    @get:Rule
    val compose = createComposeRule()

    private val store = ModelStore(memoryDatabase())
    private val db get() = store.db
    private val time = PhoneTime()
    private val lectures by lazy { Lectures(db, UserData(db)) }
    private val model by lazy { BindingModel(Binding(ownerOf(db), UserData(db)), lectures.observeList(), time, store.scope()) }

    @Before
    fun put() {
        for (row in listOf(
            HubRows.course(5, "생물학"),
            HubRows.lecture(1, "월요일 강의", course = 5),
            HubRows.lecture(2, "수요일 강의", course = 5),
            HubRows.captured(10, "2026-03-02T01:00:00.000Z", "import"),
            HubRows.attachment(11, 10, "11".repeat(32), "file", "과제.pdf", "application/pdf"),
        )) db.cache().put(row)
        // In a scope the store ends before it closes; the screen goes only after.
        val stocks = lectures.observeStock().stateIn<Stock?>(store.scope(), SharingStarted.Eagerly, null)
        compose.setContent {
            val stock by stocks.collectAsState()
            Column {
                boundLine(model)?.content?.invoke()
                ThingList(stock, OnThing({}, {}, model))
            }
        }
    }

    @After
    fun close() = store.close()

    private fun text(id: Int, vararg args: Any): String = ApplicationProvider.getApplicationContext<Context>().getString(id, *args)

    private fun waitForText(text: String) = compose.waitUntil(10_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    /** Presses [button] of the row, and [choice] in what it opens. */
    private fun choose(button: Int, choice: String) {
        val named = text(button, "과제.pdf")
        compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription(named).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription(named).performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText(choice, substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(choice, substring = true).performClick()
    }

    private fun ties() = db.cache().abouts()

    @Test
    fun `a press binds it to the lecture chosen, the row says so, and right after it is taken back`() {
        choose(R.string.bind_named, "수요일 강의\n")

        waitForText(text(R.string.bind_of, "수요일 강의"))
        compose.onNodeWithText(text(R.string.bind_done, "수요일 강의")).assertIsDisplayed()
        assertEquals(listOf("attachment:${id(11)}|about|item:${id(2)}"), ties())

        compose.onNodeWithText(text(R.string.agenda_undo)).performClick()

        compose.waitUntil(10_000) { ties().isEmpty() && !model.state.value.writing }
        compose.waitForIdle()
        compose.onNodeWithText(text(R.string.agenda_undo)).assertDoesNotExist()
    }

    @Test
    fun `one bound is marked in the choice, and is loosened there`() {
        choose(R.string.bind_named, "월요일 강의\n")
        waitForText(text(R.string.bind_of, "월요일 강의"))

        compose.onNodeWithContentDescription(text(R.string.bind_change_named, "과제.pdf")).performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("월요일 강의\n", substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("월요일 강의\n", substring = true).assertIsSelected()
        compose.onNodeWithText(text(R.string.bind_none)).performClick()

        waitForText(text(R.string.bind_loosened))
        assertEquals(emptyList<String>(), ties())
    }

    /** A tie of the whole record would hold its files too. */
    @Test
    fun `words with files beside them are bound by the files, and words alone by themselves`() {
        for (row in listOf(HubRows.capture(30, "파일과 온 메모"), HubRows.attachment(31, 30, "31".repeat(32), "file", "공지.txt"), HubRows.capture(40, "글만"))) db.cache().put(row)
        waitForText("파일과 온 메모")
        waitForText("글만")

        val binds = compose.onAllNodes(hasText(text(R.string.bind))).fetchSemanticsNodes()
            .map { it.config[SemanticsProperties.ContentDescription].single() }
        assertEquals(binds.toString(), 1, binds.count { " 글 " in it })
        assertTrue(binds.toString(), text(R.string.bind_named, "공지.txt") in binds)
    }

    @Test
    fun `an undo pressed too late, as after a sleep, does nothing`() {
        choose(R.string.bind_named, "월요일 강의\n")
        waitForText(text(R.string.agenda_undo))
        time.now += Duration.ofMinutes(1)

        compose.onNodeWithText(text(R.string.agenda_undo)).performClick()

        compose.waitForIdle()
        assertEquals(1, ties().size)
    }

    @Test
    fun `a full disk is said, and nothing is bound`() {
        store.fillDisk()

        choose(R.string.bind_named, "월요일 강의\n")

        waitForText(text(R.string.bind_not_stored))
        assertEquals(emptyList<String>(), ties())
    }
}
