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
import campuslife.android.data.CachedRow
import campuslife.android.lectures.Playing
import campuslife.android.lectures.Stop
import campuslife.android.play.Sounds
import campuslife.android.ui.CARDS_ROUND
import campuslife.android.ui.CitedEvidence
import campuslife.android.ui.DETAIL_PANE
import campuslife.android.ui.LIST_PANE
import campuslife.android.ui.LecturesRig
import campuslife.wire.Locator
import campuslife.wire.MediaAnchor
import java.io.File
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

    /** The lines of the web evidence, which make up the end of the card, are read anew or not at all (#265). */
    @Test
    fun `the place at the end of a card that rests on web pages is there again after another tab`() {
        val blobs = (1..12).map { "%02x".format(0xc0 + it).repeat(32) }
        val snapshots = blobs.mapIndexed { at, blob ->
            CachedRow(
                "artifact", id(60 + at), 1,
                """{"artifact_type":"web_snapshot","subject_ref":"capture:${id(90)}","id":"${id(60 + at)}","content_blob":"$blob","created_at":"2026-03-01T00:00:00.000Z","fetched":{"final_url":"https://example.invalid/$at","media_type":"text/html"}}""",
            )
        }
        val refs = blobs.mapIndexed { at, blob -> """{"v":1,"kind":"web_snapshot","blob":"$blob","url":"https://example.invalid/$at"}""" }
        val explanation = List(60) { "먼저 나온다." }.joinToString("\\n\\n")
        runBlocking(Dispatchers.IO) {
            snapshots.forEach(app.graph.db.cache()::put)
            app.graph.db.cache().put(HubRows.flashcard(2, FRONT, explanation = explanation, refs = EvidenceRows.refs(*refs.toTypedArray())))
        }
        val last = app.getString(R.string.inbox_snapshot, "https://example.invalid/11", "text/html", "2026-03-01 09:00")
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.goTo(Destination.CARDS)
            press(app.getString(R.string.cards_start, 1))
            press(app.getString(R.string.cards_reveal))
            waitFor(last)
            compose.onNodeWithTag(CARDS_ROUND).performSemanticsAction(SemanticsActions.ScrollBy) { by -> by(0f, 100_000f) }
            compose.waitForIdle()
            val place = scrolled()
            val range = compose.onNodeWithTag(CARDS_ROUND).fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
            assertTrue("$place", place > 0f)
            assertEquals(range.maxValue(), place)

            compose.goTo(Destination.HOME)
            compose.goTo(Destination.CARDS)
            waitFor(last)

            assertEquals(place, scrolled())
        }
    }

    /** Why an excerpt did not come is not kept by what reads it, and takes more room than that it is coming (#265). */
    @Test
    fun `the place at the end of a card whose excerpts did not come is there again after another tab, and after evidence`() {
        val blobs = (1..12).map { "%02x".format(0xc0 + it).repeat(32) }
        val rows = blobs.flatMapIndexed { at, blob ->
            listOf(
                CachedRow(
                    "artifact", id(200 + at), 1,
                    """{"artifact_type":"web_snapshot","subject_ref":"capture:${id(90)}","id":"${id(200 + at)}","content_blob":"$blob","created_at":"2026-03-01T00:00:00.000Z","fetched":{"final_url":"https://example.invalid/$at","media_type":"text/html"}}""",
                ),
                HubRows.artifact(220 + at, "extraction", "blob:$blob", "%02x".format(0x40 + at).repeat(32)),
            )
        }
        val refs = blobs.mapIndexed { at, blob -> """{"v":1,"kind":"web_snapshot","blob":"$blob","url":"https://example.invalid/$at"}""" }
        val explanation = List(60) { "먼저 나온다." }.joinToString("\\n\\n")
        runBlocking(Dispatchers.IO) {
            rows.forEach(app.graph.db.cache()::put)
            app.graph.db.cache().put(HubRows.flashcard(2, FRONT, explanation = explanation, refs = EvidenceRows.refs(*refs.toTypedArray())))
        }
        val failed = app.getString(R.string.inbox_excerpt_unavailable, "").trim()
        fun allTold() {
            compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(failed, substring = true).fetchSemanticsNodes().size == blobs.size }
            compose.waitForIdle()
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.goTo(Destination.CARDS)
            press(app.getString(R.string.cards_start, 1))
            press(app.getString(R.string.cards_reveal))
            allTold()
            compose.onNodeWithTag(CARDS_ROUND).performSemanticsAction(SemanticsActions.ScrollBy) { by -> by(0f, 100_000f) }
            compose.waitForIdle()
            val place = scrolled()
            assertTrue("$place", place > 0f)

            compose.goTo(Destination.HOME)
            compose.goTo(Destination.CARDS)
            allTold()
            assertEquals(place, scrolled())

            compose.runOnIdle { app.graph.cardCitations.cite(LISTENED, app.graph.cards.state.value.answered!!) }
            compose.waitUntil(TIMEOUT) { sounds.sounding() != null }
            // Back is the evidence's once it is drawn, and until then the review's.
            waitFor(app.getString(R.string.player_pause))
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            compose.waitUntil(TIMEOUT) { app.graph.cardCitations.evidence.material.value == null }
            allTold()
            assertEquals(place, scrolled())
        }
    }

    /** As a dark mode change or a killed process has it: of a card with no web evidence nothing is read first (#265). */
    @Test
    fun `the place at the end of a card is there again once the activity is made again`() {
        val long = HubRows.flashcard(2, FRONT, explanation = List(60) { "먼저 나온다." }.joinToString("\\n\\n"), refs = EvidenceRows.refs(TIME))
        runBlocking(Dispatchers.IO) { app.graph.db.cache().put(long) }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.goTo(Destination.CARDS)
            press(app.getString(R.string.cards_start, 1))
            press(app.getString(R.string.cards_reveal))
            fun shown() = compose.waitUntil(TIMEOUT) { compose.onAllNodesWithContentDescription(play()).fetchSemanticsNodes().isNotEmpty() }
            shown()
            compose.onNodeWithTag(CARDS_ROUND).performSemanticsAction(SemanticsActions.ScrollBy) { by -> by(0f, 100_000f) }
            compose.waitForIdle()
            val place = scrolled()
            assertTrue("$place", place > 0f)

            scenario.recreate()
            compose.waitForIdle()
            shown()

            assertEquals(place, scrolled())
        }
    }

    /** What is pressed is looked up first, and by then the user may be gone. */
    @Test
    fun `a recording still looked up as the app is left does not sound after`() = leftAsLookedUp(LISTENED)

    @Test
    fun `an audio file cited as a document and still looked up as the app is left does not sound after`() {
        // A file of its own: the parts of a recording are not opened as files.
        File(app.filesDir, AppGraph.HUB_COPIES).resolve(EvidenceRows.SOUND).writeText("소리")
        runBlocking(Dispatchers.IO) { app.graph.db.cache().put(HubRows.attachment(35, 30, EvidenceRows.SOUND, "file", "강의.m4a", "audio/mp4")) }
        leftAsLookedUp(Locator.Document(1, EvidenceRows.SOUND))
    }

    private fun leftAsLookedUp(locator: Locator) {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.goTo(Destination.INBOX)
            waitFor(CITING)
            scenario.onActivity {
                // Nothing opens while this is held, so the app is left before the recording does.
                synchronized(app.graph.player.lock) {
                    app.graph.citations.cite(locator)
                    ReflectionHelpers.callInstanceMethod<Unit>(it, "onStop")
                }
            }
            compose.waitUntil(TIMEOUT) { app.graph.citations.state.value.asked == null }
            // What would open it goes between other threads and this one.
            repeat(10) {
                runBlocking { delay(50) }
                compose.waitForIdle()
            }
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
