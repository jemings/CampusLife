package campuslife.android.ui

import android.content.Context
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.R
import campuslife.android.data.CachedRow
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.Excerpt
import campuslife.android.data.ExcerptSource
import campuslife.android.data.Excerpts
import campuslife.android.data.FeedRead
import campuslife.android.data.OutboxRow
import campuslife.android.data.Recalls
import campuslife.android.data.TransferState
import campuslife.android.sync.MaterialFiles.Opened
import campuslife.android.sync.MaterialFiles.Reason
import campuslife.android.whileBusy
import campuslife.wire.CreateRecall
import campuslife.wire.MutationSerializer
import campuslife.wire.Rating
import campuslife.wire.RecallData
import campuslife.wire.wireJson
import java.time.Duration
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** What "카드 복습" shows and says, to the eye and to a screen reader, in one pane and in two (#66, #15 decisions 10 and 19). */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w832dp-h1600dp")
class CardsScreenTest {
    @get:Rule
    val compose = createComposeRule()

    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val busy = Held()
    private val opened = mutableListOf<String>()
    private lateinit var store: ModelStore
    private lateinit var rig: CardsRig
    private lateinit var model: CardsModel
    private lateinit var back: OnBackPressedDispatcher

    @Before
    fun open() {
        store = ModelStore(Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).allowMainThreadQueries().build())
        rig = CardsRig(store.db)
        model = rig.model(store.scope())
    }

    @After
    fun close() {
        busy.release()
        store.close()
    }

    @Test
    fun `the answer is not there until it is asked for, and is told as it comes`() {
        put(HubRows.flashcard(1, STACK, explanation = "마지막에 넣은 것이 먼저 나온다.", mcq = """{"choices":["선입선출","후입선출"],"answer":1}""", refs = refs(3)))
        show(ONE_PANE)
        press(begin(1))

        sees(STACK, "1. 선입선출", "2. 후입선출", format(R.string.cards_left, 1))
        val answer = format(R.string.cards_answer, 2, "후입선출")
        val hidden = listOf(answer, "마지막에 넣은 것이 먼저 나온다.", text(R.string.cards_evidence), text(R.string.cards_how))
        for (each in hidden) compose.onNodeWithText(each).assertDoesNotExist()
        for (rating in RATINGS) compose.onAllNodes(rated(rating)).fetchSemanticsNodes().let { assertTrue(it.isEmpty()) }

        press(text(R.string.cards_reveal))

        waitFor(text(R.string.cards_evidence))
        for (each in hidden) compose.onNodeWithText(each).assertExists()
        compose.onNode(hasText(answer) and hasAnyAncestor(TOLD)).assertExists()
        compose.onNodeWithText(text(R.string.cards_reveal)).assertDoesNotExist()
    }

    /** A question a student is to think about claims no answer (decision 5). */
    @Test
    fun `a card without an answer says so, and points at its evidence when it has any`() {
        put(HubRows.flashcard(1, STACK, refs = refs(3)), HubRows.flashcard(2, QUEUE))
        show(ONE_PANE)
        press(begin(2))
        press(text(R.string.cards_reveal))
        sees(text(R.string.cards_no_answer_but_evidence))
        rate(R.string.cards_good, tomorrow())

        press(text(R.string.cards_reveal))

        sees(text(R.string.cards_no_answer))
        compose.onNodeWithText(text(R.string.cards_evidence)).assertDoesNotExist()
    }

    @Test
    fun `the four answers have the names the glossary gives them`() {
        assertEquals(listOf("다시", "어려움", "보통", "쉬움"), RATINGS.map(::text))
    }

    /** Each says when the card comes next by the vectors' rule: a second pass goes 6 days, a pass before the day none. */
    @Test
    fun `each of the four answers says when the card comes next, to a screen reader too`() {
        put(HubRows.flashcard(1, STACK), HubRows.recall(50, 1, "good", "2026-03-03T01:00:00.000Z"))
        show(ONE_PANE)
        press(begin(1))
        press(text(R.string.cards_reveal))

        for ((name, next) in listOf(R.string.cards_again_rating to tomorrow(), R.string.cards_hard to "3월 10일", R.string.cards_good to "3월 10일", R.string.cards_easy to "3월 10일")) {
            compose.onNode(hasText(text(name)) and hasText(next) and hasClickAction()).assertExists()
            compose.onNodeWithContentDescription(format(R.string.cards_rate_named, text(name), next)).assertHeightIsAtLeast(48.dp).assertIsEnabled()
        }
        compose.assertTouchAreasApart()
    }

    @Test
    fun `before an exam a pass ahead of its day is said to move nothing`() {
        put(HubRows.course(10, COURSE), HubRows.flashcard(1, STACK, course = 10), HubRows.recall(50, 1, "good", "2026-03-04T00:00:00.000Z"))
        put(HubRows.exam(20, "중간고사", course = 10, startsAt = "2026-04-20T01:00:00.000Z"), HubRows.exam(21, "지난 퀴즈", course = 10, startsAt = "2026-03-01T01:00:00.000Z"))
        show(ONE_PANE)
        sees("중간고사", "4월 20일 · $COURSE", format(R.string.cards_none_due, tomorrow()))
        compose.onNodeWithText("지난 퀴즈").assertDoesNotExist()

        compose.onNodeWithContentDescription(format(R.string.cards_start_exam_named, "중간고사", 1)).performClick()
        press(text(R.string.cards_reveal))

        sees(text(R.string.cards_every_note))
        val kept = format(R.string.cards_next_kept, tomorrow())
        for (name in RATINGS.drop(1)) compose.onNodeWithContentDescription(format(R.string.cards_rate_named, text(name), kept)).assertExists()
        rate(R.string.cards_again_rating, tomorrow())
        sees(text(R.string.cards_ended), format(R.string.cards_rated, 1))
        assertEquals(listOf(Rating.AGAIN), rig.recorded().map { it.rating })
    }

    @Test
    fun `cards due, got wrong and new are told apart, and one pressed opens its item`() {
        put(HubRows.flashcard(1, STACK), HubRows.flashcard(2, QUEUE), HubRows.recall(50, 2, "again", "2026-03-02T01:00:00.000Z"), HubRows.recall(51, 2, "again", "2026-03-01T01:00:00.000Z"))
        show(TWO_PANES)

        compose.onNode(hasText(STACK) and hasText(text(R.string.cards_new))).assertExists()
        compose.onNode(hasText(QUEUE) and hasText(format(R.string.cards_due_since, "3월 3일"))).assertExists()
        compose.onNode(hasText(QUEUE) and hasText(format(R.string.cards_wrong_times, 2))).performClick()

        assertEquals(listOf(HubRows.id(2)), opened)
    }

    @Test
    fun `with nothing due the list says when there is, and with no cards where they come from`() {
        show(TWO_PANES)
        sees(text(R.string.cards_none), text(R.string.cards_none_open))

        put(HubRows.flashcard(1, STACK), HubRows.recall(50, 1, "good", "2026-03-04T00:00:00.000Z"))

        waitFor(format(R.string.cards_none_due, tomorrow()))
    }

    @Test
    fun `of a course chosen nothing is said of the cards of the others`() {
        put(HubRows.course(10, COURSE), HubRows.course(11, "선형대수"), HubRows.course(12, "이산수학"))
        put(HubRows.flashcard(1, STACK, course = 10), HubRows.recall(50, 1, "good", "2026-03-04T00:30:00.000Z"))
        put(HubRows.flashcard(2, "기저는?", course = 11), HubRows.exam(20, "중간고사", course = 12))
        rig.feed.value = FeedRead.UNKNOWN
        show(TWO_PANES)
        sees(begin(1))

        choose(COURSE)
        waitFor(format(R.string.cards_start_every, 1))
        sees(text(R.string.cards_none_due_here_of_course))
        compose.onNodeWithText(text(R.string.cards_none_due_here)).assertDoesNotExist()
        choose("이산수학")
        sees(text(R.string.cards_exam_none_here))
        compose.onNodeWithText(text(R.string.cards_none_here)).assertDoesNotExist()

        rig.feed.value = FeedRead.WHOLE
        sees(text(R.string.cards_exam_none))
        compose.onNodeWithText(text(R.string.cards_none)).assertDoesNotExist()
        choose(COURSE)
        sees(format(R.string.cards_none_due_of_course, tomorrow()))
        compose.onNodeWithText(format(R.string.cards_none_due, tomorrow())).assertDoesNotExist()
    }

    /** The day after the last one a calendar holds is none (Srs.schedule). */
    @Test
    fun `cards none of which has a day to come are said to have none, and of a course chosen, of it`() {
        put(HubRows.course(10, COURSE), HubRows.flashcard(1, STACK, course = 10), HubRows.recall(50, 1, "good", "9999-12-31T14:00:00.000Z"))
        show(TWO_PANES)
        sees(text(R.string.cards_never_due))

        choose(COURSE)

        sees(text(R.string.cards_never_due_of_course))
        compose.onNodeWithText(text(R.string.cards_never_due)).assertDoesNotExist()
    }

    private fun choose(course: String) {
        compose.onNode(hasText(course) and hasClickAction()).performClick()
        compose.waitForIdle()
    }

    /** A process that ended as the cards were read again leaves a cache that does not tell what the Hub has (D40). */
    @Test
    fun `with no cards here none are said to be only once the whole feed was read`() {
        put(HubRows.course(10, COURSE), HubRows.exam(20, "중간고사", course = 10, startsAt = "2026-04-20T01:00:00.000Z"))
        rig.feed.value = FeedRead.UNKNOWN
        show(TWO_PANES)
        sees(text(R.string.cards_none_here), text(R.string.cards_exam_none_here))
        for (none in listOf(R.string.cards_none, R.string.cards_exam_none)) compose.onNodeWithText(text(none)).assertDoesNotExist()

        rig.feed.value = FeedRead.WHOLE

        sees(text(R.string.cards_none), text(R.string.cards_exam_none))
        for (unknown in listOf(R.string.cards_none_here, R.string.cards_exam_none_here)) compose.onNodeWithText(text(unknown)).assertDoesNotExist()
    }

    @Test
    fun `with some of the cards here none are said to be due only once the whole feed was read`() {
        put(HubRows.flashcard(1, STACK), HubRows.recall(50, 1, "good", "2026-03-04T00:30:00.000Z"))
        rig.feed.value = FeedRead.UNKNOWN
        show(TWO_PANES)
        compose.onNodeWithText(format(R.string.cards_none_due, tomorrow())).assertDoesNotExist()
        sees(text(R.string.cards_none_due_here))

        rig.feed.value = FeedRead.WHOLE

        waitFor(format(R.string.cards_none_due, tomorrow()))
        compose.onNodeWithText(text(R.string.cards_none_due_here)).assertDoesNotExist()
    }

    @Test
    fun `a course chosen lists its own, and offers all of them`() {
        put(HubRows.course(10, COURSE), HubRows.course(11, "선형대수"), HubRows.flashcard(1, STACK, course = 10), HubRows.flashcard(2, "기저는?", course = 11))
        show(TWO_PANES)
        sees(begin(2))
        compose.onNodeWithText(format(R.string.cards_start_every, 1)).assertDoesNotExist()

        compose.onNode(hasText(COURSE) and hasClickAction()).performClick()

        waitFor(begin(1))
        compose.onNodeWithText("기저는?").assertDoesNotExist()
        compose.onNodeWithText(format(R.string.cards_start_every, 1)).assertIsEnabled()
    }

    @Test
    fun `two panes ask beside the list, and one in its place`() {
        put(HubRows.flashcard(1, STACK))
        show(TWO_PANES)
        press(begin(1))

        compose.onNodeWithTag(LIST_PANE).assertIsDisplayed()
        compose.onNodeWithTag(CARDS_ROUND).assertIsDisplayed()
        assertEquals(STACK, compose.onNodeWithTag(DETAIL_PANE).fetchSemanticsNode().config.getOrNull(SemanticsProperties.PaneTitle))
        compose.onNodeWithText(text(R.string.item_back)).assertDoesNotExist()
    }

    @Test
    fun `back sets a review aside in one pane, and with none open is the app's`() = backSetsAside(ONE_PANE)

    @Test
    fun `back sets a review aside beside the list, and with none open is the app's`() = backSetsAside(TWO_PANES)

    private fun backSetsAside(layout: AppLayout) {
        put(HubRows.flashcard(1, STACK), HubRows.flashcard(2, QUEUE))
        show(layout)
        assertFalse(back.hasEnabledCallbacks())
        press(begin(2))
        press(text(R.string.cards_reveal))
        rate(R.string.cards_good, tomorrow())
        press(text(R.string.cards_reveal))

        assertTrue(back.hasEnabledCallbacks())
        compose.runOnIdle { back.onBackPressed() }
        compose.waitForIdle()

        compose.onNodeWithTag(CARDS_ROUND).assertDoesNotExist()
        assertFalse(back.hasEnabledCallbacks())
        press(text(R.string.cards_resume))
        compose.onNodeWithContentDescription(format(R.string.cards_rate_named, text(R.string.cards_good), tomorrow())).assertExists()
        compose.onNode(hasText(QUEUE) and hasAnyAncestor(hasTestTag(CARDS_ROUND))).assertExists()
    }

    @Test
    fun `another review asks once before it takes the place of the one set aside`() = asksBeforeAnother(ONE_PANE) { press(begin(2)) }

    @Test
    fun `another review asks once before it takes the place of the one open beside the list`() = asksBeforeAnother(TWO_PANES) { press(begin(2)) }

    @Test
    fun `the review of a course before an exam asks too`() = asksBeforeAnother(TWO_PANES) {
        compose.onNodeWithContentDescription(format(R.string.cards_start_exam_named, "중간고사", 3)).performScrollTo().performClick()
        compose.waitForIdle()
    }

    /** [another] is pressed for as the second of three cards is asked about. */
    private fun asksBeforeAnother(layout: AppLayout, another: () -> Unit) {
        put(HubRows.course(10, COURSE), HubRows.exam(20, "중간고사", course = 10, startsAt = "2026-04-20T01:00:00.000Z"))
        put(HubRows.flashcard(1, STACK, course = 10), HubRows.flashcard(2, QUEUE, course = 10), HubRows.flashcard(3, "트리는?", course = 10))
        show(layout)
        press(begin(3))
        press(text(R.string.cards_reveal))
        rate(R.string.cards_good, tomorrow())
        if (!layout.twoPanes) compose.runOnIdle { back.onBackPressed() }
        val going = model.state.value.round
        assertEquals(HubRows.id(2), going?.card)

        another()
        sees(text(R.string.cards_quit), format(R.string.cards_quit_loses, QUEUE))
        assertEquals(going, model.state.value.round)
        answer(R.string.cards_quit_no)
        compose.onNodeWithText(text(R.string.cards_quit)).assertDoesNotExist()
        assertEquals(going, model.state.value.round)

        another()
        answer(R.string.cards_quit_yes)

        compose.onNodeWithText(text(R.string.cards_quit)).assertDoesNotExist()
        assertNotEquals(going?.id, model.state.value.round?.id)
        assertEquals(0 to true, model.state.value.let { it.round?.rated to it.open })
        assertEquals("what was answered stays", listOf(HubRows.id(1)), rig.recorded().map { it.itemId })
    }

    /** A rating on its way to the store as another review was pressed for moves the one going on. */
    @Test
    fun `the question names the card the review is at, and once that has ended the other begins`() {
        put(HubRows.flashcard(1, STACK), HubRows.flashcard(2, QUEUE))
        show(TWO_PANES)
        press(begin(2))
        val first = model.state.value.round!!.id
        press(begin(2))
        sees(format(R.string.cards_quit_loses, STACK))

        compose.runOnIdle { model.skip(HubRows.id(1)) }
        waitFor(format(R.string.cards_quit_loses, QUEUE))
        compose.runOnIdle { model.skip(HubRows.id(2)) }

        compose.waitUntil(TIMEOUT) { model.state.value.round?.id != first }
        compose.waitForIdle()
        compose.onNodeWithText(text(R.string.cards_quit)).assertDoesNotExist()
        assertEquals(HubRows.id(1) to true, model.state.value.let { it.round?.card to it.open })
    }

    @Test
    fun `asked as the cards come to be read again, it says why none begins, and asks once they are here`() {
        put(HubRows.flashcard(1, STACK), HubRows.flashcard(2, QUEUE))
        show(TWO_PANES)
        press(begin(2))
        val going = model.state.value.round
        press(begin(2))
        sees(text(R.string.cards_quit))

        rig.feed.value = FeedRead.AGAIN
        waitForInDialog(text(R.string.cards_again))
        compose.onNodeWithText(text(R.string.cards_quit_yes)).assertDoesNotExist()

        rig.feed.value = FeedRead.WHOLE
        waitFor(text(R.string.cards_quit_yes))
        assertEquals(going, model.state.value.round)
        answer(R.string.cards_quit_yes)
        assertNotEquals(going?.id, model.state.value.round?.id)
    }

    /** Another device reviewed them. */
    @Test
    fun `asked as the last card due goes, it says that there is none to begin with`() {
        put(HubRows.flashcard(1, STACK))
        show(TWO_PANES)
        press(begin(1))
        val going = model.state.value.round
        press(begin(1))
        sees(text(R.string.cards_quit))

        put(HubRows.recall(50, 1, "good", "2026-03-04T00:30:00.000Z"))
        waitForInDialog(text(R.string.cards_quit_nothing))
        answer(R.string.cards_end)

        compose.onNodeWithText(text(R.string.cards_quit_nothing)).assertDoesNotExist()
        assertEquals(going, model.state.value.round)
    }

    @Test
    @Config(qualifiers = "w412dp-h600dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `the question can be read to its end and answered, however long the card`() {
        put(HubRows.flashcard(1, "스택은? ".repeat(300)))
        show(ONE_PANE)
        press(begin(1))
        compose.runOnIdle { back.onBackPressed() }
        press(begin(1))

        waitFor(text(R.string.cards_quit_keeps))
        compose.onNodeWithText(text(R.string.cards_quit_keeps)).performScrollTo().assertIsDisplayed()
        for (button in listOf(R.string.cards_quit_yes, R.string.cards_quit_no)) compose.onNodeWithText(text(button)).assertIsDisplayed()
    }

    @Test
    fun `a review at its end is in the way of none`() {
        put(HubRows.flashcard(1, STACK), HubRows.flashcard(2, QUEUE))
        show(TWO_PANES)
        press(begin(2))
        press(text(R.string.cards_skip))
        press(text(R.string.cards_skip))
        sees(text(R.string.cards_ended))

        press(begin(2))

        compose.onNodeWithText(text(R.string.cards_quit)).assertDoesNotExist()
        sees(text(R.string.cards_reveal))
    }

    @Test
    fun `a card gone meanwhile is said to be, and the review goes on`() {
        put(HubRows.flashcard(1, STACK), HubRows.flashcard(2, QUEUE))
        show(ONE_PANE)
        press(begin(2))
        press(text(R.string.cards_reveal))
        store.db.cache().remove("item", HubRows.id(1))

        waitFor(format(R.string.cards_gone, STACK))
        for (rating in RATINGS) assertTrue(compose.onAllNodes(rated(rating)).fetchSemanticsNodes().isEmpty())
        press(text(R.string.cards_next))

        sees(QUEUE, format(R.string.cards_left, 1))
    }

    /** After a restore, or a process that ended in the middle of one, a card not here is not known to be deleted. */
    @Test
    fun `a card not here while the cards are read again is not said to be deleted`() {
        put(HubRows.flashcard(1, STACK), HubRows.flashcard(2, QUEUE))
        show(ONE_PANE)
        press(begin(2))
        rig.feed.value = FeedRead.AGAIN
        store.db.cache().clear()
        waitFor(text(R.string.cards_again))
        compose.onNodeWithText(format(R.string.cards_gone, STACK)).assertDoesNotExist()

        rig.feed.value = FeedRead.UNKNOWN
        waitFor(format(R.string.cards_not_here, STACK))

        put(HubRows.flashcard(1, STACK))
        rig.feed.value = FeedRead.WHOLE
        waitFor(text(R.string.cards_reveal))
    }

    @Test
    fun `a rating a full disk took is told, and the card is still there to be rated`() {
        put(HubRows.flashcard(1, STACK))
        show(ONE_PANE)
        press(begin(1))
        press(text(R.string.cards_reveal))
        store.fillDisk()
        rate(R.string.cards_good, tomorrow())
        waitFor(text(R.string.cards_not_stored))
        sees(STACK)

        store.freeDisk()
        rate(R.string.cards_good, tomorrow())

        waitFor(text(R.string.cards_ended))
    }

    @Test
    fun `while a rating is on its way to the store nothing takes another`() {
        put(HubRows.flashcard(1, STACK, refs = refs(3)))
        model = rig.model(store.scope(busy))
        show(ONE_PANE)
        press(begin(1))
        press(text(R.string.cards_reveal))
        waitFor(text(R.string.cards_evidence))
        val evidence = compose.onNodeWithContentDescription(format(R.string.inbox_open_page_named, 3))
        evidence.assertIsEnabled()
        rate(R.string.cards_good, tomorrow())

        compose.onNodeWithContentDescription(format(R.string.cards_rate_named, text(R.string.cards_again_rating), tomorrow())).assertIsNotEnabled()
        compose.onNodeWithText(text(R.string.cards_skip)).assertIsNotEnabled()
        evidence.assertIsNotEnabled()

        waitFor(text(R.string.cards_ended))
        assertEquals(1, rig.recorded().size)
    }

    @Test
    fun `ratings the Hub refused are told by why until read, and the card is due again`() {
        put(HubRows.flashcard(1, STACK))
        refused(1, "schema")
        refused(2, "schema")
        refused(3, "link_target_missing")
        show(TWO_PANES)
        val ahead = format(R.string.cards_refused, 2, text(R.string.cards_refused_ahead))
        val gone = format(R.string.cards_refused, 1, text(R.string.cards_refused_gone))
        sees(ahead, gone, begin(1))

        compose.onAllNodes(hasText(text(R.string.create_lost_dismiss)) and hasClickAction()).fetchSemanticsNodes().let { assertEquals(2, it.size) }
        model.dismiss(model.deck.value!!.refused.first { it.seqs.size == 2 })
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(ahead).fetchSemanticsNodes().isEmpty() }

        sees(gone)
    }

    @Test
    fun `a card whose answer the Hub refused says so where it is answered again, and why`() {
        put(HubRows.flashcard(1, STACK))
        show(ONE_PANE)
        press(begin(1))
        press(text(R.string.cards_reveal))
        val told = text(R.string.cards_answer_refused_ahead)
        compose.onNodeWithText(told).assertDoesNotExist()
        refusedHere("schema")
        waitFor(told)
        compose.onNode(hasText(told) and hasAnyAncestor(TOLD)).assertExists()

        rate(R.string.cards_good, tomorrow())

        waitFor(text(R.string.cards_ended))
        assertEquals(1, rig.recorded().size)
    }

    @Test
    fun `an answer refused for its card, gone at the Hub, is not asked for again`() {
        put(HubRows.flashcard(1, STACK))
        show(ONE_PANE)
        press(begin(1))
        press(text(R.string.cards_reveal))
        refusedHere("link_target_missing")

        waitFor(text(R.string.cards_answer_refused_gone))
        compose.onNodeWithText("다시 답하세요", substring = true).assertDoesNotExist()
    }

    @Test
    fun `an answer refused in another review is not told of on the card in this one`() {
        put(HubRows.flashcard(1, STACK))
        refused(1, "schema")
        show(ONE_PANE)
        press(begin(1))
        press(text(R.string.cards_reveal))
        waitFor(text(R.string.cards_how))

        compose.onNodeWithText(NOT_STORED, substring = true).assertDoesNotExist()
    }

    /** As a process after the one that rated has it: the page is where it was scrolled, at the buttons or anywhere. */
    @Test
    @Config(qualifiers = "w412dp-h600dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `that an answer was refused is in sight of who is at the buttons`() = refusalIsInSight("schema") { button ->
        button.performScrollTo()
    }

    @Test
    @Config(qualifiers = "w412dp-h600dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `that an answer was refused comes in sight of who is at the top`() = refusalIsInSight("link_target_missing") { button ->
        button.assertIsNotDisplayed()
    }

    private fun refusalIsInSight(reason: String, at: (button: SemanticsNodeInteraction) -> Unit) {
        put(HubRows.flashcard(1, STACK, explanation = "마지막에 넣은 것이 먼저 나온다. ".repeat(200)))
        show(ONE_PANE)
        press(begin(1))
        press(text(R.string.cards_reveal))
        at(compose.onNodeWithContentDescription(format(R.string.cards_rate_named, text(R.string.cards_good), tomorrow())))
        refusedHere(reason)

        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(NOT_STORED, substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        compose.onNodeWithText(NOT_STORED, substring = true).assertIsDisplayed()
    }

    /**
     * As a process after the one that rated has it, in which the evidence is read last: the words are there first, and what
     * comes above them is not to push them out of sight.
     */
    @Test
    @Config(qualifiers = "w412dp-h600dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `a refused answer found by the next process stays in sight as the evidence above it comes`() {
        val pages = (1..12).map { "%02x".format(it).repeat(32) }
        pages.forEachIndexed { at, blob -> put(snapshot(60 + at, blob, "https://example.invalid/$at")) }
        val locators = pages.withIndex().joinToString(",") { (at, blob) -> """{"v":1,"kind":"web_snapshot","blob":"$blob","url":"https://example.invalid/$at"}""" }
        put(HubRows.flashcard(1, STACK, explanation = "마지막에 넣은 것이 먼저 나온다. ".repeat(40), refs = """[{"key":"1","locators":[$locators]}]"""))
        restoreRefused()
        show(ONE_PANE)
        val busy = CountDownLatch(1)
        val free = CountDownLatch(1)
        val writer = thread {
            store.db.runInTransaction {
                busy.countDown()
                free.await()
            }
        }
        val read = format(R.string.inbox_snapshot, "https://example.invalid/11", "text/html", "2026-03-01 09:00")
        try {
            busy.await()
            compose.runOnIdle { model.resume() }
            waitForPart(NOT_STORED)
            compose.onNodeWithText(NOT_STORED, substring = true).assertIsDisplayed()
            compose.onNodeWithText(read).assertDoesNotExist()
        } finally {
            free.countDown()
            writer.join()
        }

        waitFor(read)

        compose.onNodeWithText(NOT_STORED, substring = true).assertIsDisplayed()
    }

    /** A screen reader is told of what changes in a live region it knows, not of the words one is drawn with. */
    @Test
    fun `a refusal known as the card is first drawn comes into a live region that is there before it`() {
        put(HubRows.flashcard(1, STACK, explanation = "마지막에 넣은 것이 먼저 나온다."))
        restoreRefused()
        show(ONE_PANE)
        val drawn = { compose.onAllNodesWithText(text(R.string.cards_how)).fetchSemanticsNodes().isNotEmpty() }
        val words = { compose.onAllNodes(hasText(NOT_STORED, substring = true) and hasAnyAncestor(TOLD)).fetchSemanticsNodes().size }
        val regions = { compose.onAllNodes(TOLD).fetchSemanticsNodes().size }
        compose.mainClock.autoAdvance = false
        compose.runOnUiThread { model.resume() }
        var frames = 0
        while (!drawn() && frames++ < 100) compose.mainClock.advanceTimeByFrame()
        assertTrue("the card is drawn", drawn())

        assertEquals(0, words())
        val before = regions()
        // Android looks for changes every 100 ms.
        compose.mainClock.advanceTimeBy(100)
        assertEquals(0, words())

        compose.mainClock.autoAdvance = true
        waitForPart(NOT_STORED)
        assertEquals(1, words())
        assertEquals(before, regions())
    }

    /** A review a process before this one had open at the first card, whose answer the Hub refused, set aside. */
    private fun restoreRefused() {
        val round = "00000000-0000-4000-8000-000000000777"
        refused(1, "schema", Recalls.recallId(round, HubRows.id(1)))
        model.restore(CardsModel.State(round = CardsModel.Round(round, null, false, HubRows.id(1), STACK, revealed = true), open = false))
    }

    private fun snapshot(at: Int, blob: String, url: String) = CachedRow(
        "artifact",
        HubRows.id(at),
        1,
        """{"artifact_type":"web_snapshot","subject_ref":"capture:${HubRows.id(90)}","id":"${HubRows.id(at)}","content_blob":"$blob",
            "created_at":"2026-03-01T00:00:00.000Z","fetched":{"final_url":"$url","media_type":"text/html"}}""",
    )

    private fun waitForPart(text: String) {
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
    }

    /** The answer given to the first card in the review going on was refused for [reason]. */
    private fun refusedHere(reason: String) = refused(1, reason, Recalls.recallId(model.state.value.round!!.id, HubRows.id(1)))

    /** Before the user reviews forty cards for nothing. */
    @Test
    fun `a phone a day ahead of the Hub is told of before a review begins, and in one`() {
        put(HubRows.flashcard(1, STACK))
        rig.hubClock.hear(rig.now - Duration.ofDays(3))
        show(ONE_PANE)
        waitFor(text(R.string.cards_phone_ahead))

        press(begin(1))

        sees(text(R.string.cards_phone_ahead), STACK)
    }

    @Test
    fun `a page a card cites opens over its review, and back returns to the card as it was`() {
        put(HubRows.flashcard(1, STACK, refs = refs(3)))
        show(ONE_PANE)
        press(begin(1))
        press(text(R.string.cards_reveal))
        waitFor(text(R.string.cards_evidence))

        compose.onNodeWithContentDescription(format(R.string.inbox_open_page_named, 3)).performScrollTo().performClick()
        waitFor("page 3")
        compose.runOnIdle { back.onBackPressed() }

        waitFor(text(R.string.cards_how))
        sees(STACK)
    }

    @Test
    fun `the excerpt of a web page a card cites shows with it`() {
        val artifact = """{"artifact_type":"%s","subject_ref":"%s","id":"%s","content_blob":"%s","created_at":"2026-03-01T00:00:00.000Z"%s}"""
        val fetched = ""","fetched":{"final_url":"https://example.invalid/notice","media_type":"text/html"}"""
        put(CachedRow("artifact", HubRows.id(60), 1, artifact.format("web_snapshot", "capture:${HubRows.id(70)}", HubRows.id(60), PAGE, fetched)))
        put(HubRows.flashcard(1, STACK, refs = """[{"key":"1","locators":[{"v":1,"kind":"web_snapshot","blob":"$PAGE","url":"https://example.invalid/notice"}]}]"""))
        show(ONE_PANE)
        press(begin(1))
        press(text(R.string.cards_reveal))

        waitFor(format(R.string.inbox_snapshot, "https://example.invalid/notice", "text/html", "2026-03-01 09:00"))
    }

    /** A button that goes away again moves what is below it (#265). */
    @Test
    fun `nothing of what a card rests on shows until what is known of it is read`() {
        put(snapshot(60, PAGE, "https://example.invalid/notice"))
        put(HubRows.flashcard(1, STACK, refs = """[{"key":"1","locators":[{"v":1,"kind":"doc_path","blob":"$PAGE","heading_path":[],"block_index":0}]}]"""))
        show(ONE_PANE)
        val open = hasContentDescription(text(R.string.inbox_open_file_named))
        // Held before the card is asked about, so that nothing of it can have been read.
        store.db.whileBusy {
            press(begin(1))
            press(text(R.string.cards_reveal))
            compose.onNodeWithText(text(R.string.cards_how)).assertExists()
            compose.onNodeWithText(text(R.string.cards_evidence)).assertDoesNotExist()
            compose.onNode(open).assertDoesNotExist()
        }

        waitFor(format(R.string.inbox_snapshot, "https://example.invalid/notice", "text/html", "2026-03-01 09:00"))
        compose.onNode(open).assertDoesNotExist()
    }

    @Test
    fun `nothing of what a card rests on is read before its answer shows`() {
        put(snapshot(60, PAGE, "https://example.invalid/notice"))
        put(HubRows.flashcard(1, STACK, refs = """[{"key":"1","locators":[{"v":1,"kind":"web_snapshot","blob":"$PAGE","url":"https://example.invalid/notice"}]}]"""))
        lateinit var place: CardPlace
        show(ONE_PANE) { rememberCardPlace(model).also { place = it } }
        fun read(): Recalls.Cited? = place.known
        press(begin(1))
        // Long enough for a read to have come.
        repeat(10) {
            runBlocking { delay(30) }
            compose.waitForIdle()
        }
        assertTrue("${read()}", read()?.snapshots.orEmpty().isEmpty())

        press(text(R.string.cards_reveal))

        compose.waitUntil(TIMEOUT) { read()?.snapshots.orEmpty().isNotEmpty() }
    }

    /** #265: what was read is remembered by what reads it alone, which the user clears. */
    @Test
    fun `an excerpt the user cleared is not there as its card is shown again`() {
        val web = WebCard()
        web.read()

        web.away {
            web.clears++
            // The Hub does not answer yet.
            web.body = flow { awaitCancellation() }
        }

        compose.onNodeWithText(EXCERPT).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.inbox_excerpt_coming)).assertExists()
    }

    @Test
    fun `a newer extraction of a page a card cites shows as coming, and the old excerpt no more`() {
        val web = WebCard()
        web.read()

        web.body = flow {
            emit(Opened.Progress(1, 10))
            awaitCancellation()
        }
        put(HubRows.artifact(62, "extraction", "blob:$PAGE", "ef".repeat(32), "2026-03-03T05:00:00.000Z"))
        // The page is read again with the cards, which a change of one brings.
        put(HubRows.flashcard(1, STACK, explanation = "다시 읽었다.", refs = web.refs))

        waitFor(text(R.string.inbox_excerpt_coming))
        compose.onNodeWithText(EXCERPT).assertDoesNotExist()
    }

    /** What did not come keeps its room until the answer, or the card is cut short under where it was scrolled. */
    @Test
    fun `an excerpt asked for again keeps saying why it did not come while its body comes`() {
        val web = WebCard()
        web.body = flowOf(Opened.Unavailable(Reason.OFFLINE))
        val why = context.getString(R.string.inbox_excerpt_unavailable, text(R.string.inbox_excerpt_reason_offline))
        press(begin(1))
        press(text(R.string.cards_reveal))
        waitFor(why)

        val asked = web.asked
        web.away {
            web.body = flow {
                emit(Opened.Progress(1, 10))
                awaitCancellation()
            }
        }
        compose.waitUntil(TIMEOUT) { web.asked > asked }
        // What the body says comes from another thread.
        repeat(10) {
            runBlocking { delay(30) }
            compose.waitForIdle()
        }

        compose.onNodeWithText(why).assertExists()
        compose.onNodeWithText(text(R.string.inbox_excerpt_coming)).assertDoesNotExist()
    }

    /** A card that rests on a web page, its excerpt from [body], shown while [showing] with its place kept (#265). */
    private inner class WebCard {
        var showing by mutableStateOf(true)
        @Volatile
        var clears = 0L
        @Volatile
        var asked = 0
        @Volatile
        var body: Flow<Opened>

        val refs = """[{"key":"1","locators":[{"v":1,"kind":"web_snapshot","blob":"$PAGE","url":"https://example.invalid/notice"}]}]"""

        init {
            val file = folder.newFile().apply { writeText(LecturesRig.body(LecturesRig.block("a", EXCERPT))) }
            body = flowOf(Opened.Ready(file))
            put(snapshot(60, PAGE, "https://example.invalid/notice"), HubRows.artifact(61, "extraction", "blob:$PAGE", "ee".repeat(32)))
            put(HubRows.flashcard(1, STACK, refs = refs))
            val excerpts = Excerpts(
                { _, _ ->
                    asked++
                    body
                },
                { clears },
            )
            show(ONE_PANE, excerpts = excerpts, showing = { showing })
        }

        /** Another tab shows, [meanwhile] happens, and this one is shown again. */
        fun away(meanwhile: () -> Unit) {
            compose.runOnIdle { showing = false }
            compose.onNodeWithTag(CARDS_ROUND).assertDoesNotExist()
            meanwhile()
            compose.runOnIdle { showing = true }
            compose.waitForIdle()
        }

        fun read() {
            press(begin(1))
            press(text(R.string.cards_reveal))
            waitFor(EXCERPT)
        }
    }

    private fun refused(at: Int, reason: String, id: String = HubRows.id(900 + at)) {
        val recall = CreateRecall(HubRows.id(800 + at), id, RecallData(HubRows.id(1), Rating.GOOD, rig.now))
        store.db.outbox().add(
            OutboxRow(
                mutationId = recall.mutationId,
                op = "create",
                entity = "recall",
                entityId = recall.id,
                body = wireJson.encodeToString(MutationSerializer, recall),
                state = TransferState.REJECTED.column,
                result = """{"mutation_id":"${recall.mutationId}","result":"rejected","reason":"$reason"}""",
            ),
        )
    }

    private fun refs(page: Int) = """[{"key":"1","locators":[{"v":1,"kind":"pdf_page","blob":"${"ab".repeat(32)}","page":$page}]}]"""

    private fun rated(name: Int) =
        SemanticsMatcher("is the answer ${text(name)}") { node ->
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it.startsWith(text(name) + ",") }
        }

    private fun rate(name: Int, next: String) {
        compose.onNodeWithContentDescription(format(R.string.cards_rate_named, text(name), next)).performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun begin(count: Int) = format(R.string.cards_start, count)

    private fun tomorrow() = text(R.string.cards_day_tomorrow)

    private fun press(text: String) {
        waitFor(text)
        compose.onNode(hasText(text) and hasClickAction()).performScrollTo().performClick()
        compose.waitForIdle()
    }

    /** Answers the question asked over the screen, which nothing scrolls. */
    private fun answer(button: Int) {
        compose.onNodeWithText(text(button)).performClick()
        compose.waitForIdle()
    }

    private fun sees(vararg texts: String) {
        for (each in texts) {
            waitFor(each)
            compose.onAllNodesWithText(each).fetchSemanticsNodes().let { assertTrue(each, it.isNotEmpty()) }
        }
    }

    private fun waitForInDialog(text: String) {
        compose.waitUntil(TIMEOUT) { compose.onAllNodes(hasText(text) and hasAnyAncestor(isDialog())).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
    }

    private fun waitFor(text: String) {
        compose.waitUntil(TIMEOUT) {
            busy.runAll()
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitForIdle()
    }

    private fun put(vararg rows: CachedRow) = rows.forEach(store.db.cache()::put)

    private fun show(
        layout: AppLayout,
        excerpts: ExcerptSource = NoExcerpts,
        showing: () -> Boolean = { true },
        place: @Composable () -> CardPlace = { rememberCardPlace(model) },
    ) {
        put(HubRows.attachment(91, 90, "ab".repeat(32), "file", "과제.pdf", "application/pdf"))
        val evidence = LecturesRig(store.db, folder.root)
        evidence.here("ab".repeat(32), "%PDF-1.7")
        val citations = evidence.cited(store.scope(), cites = { model.state.value.answered }, turns = model.answers)
        val sources = EvidenceSources(citations, excerpts, {}, {}, viewer = { viewing, modifier -> Column(modifier) { Text("page ${viewing.page + 1}") } })
        compose.setContent {
            back = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            val at = place()
            if (showing()) CardsScreen(layout, model, sources, place = at, onOpenItem = opened::add)
        }
        compose.waitUntil(TIMEOUT) {
            busy.runAll()
            model.deck.value != null
        }
        compose.waitForIdle()
    }

    private object NoExcerpts : ExcerptSource {
        override fun kept(ask: Excerpts.Ask): Excerpt? = null

        override fun of(ask: Excerpts.Ask, large: Boolean): Flow<Excerpt> = flowOf(Excerpt.None)
    }

    private fun text(id: Int): String = context.getString(id)

    private fun format(id: Int, vararg args: Any): String = context.getString(id, *args)

    private companion object {
        const val TIMEOUT = 10_000L
        const val STACK = "스택은 무엇인가?"
        const val QUEUE = "큐는 무엇인가?"
        const val COURSE = "자료구조"
        const val EXCERPT = "신청은 3월 16일까지입니다."

        /** What each reason for a refused answer says. */
        const val NOT_STORED = "저장되지 않았습니다"
        val PAGE = "cd".repeat(32)
        val RATINGS = listOf(R.string.cards_again_rating, R.string.cards_hard, R.string.cards_good, R.string.cards_easy)

        /** What a screen reader tells of as it changes. */
        val TOLD = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
    }
}
