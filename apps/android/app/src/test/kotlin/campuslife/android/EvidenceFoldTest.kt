package campuslife.android

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows.id
import campuslife.android.MainActivity.Destination
import campuslife.android.lectures.Playing
import campuslife.android.lectures.Stop
import campuslife.android.play.Sounds
import campuslife.android.ui.CARDS_ROUND
import campuslife.android.ui.CitedEvidence
import campuslife.android.ui.DETAIL_PANE
import campuslife.android.ui.LIST_PANE
import campuslife.android.ui.LecturesRig
import campuslife.wire.MediaAnchor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/** Evidence open over the Inbox and over a review, through both folds, other destinations and other apps (#236 decisions 8 and 10). */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = AppShellTest.FOLDED)
class EvidenceFoldTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()
    private val sounds = Sounds()

    @Before
    fun put() {
        ReflectionHelpers.setField(app, "graph\$delegate", lazyOf(AppGraph(app, openSound = sounds::open)))
        runBlocking(Dispatchers.IO) {
            LectureRows.put(app)
            app.graph.db.cache().put(HubRows.suggestion(1, CITING, evidence = "[$TIME]"))
            app.graph.db.cache().put(HubRows.flashcard(2, FRONT, refs = EvidenceRows.refs(TIME)))
        }
    }

    @Test
    fun `a recording the Inbox cites plays on through both folds, and stops as it is left`() = stays(Destination.INBOX, CITING) {
        waitFor(CITING)
        app.graph.citations
    }

    @Test
    fun `a recording a card rests on plays on through both folds, and stops as it is left`() = stays(Destination.CARDS, FRONT) {
        press(app.getString(R.string.cards_start, 1))
        press(app.getString(R.string.cards_reveal))
        app.graph.cardCitations
    }

    /** The review itself is drawn anew once its tab shows again, with evidence over it or not. */
    @Test
    fun `the place in a card is there again after another tab showed, with evidence over it and without`() {
        val long = HubRows.flashcard(2, FRONT, explanation = List(60) { "나중에 넣은 것이 먼저 나온다." }.joinToString("\\n\\n"), refs = EvidenceRows.refs(TIME))
        runBlocking(Dispatchers.IO) { app.graph.db.cache().put(long) }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.goTo(Destination.CARDS)
            press(app.getString(R.string.cards_start, 1))
            press(app.getString(R.string.cards_reveal))
            waitFor(app.getString(R.string.cards_how))
            compose.waitUntil(TIMEOUT) { compose.onAllNodesWithContentDescription(play()).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag(CARDS_ROUND).performSemanticsAction(SemanticsActions.ScrollBy) { by -> by(0f, 700f) }
            compose.waitForIdle()
            val place = scrolled()
            assertTrue("$place", place > 0f)

            compose.goTo(Destination.HOME)
            compose.goTo(Destination.CARDS)
            waitFor(app.getString(R.string.cards_how))
            assertEquals(place, scrolled())

            compose.runOnIdle { app.graph.cardCitations.cite(LISTENED, app.graph.cards.state.value.answered!!) }
            compose.waitUntil(TIMEOUT) { sounds.sounding() != null }
            compose.goTo(Destination.HOME)
            compose.goTo(Destination.CARDS)
            waitFor(app.getString(R.string.player_away))
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            compose.waitUntil(TIMEOUT) { app.graph.cardCitations.evidence.material.value == null }
            waitFor(app.getString(R.string.cards_how))
            assertEquals(place, scrolled())
        }
    }

    /** What is pressed is looked up first, and by then the user may be gone. */
    @Test
    fun `a recording still looked up as the app is left does not sound after`() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.goTo(Destination.INBOX)
            waitFor(CITING)
            scenario.onActivity {
                // Nothing opens while this is held, so the app is left before the recording does.
                synchronized(app.graph.player.lock) {
                    app.graph.citations.cite(LISTENED)
                    ReflectionHelpers.callInstanceMethod<Unit>(it, "onStop")
                }
            }
            compose.waitUntil(TIMEOUT) { app.graph.citations.state.value.asked == null }
            runBlocking { delay(500) }
            assertEquals(emptyList<Sounds.Made>(), sounds.made)
        }
    }

    private fun scrolled(): Float =
        compose.onNodeWithTag(CARDS_ROUND).fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()

    /** Opens it from the card [shown] on [destination], which [begin] brings to where it is cited, and closes it there. */
    private fun stays(destination: Destination, shown: String, begin: () -> CitedEvidence) {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.goTo(destination)
            val cited = begin()
            compose.waitUntil(TIMEOUT) { compose.onAllNodesWithContentDescription(play()).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithContentDescription(play()).performScrollTo().performClick()
            compose.waitUntil(TIMEOUT) { sounds.sounding() != null }
            val sound = sounds.sounding()!!

            scenario.becomes(UNFOLDED)
            compose.onNodeWithTag(LIST_PANE).assertIsDisplayed()
            compose.onNodeWithTag(DETAIL_PANE).assertIsDisplayed()
            waitFor(app.getString(R.string.player_pause))
            assertEquals(sound, sounds.sounding())
            scenario.becomes(AppShellTest.FOLDED)
            compose.onNodeWithTag(LIST_PANE).assertIsNotDisplayed()
            waitFor(app.getString(R.string.player_pause))
            assertEquals(sound, sounds.sounding())

            compose.goTo(Destination.HOME)
            cited.stopped(Stop.AWAY)
            compose.goTo(destination)
            waitFor(app.getString(R.string.player_away))
            compose.onNodeWithText(app.getString(R.string.player_play)).performClick()
            compose.waitUntil(TIMEOUT) { sounds.sounding() == sound }
            scenario.moveToState(Lifecycle.State.CREATED)
            cited.stopped(Stop.AWAY)
            scenario.moveToState(Lifecycle.State.RESUMED)
            waitFor(app.getString(R.string.player_away))

            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            compose.waitUntil(TIMEOUT) { cited.evidence.material.value == null }
            waitFor(shown)
            compose.onNodeWithContentDescription(play()).assertExists()
        }
    }

    private fun CitedEvidence.stopped(why: Stop) {
        compose.waitUntil(TIMEOUT) { evidence.heard.value?.playing == Playing.Paused(why) }
        assertNull(sounds.sounding())
    }

    private fun play() = app.getString(R.string.inbox_play_named, "00:00:02")

    private fun press(text: String) {
        waitFor(text)
        compose.onNode(hasText(text) and hasClickAction()).performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun waitFor(text: String) {
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
    }

    private fun ActivityScenario<MainActivity>.becomes(window: String) {
        RuntimeEnvironment.setQualifiers(window)
        recreate()
        compose.waitForIdle()
    }

    private companion object {
        const val UNFOLDED = "w750dp-h832dp"
        const val TIMEOUT = 10_000L
        const val CITING = "근거 있는 제안"
        const val FRONT = "스택은 무엇인가?"
        val TIME = LecturesRig.time(id(20), 2_000, 3_000, capture = true)
        val LISTENED = EvidenceRows.timeOf(MediaAnchor.Capture(id(20)), 2_000)
    }
}
