package campuslife.android

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import campuslife.android.HubRows.id
import campuslife.android.MainActivity.Destination
import campuslife.android.lectures.Playing
import campuslife.android.play.Sounds
import campuslife.android.ui.CitedEvidence
import campuslife.android.ui.DETAIL_PANE
import campuslife.android.ui.LIST_PANE
import campuslife.android.ui.LecturesModel
import campuslife.android.ui.LecturesRig
import campuslife.android.ui.TRANSCRIPT
import campuslife.android.ui.assertNoTextCut
import campuslife.android.ui.assertTouchAreasApart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers

/** Evidence open over the Inbox and over a review, in each window the app may have (#236), with letters as wide as they are. */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EvidenceWindowsTest(private val window: String, private val twoPanes: Boolean) {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()

    @Test
    fun `evidence opens beside the list where there is room for two, and else in its place`() = inApp(window) {
        for (destination in WHERE) {
            citing(destination)
            press(PAGE)
            waitFor(app.getString(R.string.materials_to_pairing))

            compose.onNodeWithTag(DETAIL_PANE).assertIsDisplayed()
            if (twoPanes) compose.onNodeWithTag(LIST_PANE).assertIsDisplayed() else compose.onNodeWithTag(LIST_PANE).assertIsNotDisplayed()
        }
    }

    @Test
    fun `what plays, its transcript and what did not open are reached at a font scale of 2, and no text is cut`() {
        RuntimeEnvironment.setFontScale(2f)
        inApp(window) {
            for (destination in WHERE) {
                val cited = citing(destination)
                press(GONE)
                waitFor(app.getString(R.string.lectures_cite_not_here))
                val told = compose.onNodeWithText(app.getString(R.string.lectures_cite_not_here))
                told.performScrollTo()
                told.assertIsDisplayed()

                press(TIME)
                plays(cited)
                val pause = hasText(app.getString(R.string.player_pause))
                // In a low window the player scrolls with the transcript, which is at the line cited.
                val apart = compose.onAllNodes(pause and !hasAnyAncestor(hasTestTag(TRANSCRIPT))).fetchSemanticsNodes().isNotEmpty()
                if (!apart) compose.onNodeWithTag(TRANSCRIPT).performScrollToNode(pause)
                compose.onNode(pause).assertIsDisplayed()
                compose.onNodeWithText(app.getString(R.string.materials_close)).assertIsDisplayed()
                for (text in listOf(LectureRows.SPOKEN, "29. ${LectureRows.LONG}")) {
                    compose.onNodeWithTag(TRANSCRIPT).performScrollToNode(hasText(text))
                    compose.waitForIdle()
                    compose.assertNoTextCut(DETAIL_PANE)
                }
                compose.onNodeWithText(app.getString(R.string.materials_close)).performClick()
                compose.waitUntil(TIMEOUT) { cited.evidence.material.value == null }
            }
        }
    }

    /** In a window as wide and tall enough to show it all, as [assertTouchAreasApart] asks. */
    @Test
    fun `touch areas stay apart where evidence is cited, and where it is open`() = inApp(window.replace(Regex("h\\d+dp(-land)?"), "h6000dp")) {
        for (destination in WHERE) {
            val cited = citing(destination)
            compose.assertTouchAreasApart()
            press(TIME)
            plays(cited)
            compose.assertTouchAreasApart()
        }
    }

    /** The card that cites, shown on [destination]; what opens there. */
    private fun citing(destination: Destination): CitedEvidence {
        compose.goTo(destination)
        if (destination == Destination.INBOX) {
            waitFor(CITING)
            return app.graph.citations
        }
        compose.waitUntil(TIMEOUT) { app.graph.cards.deck.value?.due?.isNotEmpty() == true }
        compose.waitForIdle()
        compose.onNode(hasText(app.getString(R.string.cards_start, 1)) and hasClickAction()).performScrollTo().performClick()
        waitFor(app.getString(R.string.cards_reveal))
        compose.onNode(hasText(app.getString(R.string.cards_reveal)) and hasClickAction()).performScrollTo().performClick()
        waitFor(app.getString(R.string.cards_how))
        return app.graph.cardCitations
    }

    private fun press(cited: (CampusLifeApplication) -> String) {
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithContentDescription(cited(app)).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        compose.onNodeWithContentDescription(cited(app)).performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun plays(cited: CitedEvidence) {
        compose.waitUntil(TIMEOUT) {
            cited.evidence.heard.value?.playing == Playing.Sounding && cited.evidence.transcriptText.value?.step is LecturesModel.Text.Shown
        }
        compose.waitForIdle()
    }

    private fun waitFor(text: String) {
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
    }

    private fun inApp(window: String, test: () -> Unit) {
        RuntimeEnvironment.setQualifiers(window)
        val sounds = Sounds()
        ReflectionHelpers.setField(app, "graph\$delegate", lazyOf(AppGraph(app, openSound = sounds::open)))
        val cited = arrayOf(LecturesRig.page(LectureRows.PDF, 7), LecturesRig.time(id(20), 2_000, 3_000, capture = true), LecturesRig.photo("ee".repeat(32)))
        runBlocking(Dispatchers.IO) {
            LectureRows.put(app)
            app.graph.db.cache().put(HubRows.suggestion(1, CITING, evidence = cited.joinToString(",", "[", "]")))
            app.graph.db.cache().put(HubRows.flashcard(2, "스택에 넣은 원소가 나오는 차례를 무엇이라 하는가?", explanation = "나중에 넣은 것이 먼저 나온다.", refs = EvidenceRows.refs(*cited)))
        }
        ActivityScenario.launch(MainActivity::class.java).use { test() }
    }

    companion object {
        private const val TIMEOUT = 10_000L
        private const val CITING = "3주차 과제 제출 공지"
        private val WHERE = listOf(Destination.INBOX, Destination.CARDS)
        private val PAGE = { app: CampusLifeApplication -> app.getString(R.string.inbox_open_page_named, 7L) }
        private val TIME = { app: CampusLifeApplication -> app.getString(R.string.inbox_play_named, "00:00:02") }
        private val GONE = { app: CampusLifeApplication -> app.getString(R.string.inbox_open_photo_named) }

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun windows(): List<Array<Any>> = AppShellWindowsTest.windows()
    }
}
