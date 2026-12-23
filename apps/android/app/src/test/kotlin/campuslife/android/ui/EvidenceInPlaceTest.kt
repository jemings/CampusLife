package campuslife.android.ui

import android.content.Context
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextReplacement
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.EvidenceRows
import campuslife.android.EvidenceRows.CampusText
import campuslife.android.EvidenceRows.Kind
import campuslife.android.HubRows
import campuslife.android.HubRows.id
import campuslife.android.R
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.Excerpt
import campuslife.android.data.ExcerptSource
import campuslife.android.data.Excerpts
import campuslife.android.data.FeedRead
import campuslife.android.data.Review
import campuslife.android.lectures.Playing
import java.time.ZoneId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Evidence opened over the Inbox and over a review, and closed again (#236 decisions 8, 9 and 12): what was typed and the
 * place are there as they were, nothing of it shows before the answer, and what does not open says why.
 */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w832dp-h900dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EvidenceInPlaceTest {
    @get:Rule
    val compose = createComposeRule()

    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val words = CampusText { id, args -> context.getString(id, *args) }
    private lateinit var store: ModelStore
    private lateinit var rig: LecturesRig
    private lateinit var cards: CardsModel
    private lateinit var inbox: InboxModel
    private lateinit var cited: CitedEvidence
    private lateinit var back: OnBackPressedDispatcher
    private var layout by mutableStateOf(ONE_PANE)

    /** Whether the screen is drawn, as its tab shows. */
    private var shown by mutableStateOf(true)

    @Before
    fun open() {
        store = ModelStore(Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).allowMainThreadQueries().build())
        for (row in EvidenceRows.rows) store.db.cache().put(row)
        rig = LecturesRig(store.db, folder.root)
        for ((sha256, body) in EvidenceRows.bodies) rig.here(sha256, body)
        cards = CardsRig(store.db).model(store.scope())
        inbox = InboxModel(Review(store.db, ZoneId.of("Asia/Seoul")), store.scope())
    }

    @After
    fun close() = store.close()

    @Test
    fun `what is typed on a card of the Inbox is there again after each kind of evidence was opened over it`() {
        showInbox(TWO_PANES)
        compose.onNode(hasText(text(R.string.inbox_edit)) and hasAnySibling(hasText(CITING))).performScrollTo().performClick()
        compose.onNode(hasSetTextAction() and hasText(CITING)).performTextReplacement("고친 제목")

        for (kind in EvidenceRows.kinds) {
            opensAndCloses(kind)

            compose.onNode(hasSetTextAction() and hasText("고친 제목")).assertIsDisplayed()
            assertEquals(kind.name, CITING, paneTitle())
        }
    }

    @Test
    fun `the list of the Inbox is at the card again after each kind of evidence was opened in its place`() {
        for (at in 1..30) store.db.cache().put(HubRows.suggestion(100 + at, "제안 $at", rev = 10))
        showInbox(ONE_PANE)

        for (kind in EvidenceRows.kinds) {
            compose.onNodeWithTag(INBOX_LIST).performScrollToKey(cardKey(id(1)))
            opensAndCloses(kind)

            compose.onNodeWithText(CITING).assertIsDisplayed()
        }
    }

    @Test
    fun `the card asked about and the place in it are there again after each kind of evidence was opened over it`() {
        for (window in listOf(ONE_PANE, TWO_PANES)) {
            showCards(window)
            restart()
            reveal()
            val review = cards.state.value

            for (kind in EvidenceRows.kinds) {
                button(kind).performScrollTo()
                val place = scrolled()
                assertTrue(place > 0f)
                opensAndCloses(kind)

                assertEquals(kind.name, place, scrolled())
                assertEquals(kind.name, review, cards.state.value)
                assertEquals(kind.name, FRONT, paneTitle())
            }
        }
    }

    /** #236 decision 9: to the eye, to a screen reader, or in the pane's title. */
    @Test
    fun `nothing of a card's evidence shows before its answer, whatever was open or shown before`() {
        store.db.cache().put(HubRows.flashcard(2, NEXT, refs = EvidenceRows.refs(*EvidenceRows.kinds.map { it.json }.toTypedArray())))
        showCards(ONE_PANE)
        begin()
        nothingShows()

        // Pressed for all the same, as by a press that came late.
        compose.runOnIdle { for (locator in LOCATORS) cited.cite(locator, "${cards.state.value.round!!.id}/${id(1)}") }
        nothingShows()

        away()
        nothingShows()
        assertNull(cited.evidence.material.value)

        // The next card, with the evidence of the one before open as it comes.
        for (kind in EvidenceRows.kinds) {
            restart()
            reveal()
            open(kind)
            compose.runOnIdle { cards.skip(id(1)) }
            compose.waitForIdle()
            assertEquals(NEXT, cards.state.value.round?.front)
            nothingShows()
            away()
            nothingShows()
            assertNull(rig.sounds.sounding())
        }
    }

    @Test
    fun `a review a process before had open is there again, and no evidence is`() {
        showCards(ONE_PANE)
        begin()
        reveal()
        open(EvidenceRows.kinds.first())
        val saved = cards.state.value.toBundle()

        // What the process after has: the review, and evidence models that opened nothing.
        compose.runOnIdle {
            cited.close()
            cards.restore(cardsOf(saved))
        }
        waitFor(text(R.string.cards_how))
        assertNull(cited.evidence.material.value)
        button(EvidenceRows.kinds.first()).performScrollTo().assertIsDisplayed()

        val unrevealed = cardsOf(saved).let { it.copy(round = it.round!!.copy(revealed = false)) }
        compose.runOnIdle { cards.restore(cardsOf(unrevealed.toBundle())) }
        nothingShows()
    }

    @Test
    fun `a recording stays open where it was as another tab shows, and Back closes it`() {
        showCards(ONE_PANE)
        begin()
        reveal()
        val recording = EvidenceRows.kinds.single { it.name == "녹음" }
        open(recording)
        compose.waitUntil(TIMEOUT) { cited.evidence.heard.value?.playing == Playing.Sounding }

        compose.runOnIdle { cited.hush() }
        away()

        waitFor(recording.title(words))
        waitFor(text(R.string.player_away))
        waitFor(context.getString(R.string.player_at, "00:01:10", "00:02:00"))
        assertNull(rig.sounds.sounding())
        compose.runOnIdle { back.onBackPressed() }
        waitFor(text(R.string.cards_how))
    }

    @Test
    fun `evidence that is not here says so where it was pressed, and that it is gone only of the whole feed`() {
        val gone = "ee".repeat(32)
        val cites = listOf(
            """{"v":1,"kind":"document","blob":"$gone"}""" to R.string.inbox_open_file_named,
            LecturesRig.photo(gone) to R.string.inbox_open_photo_named,
        )
        var rev = 1L
        for ((cite, named) in cites) for ((read, said) in SAID) {
            store.db.cache().put(HubRows.flashcard(1, FRONT, explanation = LONG, refs = EvidenceRows.refs(cite)))
            store.db.cache().put(HubRows.suggestion(1, CITING, evidence = "[$cite]", rev = ++rev))
            rig.feed.value = read

            showInbox(ONE_PANE)
            waitForButton(text(named))
            compose.onNodeWithContentDescription(text(named)).performScrollTo().performClick()
            waitFor(text(said))
            compose.onNodeWithContentDescription(context.getString(R.string.told_dismiss_named, text(R.string.lectures_cite_named))).performClick()
            waitForNo(text(said))

            showCards(ONE_PANE)
            restart()
            reveal()
            waitForButton(text(named))
            compose.onNodeWithContentDescription(text(named)).performScrollTo().performClick()
            waitFor(text(said))
            compose.onNodeWithText(text(said)).assertIsDisplayed()
            compose.runOnIdle { cards.skip(id(1)) }
            waitForNo(text(said))
        }
    }

    /** Pressed for before the feed was read to its end, of which the word then is (D40). */
    @Test
    fun `evidence that came with the pull is not called gone, and what did not come is`() {
        val file = EvidenceRows.kinds.single { it.name == "파일" }
        val row = EvidenceRows.rows.single { it.id == id(31) }
        for (came in listOf(true, false)) {
            store.db.cache().remove("attachment", id(31))
            rig.feed.value = FeedRead.UNKNOWN
            showInbox(ONE_PANE)
            button(file).performScrollTo().performClick()
            waitFor(text(R.string.lectures_cite_not_here))

            if (came) store.db.cache().put(row)
            compose.waitUntil(TIMEOUT) { cited.found.value?.files?.isNotEmpty() == came }
            rig.feed.value = FeedRead.WHOLE
            compose.waitUntil(TIMEOUT) { cited.found.value?.read == FeedRead.WHOLE }

            waitForNo(text(R.string.lectures_cite_not_here))
            if (!came) waitFor(text(R.string.cite_gone))
            assertEquals(if (came) 0 else 1, compose.onAllNodesWithText(text(R.string.cite_gone)).fetchSemanticsNodes().size)
        }
        store.db.cache().put(row)
        waitForNo(text(R.string.cite_gone))
        open(file)
    }

    @Test
    fun `a page and a time past the end say so, with the last page and the start`() {
        val past = listOf(LecturesRig.page(EvidenceRows.PDF, 99), LecturesRig.time(id(20), 500_000, 501_000, capture = true))
        store.db.cache().put(HubRows.suggestion(1, CITING, evidence = "[${past.joinToString(",")}]", rev = 50))
        showInbox(ONE_PANE)

        compose.onNodeWithContentDescription(context.getString(R.string.inbox_open_page_named, 99L)).performScrollTo().performClick()
        waitFor("page ${EvidenceRows.SLIDES} of ${EvidenceRows.SLIDES}")
        waitFor(context.getString(R.string.lectures_past_end, 99L))
        compose.runOnIdle { back.onBackPressed() }

        waitFor(CITING)
        compose.onNodeWithContentDescription(context.getString(R.string.inbox_play_named, "00:08:20")).performScrollTo().performClick()
        waitFor(text(R.string.player_past_end))
        assertNull(rig.sounds.sounding())
    }

    @Test
    fun `a page opens at its number, and a slide at its own when the pages are the slides`() {
        showInbox(ONE_PANE)
        for (kind in EvidenceRows.kinds.take(2)) {
            open(kind)
            waitFor("page 7 of ${EvidenceRows.SLIDES}")
            compose.runOnIdle { back.onBackPressed() }
            waitFor(CITING)
        }
    }

    @Test
    fun `evidence the Hub purged says so in the Inbox and over a review`() {
        for (show in listOf({ showInbox(ONE_PANE) }, {
            showCards(ONE_PANE)
            begin()
            reveal()
        })) {
            store.db.cache().put(EvidenceRows.rows.single { it.id == id(31) })
            show()
            open(EvidenceRows.kinds.first())

            store.db.cache().remove("attachment", id(31))

            waitFor(text(R.string.materials_purged))
            compose.runOnIdle { back.onBackPressed() }
            compose.waitUntil(TIMEOUT) { cited.evidence.material.value == null }
        }
    }

    private fun opensAndCloses(kind: Kind) {
        open(kind)
        assertEquals(kind.name, kind.title(words), paneTitle())
        compose.runOnIdle { back.onBackPressed() }
        compose.waitUntil(TIMEOUT) { cited.evidence.material.value == null }
        compose.waitForIdle()
    }

    private fun open(kind: Kind) {
        button(kind).performScrollTo().performClick()
        compose.waitUntil(TIMEOUT) { cited.evidence.material.value?.step is MaterialsModel.Step.Showing }
        waitFor(kind.title(words))
    }

    private fun button(kind: Kind) = compose.onNodeWithContentDescription(kind.button(words))

    /** Neither the evidence of a card, open or cited, nor a word on it. */
    private fun nothingShows() {
        runBlocking { withTimeout(TIMEOUT) { cited.evidence.material.first { it == null } } }
        compose.waitForIdle()
        val all = texts(compose.onRoot(useUnmergedTree = true).fetchSemanticsNode())
        for (kind in EvidenceRows.kinds) {
            assertTrue("${kind.name}: $all", kind.button(words) !in all && kind.title(words) !in all)
        }
        assertTrue("$all", text(R.string.cards_evidence) !in all)
        waitFor(text(R.string.cards_reveal))
    }

    /** All a screen reader may find, seen or not. */
    private fun texts(node: SemanticsNode): List<String> {
        val own = with(node.config) {
            getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + getOrNull(SemanticsProperties.ContentDescription).orEmpty() +
                listOfNotNull(getOrNull(SemanticsProperties.PaneTitle), getOrNull(SemanticsProperties.StateDescription))
        }
        return own + node.children.flatMap(::texts)
    }

    /** Another tab shows, and this one again. */
    private fun away() {
        for (shows in listOf(false, true)) {
            compose.runOnIdle { shown = shows }
            compose.waitForIdle()
        }
        compose.waitUntil(TIMEOUT) { cards.deck.value != null }
        compose.waitForIdle()
    }

    private fun scrolled(): Float =
        compose.onNodeWithTag(CARDS_ROUND).fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()

    private fun paneTitle(): String? = compose.onNodeWithTag(DETAIL_PANE).fetchSemanticsNode().config.getOrNull(SemanticsProperties.PaneTitle)

    private fun begin() {
        val start = context.getString(R.string.cards_start, cards.deck.value!!.due.size)
        compose.onNode(hasText(start) and hasClickAction()).performScrollTo().performClick()
        waitFor(text(R.string.cards_reveal))
    }

    /** A review from the first card. */
    private fun restart() {
        compose.runOnIdle { assertTrue(cards.start(null, every = true)) }
        waitFor(text(R.string.cards_reveal))
        assertEquals(id(1), cards.state.value.round?.card)
    }

    private fun reveal() {
        compose.onNode(hasText(text(R.string.cards_reveal)) and hasAnyAncestor(hasTestTag(CARDS_ROUND))).performScrollTo().performClick()
        waitFor(text(R.string.cards_how))
        // What the card rests on is read once its answer shows, and drawn then.
        waitFor(text(R.string.cards_evidence))
    }

    private var screen by mutableStateOf<Screen?>(null)

    private enum class Screen { INBOX, CARDS }

    private fun showInbox(layout: AppLayout) {
        cite(rig.cited(store.scope()), Screen.INBOX, layout)
        compose.waitUntil(TIMEOUT) { inbox.shown.value?.cards?.isNotEmpty() == true }
        compose.waitForIdle()
        compose.onNodeWithTag(INBOX_LIST).performScrollToKey(cardKey(id(1)))
        waitFor(CITING)
    }

    private fun showCards(layout: AppLayout) {
        cite(rig.cited(store.scope(), cites = { cards.state.value.answered }, turns = cards.answers), Screen.CARDS, layout)
        compose.waitUntil(TIMEOUT) { cards.deck.value?.due?.isNotEmpty() == true }
        compose.waitForIdle()
    }

    private fun cite(evidence: CitedEvidence, next: Screen, layout: AppLayout) {
        val first = screen == null
        if (first) {
            val all = EvidenceRows.kinds.map { it.json }.toTypedArray()
            if (store.db.cache().get("item", id(1)) == null) store.db.cache().put(HubRows.flashcard(1, FRONT, explanation = LONG, refs = EvidenceRows.refs(*all)))
            if (store.db.cache().get("suggestion", id(1)) == null) {
                store.db.cache().put(HubRows.suggestion(1, CITING, evidence = all.joinToString(",", "[", "]")))
            }
            cited = evidence
            this.layout = layout
            screen = next
            compose.setContent { Drawn() }
        } else {
            compose.runOnIdle {
                cited = evidence
                cards.close()
                this.layout = layout
                screen = null
            }
            compose.waitForIdle()
            compose.runOnIdle { screen = next }
        }
        compose.waitForIdle()
    }

    @Composable
    private fun Drawn() {
        back = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
        if (!shown) return
        val sources = EvidenceSources(cited, NoExcerpts, {}, {}, viewer = PAGES)
        when (screen) {
            Screen.INBOX -> InboxScreen(layout, inbox, sources = sources)
            Screen.CARDS -> CardsScreen(layout, cards, sources)
            null -> Unit
        }
    }

    private fun waitFor(text: String) {
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
    }

    private fun waitForButton(named: String) {
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithContentDescription(named).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
    }

    private fun waitForNo(text: String) = compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isEmpty() }

    private fun text(id: Int): String = context.getString(id)

    private object NoExcerpts : ExcerptSource {
        override fun kept(ask: Excerpts.Ask): Excerpt? = null

        override fun of(ask: Excerpts.Ask, large: Boolean): Flow<Excerpt> = flowOf(Excerpt.None)
    }

    private companion object {
        const val TIMEOUT = 10_000L
        const val CITING = "근거 있는 제안"
        const val FRONT = "스택은 무엇인가?"
        const val NEXT = "큐는 무엇인가?"
        val LONG = "나중에 넣은 것이 먼저 나온다. ".repeat(400)
        val LOCATORS = listOf(EvidenceRows.page, EvidenceRows.slide, EvidenceRows.time, EvidenceRows.photo, EvidenceRows.file)
        val SAID = listOf(FeedRead.UNKNOWN to R.string.lectures_cite_not_here, FeedRead.WHOLE to R.string.cite_gone)

        /** Shows which of the twelve pages of a document it is at, as the app's viewer tells of it. */
        val PAGES: MaterialViewer = { viewing, modifier ->
            val page = viewing.first(EvidenceRows.SLIDES).coerceIn(0, EvidenceRows.SLIDES - 1)
            LaunchedEffect(viewing.file, page) { viewing.onPage(page) }
            Column(modifier) { Text("page ${page + 1} of ${EvidenceRows.SLIDES}") }
        }
    }
}
