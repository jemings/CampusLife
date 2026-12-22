package campuslife.android

import android.graphics.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.window.layout.FoldingFeature
import androidx.window.testing.layout.FoldingFeature
import androidx.window.testing.layout.TestWindowLayoutInfo
import androidx.window.testing.layout.WindowLayoutInfoPublisherRule
import campuslife.android.MainActivity.Destination
import campuslife.android.data.CachedRow
import campuslife.android.ui.AGENDA_CREATE
import campuslife.android.ui.AGENDA_LIST
import campuslife.android.ui.CARDS_LIST
import campuslife.android.ui.CREATE_SAVE
import campuslife.android.ui.CREATE_SCREEN
import campuslife.android.ui.CREATE_TITLE
import campuslife.android.ui.DETAIL_PANE
import campuslife.android.ui.ITEM_REMINDER_TIME
import campuslife.android.ui.ITEM_SCREEN
import campuslife.android.ui.LEAST_PANE
import campuslife.android.ui.LECTURES_LIST
import campuslife.android.ui.LECTURE_MATERIALS
import campuslife.android.ui.LIST_PANE
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The app half folded as a book and as on a table (#15 decisions 1, 2 and 14); the activity is not made again for it. */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w832dp-h750dp-land")
class HingeTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @get:Rule
    val posture = WindowLayoutInfoPublisherRule()

    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()

    @Test
    fun `half folded as a book the two panes part at the hinge, and flat again each has half`() = inApp {
        for (destination in PANED) {
            folds()
            compose.goTo(destination)
            waitForPanes()
            val flat = side(LIST_PANE).right
            assertEquals("$destination", flat, side(DETAIL_PANE).left)

            folds(BOOK)
            assertEquals("$destination", 400f to 432f, side(LIST_PANE).right to side(DETAIL_PANE).left)

            // A crease in a flat screen parts nothing.
            folds(FoldingFeature(WINDOW, center = 416, state = FoldingFeature.State.FLAT, orientation = FoldingFeature.Orientation.VERTICAL))
            assertEquals("$destination", flat to flat, side(LIST_PANE).right to side(DETAIL_PANE).left)
        }
    }

    @Test
    fun `half folded as a book no destination has anything to press on the hinge`() = inApp {
        folds(BOOK)
        for (destination in Destination.entries) {
            compose.goTo(destination)
            compose.waitForIdle()
            assertHingeFree("$destination")
        }

        compose.goTo(Destination.HOME)
        compose.onNodeWithText(app.getString(R.string.home_note)).performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).assertIsDisplayed()
        assertHingeFree("the quick note")
    }

    @Test
    fun `half folded as on a table there is a bar and one pane, and what is typed goes on through every posture`() = inApp {
        compose.goTo(Destination.AGENDA)
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(AGENDA_CREATE)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(AGENDA_CREATE).performClick()
        compose.onNodeWithTag(CREATE_TITLE).performTextInput("중간 ")

        folds(BOOK)
        compose.onNodeWithTag(CREATE_TITLE).performTextInput("고사 ")
        folds(TABLE)
        compose.onAllNodes(more()).assertCountEquals(1)
        compose.onNodeWithTag(AGENDA_LIST).assertDoesNotExist()
        compose.onNodeWithTag(CREATE_SCREEN).assertIsDisplayed()
        compose.onNodeWithTag(CREATE_TITLE).performTextInput("보고서")
        folds()

        compose.onAllNodes(more()).assertCountEquals(0)
        compose.onNodeWithTag(AGENDA_LIST).assertIsDisplayed()
        assertEquals("중간 고사 보고서", app.graph.agenda.creator.form.value?.draft?.title)
    }

    @Test
    fun `half folded as on a table home is one column`() = inApp {
        compose.onAllNodes(hasScrollToNodeAction()).assertCountEquals(2)

        folds(TABLE)

        compose.onAllNodes(hasScrollToNodeAction()).assertCountEquals(1)
    }

    /** One pane on the wider side, whichever that is; what was open beside the list is there, and the list behind it. */
    @Test
    fun `a hinge that leaves a pane too narrow gives one pane beside it, with what is open`() {
        put()
        for ((center, side) in listOf(116 to (132f to 832f), 716 to (96f to 700f))) {
            inApp {
                folds()
                compose.goTo(Destination.AGENDA)
                press()
                compose.onNodeWithTag(AGENDA_LIST).assertIsDisplayed()

                folds(FoldingFeature(WINDOW, center = center, size = 32, orientation = FoldingFeature.Orientation.VERTICAL))

                compose.onNodeWithTag(ITEM_SCREEN).assertIsDisplayed()
                compose.onNodeWithTag(AGENDA_LIST).assertDoesNotExist()
                assertEquals(side, side(DETAIL_PANE).let { it.left to it.right })
                compose.onNodeWithText(app.getString(R.string.item_back)).performClick()
                compose.waitForIdle()
                compose.onNodeWithTag(AGENDA_LIST).assertIsDisplayed()
                assertEquals(side, side(LIST_PANE).let { it.left to it.right })

                compose.goTo(Destination.HOME)
                compose.waitForIdle()
                compose.onAllNodes(hasScrollToNodeAction()).assertCountEquals(1)
            }
        }
    }

    /** The least a pane is given is in dp: on a screen of twice the density 150dp are 300 pixels, and still too few. */
    @Test
    @Config(qualifiers = "w832dp-h750dp-land-xhdpi")
    fun `on a dense screen too a hinge that leaves a pane too narrow gives one pane beside it`() = inApp {
        folds()
        compose.goTo(Destination.AGENDA)
        compose.waitForIdle()
        compose.onNodeWithText(app.getString(R.string.agenda_none_open)).assertIsDisplayed()

        folds(FoldingFeature(Rect(0, 0, 1664, 1500), center = 524, size = 64, orientation = FoldingFeature.Orientation.VERTICAL))

        compose.onNodeWithText(app.getString(R.string.agenda_none_open)).assertDoesNotExist()
        assertEquals(556f to 1664f, side(LIST_PANE).let { it.left to it.right })
    }

    /** The Inbox, "수집" and "학기·과목" in the pane [LEAST_PANE] is taken from. */
    @Test
    @Config(qualifiers = "w600dp-h480dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `a pane of 204dp holds the Inbox, 수집 and 학기·과목 at a font scale of 2`() {
        RuntimeEnvironment.setFontScale(2f)
        val rows = listOf(HubRows.suggestion(1, TITLE), HubRows.capture(2, "칠판 사진"), HubRows.material(3, "1주차.pdf"), HubRows.course(5, TITLE))
        runBlocking(Dispatchers.IO) { for (row in rows) app.graph.db.cache().put(row) }
        inApp {
            folds(FoldingFeature(Rect(0, 0, 600, 480), orientation = FoldingFeature.Orientation.VERTICAL))
            for (destination in listOf(Destination.INBOX, Destination.CAPTURE, Destination.CAMPUS)) {
                compose.goTo(destination)
                waitForPanes()
                val name = if (destination == Destination.CAPTURE) "1주차.pdf" else TITLE
                compose.waitUntil(10_000) { compose.onAllNodes(hasText(name)).fetchSemanticsNodes().isNotEmpty() }
                compose.waitForIdle()
                assertEquals("$destination", 96f to 300f, side(LIST_PANE).let { it.left to it.right })
                assertUncut(LIST_PANE)
            }
        }
    }

    /** What [LEAST_PANE] is taken from: 600 wide, half folded in its middle, the rail leaves the first pane 204. */
    @Test
    @Config(qualifiers = "w600dp-h480dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `a pane of 204dp holds 할 일 and home at a font scale of 2`() {
        RuntimeEnvironment.setFontScale(2f)
        put()
        inApp {
            folds(FoldingFeature(Rect(0, 0, 600, 480), orientation = FoldingFeature.Orientation.VERTICAL))
            compose.goTo(Destination.AGENDA)
            compose.waitUntil(10_000) { app.graph.agenda.list.value?.rows?.isNotEmpty() == true }
            compose.waitForIdle()
            assertEquals(96f to 300f, side(LIST_PANE).let { it.left to it.right })
            assertUncut(LIST_PANE)

            press()
            compose.onNodeWithTag(ITEM_REMINDER_TIME).performScrollTo().assertIsDisplayed()
            assertUncut(LIST_PANE)
            compose.onNodeWithTag(AGENDA_LIST).performScrollToNode(hasTestTag(AGENDA_CREATE))
            compose.onNodeWithTag(AGENDA_CREATE).assertIsDisplayed().performClick()
            compose.onNodeWithTag(CREATE_SAVE).performScrollTo().assertIsDisplayed()

            compose.goTo(Destination.HOME)
            compose.waitForIdle()
            assertEquals(96f to 300f, side(LIST_PANE).let { it.left to it.right })
            assertUncut(LIST_PANE)
        }
    }

    @Test
    @Config(qualifiers = "w600dp-h480dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `a pane of 204dp holds 카드 복습 at a font scale of 2`() {
        RuntimeEnvironment.setFontScale(2f)
        val rows = listOf(
            HubRows.course(5, TITLE),
            HubRows.flashcard(1, TITLE, course = 5),
            HubRows.exam(6, TITLE, course = 5, startsAt = "2099-04-20T01:00:00.000Z"),
            HubRows.recall(7, 1, "again", "2026-03-02T01:00:00.000Z"),
        )
        runBlocking(Dispatchers.IO) { for (row in rows) app.graph.db.cache().put(row) }
        inApp {
            folds(FoldingFeature(Rect(0, 0, 600, 480), orientation = FoldingFeature.Orientation.VERTICAL))
            compose.goTo(Destination.CARDS)
            compose.waitUntil(10_000) { app.graph.cards.deck.value?.due?.isNotEmpty() == true }
            compose.waitForIdle()
            assertEquals(96f to 300f, side(LIST_PANE).let { it.left to it.right })
            assertUncut(LIST_PANE)
            compose.onNodeWithTag(CARDS_LIST).performScrollToNode(hasText(app.getString(R.string.cards_wrong_times, 1)))
            compose.waitForIdle()
            assertUncut(LIST_PANE)
        }
    }

    @Test
    @Config(qualifiers = "w600dp-h480dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `a pane of 204dp holds 강의 and what a lecture has at a font scale of 2`() {
        RuntimeEnvironment.setFontScale(2f)
        runBlocking(Dispatchers.IO) { LectureRows.put(app) }
        inApp {
            folds(FoldingFeature(Rect(0, 0, 600, 480), orientation = FoldingFeature.Orientation.VERTICAL))
            compose.goTo(Destination.LECTURES)
            compose.waitUntil(10_000) { app.graph.lectures.list.value?.courses?.isNotEmpty() == true }
            compose.waitForIdle()
            assertEquals(96f to 300f, side(LIST_PANE).let { it.left to it.right })
            compose.onNodeWithTag(LECTURES_LIST).performScrollToNode(hasText(LectureRows.TITLE))
            assertUncut(LIST_PANE)

            compose.onNode(hasText(LectureRows.TITLE) and hasClickAction()).performClick()
            compose.waitUntil(10_000) { app.graph.lectures.detail.value?.photos?.isNotEmpty() == true }
            compose.waitForIdle()
            for (text in listOf(LectureRows.FILE, app.getString(R.string.lectures_photo_later))) {
                compose.onNodeWithTag(LECTURE_MATERIALS).performScrollToNode(hasText(text))
                compose.waitForIdle()
                assertUncut(LIST_PANE)
            }
        }
    }

    @Test
    fun `half folded as a book a lecture has nothing to press on the hinge, its note beside a material included`() {
        runBlocking(Dispatchers.IO) { LectureRows.put(app) }
        inApp {
            folds(BOOK)
            compose.goTo(Destination.LECTURES)
            compose.waitUntil(10_000) { app.graph.lectures.list.value?.courses?.isNotEmpty() == true }
            compose.waitForIdle()
            compose.onNode(hasText(LectureRows.TITLE) and hasClickAction()).performClick()
            compose.waitUntil(10_000) { app.graph.lectures.open.value?.note != null && app.graph.lectures.detail.value?.files?.isNotEmpty() == true }
            compose.waitForIdle()
            assertHingeFree("a lecture")

            app.graph.lectures.view(app.graph.lectures.detail.value!!.files.single())
            compose.waitForIdle()
            assertHingeFree("a material beside its note")
            assertEquals(400f to 432f, side(LIST_PANE).right to side(DETAIL_PANE).left)
        }
    }

    /** No text of [pane] runs out of its place, and nothing to press there is narrower than a finger. */
    private fun assertUncut(pane: String) {
        val inPane = hasAnyAncestor(hasTestTag(pane))
        val texts = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult) and inPane, useUnmergedTree = true)
            .fetchSemanticsNodes()
            .map { node -> mutableListOf<TextLayoutResult>().also { node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(it) }.single() }
        assertTrue(texts.isNotEmpty())
        assertEquals(emptyList<String>(), texts.filter { it.multiParagraph.didExceedMaxLines || it.multiParagraph.height > it.size.height }.map { it.layoutInput.text.text })
        // What is scrolled out of sight takes no touch, and has its size.
        val narrow = compose.onAllNodes(hasClickAction() and inPane).fetchSemanticsNodes()
            .filter { (if (it.touchBoundsInRoot.isEmpty) it.size.width.toFloat() else it.touchBoundsInRoot.width) < 48f }
        assertEquals(emptyList<String>(), narrow.map { "${it.touchBoundsInRoot} ${it.config}" })
    }

    private fun put() = runBlocking(Dispatchers.IO) { app.graph.db.cache().put(CachedRow("item", ITEM, 1, ROW)) }

    private fun press() {
        compose.waitUntil(10_000) { app.graph.agenda.list.value?.rows?.isNotEmpty() == true }
        compose.waitForIdle()
        compose.onNodeWithTag(AGENDA_LIST).performScrollToNode(hasText(TITLE, substring = true))
        compose.onNode(hasText(TITLE, substring = true) and hasAnyAncestor(hasTestTag(AGENDA_LIST))).performClick()
        compose.waitForIdle()
    }

    /** The Inbox has its panes once it is read. */
    private fun waitForPanes() {
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(LIST_PANE)).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
    }

    private fun inApp(test: () -> Unit) = ActivityScenario.launch(MainActivity::class.java).use {
        compose.waitForIdle()
        test()
    }

    private fun folds(vararg folds: FoldingFeature) {
        posture.overrideWindowLayoutInfo(TestWindowLayoutInfo(folds.toList()))
        compose.waitForIdle()
    }

    private fun side(pane: String) = compose.onNodeWithTag(pane).fetchSemanticsNode().boundsInRoot

    private fun assertHingeFree(what: String) {
        val pressed = compose.onAllNodes(hasClickAction()).fetchSemanticsNodes()
        assertTrue(what, pressed.isNotEmpty())
        val over = pressed.filter { it.boundsInRoot.left < 432f && it.boundsInRoot.right > 400f }
        assertEquals(what, emptyList<String>(), over.map { "${it.boundsInRoot} ${it.config}" })
    }

    private companion object {
        /** The destinations with something beside a list. */
        val PANED = listOf(Destination.AGENDA, Destination.HOME, Destination.INBOX, Destination.CAPTURE, Destination.CAMPUS, Destination.CARDS, Destination.LECTURES)

        const val TITLE = "데이터 구조와 알고리즘 보고서"
        const val ITEM = "00000004-0000-4000-8000-000000000004"
        const val ROW = """{"id":"$ITEM","kind":"task","schema_version":1,"title":"$TITLE","fields":{"progress":"planned"},"rev":1}"""

        val WINDOW = Rect(0, 0, 832, 750)

        /** A hinge as wide as some devices have, so that it has somewhere to be free. */
        val BOOK = FoldingFeature(WINDOW, center = 416, size = 32, orientation = FoldingFeature.Orientation.VERTICAL)
        val TABLE = FoldingFeature(WINDOW, orientation = FoldingFeature.Orientation.HORIZONTAL)
    }
}
