package campuslife.android

import android.Manifest
import android.content.Intent
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.MainActivity.Destination
import campuslife.android.alarm.AlarmScheduler
import campuslife.android.campus.Campus
import campuslife.android.record.Recordings
import campuslife.android.ui.CREATE_TITLE
import campuslife.wire.CourseFields
import campuslife.wire.MutationOutcome
import campuslife.wire.MutationResult
import campuslife.wire.Origin
import campuslife.wire.OriginType
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** What stays above every destination, and what stays as the window folds and unfolds (#15 decisions 8, 9 and 11). */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = AppShellTest.FOLDED)
class AppShellTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()

    @Test
    fun `a recording going on shows above every destination, and goes on as the window unfolds`() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val line = app.getString(R.string.record_recording, "자료구조")
            compose.onNodeWithText(line).assertDoesNotExist()
            store { app.graph.recordings.start(Campus(app.graph.items).addCourse("자료구조", CourseFields())) }
            try {
                for (destination in Destination.entries) {
                    compose.goTo(destination)
                    waitFor(line)
                }

                scenario.unfold()

                assertTrue(app.graph.recordings.state.value is Recordings.State.Recording)
                waitFor(line)
                store { app.graph.recordings.pause() }
                waitFor(app.getString(R.string.record_paused, "자료구조"))
            } finally {
                store { app.graph.recordings.stop() }
            }
            compose.waitUntil(10_000) { compose.onAllNodesWithText("자료구조", substring = true).fetchSemanticsNodes().isEmpty() }
        }
    }

    @Test
    fun `the captures still to send are counted above every destination until the Hub has them`() {
        ActivityScenario.launch(MainActivity::class.java).use {
            for (note in listOf("하나", "둘")) {
                store { app.graph.captures.seal(app.graph.captures.open(Origin(OriginType.MANUAL), userNote = note)) }
            }
            for (destination in Destination.entries) {
                compose.goTo(destination)
                waitFor(app.getString(R.string.status_to_send, 2))
            }

            store {
                val first = app.graph.store.nextBatch().first()
                app.graph.store.onResults(listOf(MutationResult(first.mutationId, MutationOutcome.APPLIED)))
            }
            waitFor(app.getString(R.string.status_to_send, 1))

            store {
                val last = app.graph.store.nextBatch().single()
                app.graph.store.onResults(listOf(MutationResult(last.mutationId, MutationOutcome.APPLIED)))
            }
            compose.waitUntil(10_000) { compose.onAllNodesWithText("보낼 수집", substring = true).fetchSemanticsNodes().isEmpty() }
        }
    }

    @Test
    fun `the destination and the connection being typed stay as the window unfolds and folds again`() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.goTo(Destination.LINK)
            compose.onNodeWithText(app.getString(R.string.pairing_type)).performScrollTo().performClick()
            compose.onNode(hasSetTextAction() and hasText(app.getString(R.string.pairing_hub_url))).performScrollTo()
                .performTextInput("https://laptop.example.invalid")

            scenario.unfold()

            compose.onAllNodes(more()).assertCountEquals(0)
            scenario.onActivity { assertEquals(Destination.LINK, it.shown) }
            compose.onNodeWithText("https://laptop.example.invalid").assertExists()

            RuntimeEnvironment.setQualifiers(FOLDED)
            scenario.recreate()
            compose.waitForIdle()

            compose.onAllNodes(more()).assertCountEquals(1)
            compose.onNodeWithText("https://laptop.example.invalid").assertExists()
        }
    }

    /** A screen's own text and a model's: both outlive the field they are typed in. */
    @Test
    fun `typing goes on where it was left as the window unfolds`() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.goTo(Destination.LINK)
            compose.onNodeWithText(app.getString(R.string.pairing_type)).performScrollTo().performClick()
            compose.onNode(hasSetTextAction() and hasText(app.getString(R.string.pairing_hub_url))).performScrollTo().performTextInput("https://laptop")
            scenario.unfold()
            compose.onNode(hasSetTextAction() and hasText("https://laptop")).performScrollTo().performTextInput(".example.invalid")
            compose.waitForIdle()
            compose.onNode(hasSetTextAction() and hasText("https://laptop.example.invalid")).assertExists()

            scenario.onActivity { app.graph.agenda.creator.start() }
            compose.goTo(Destination.AGENDA)
            compose.onNodeWithTag(CREATE_TITLE).performScrollTo().performTextInput("중간 ")
            RuntimeEnvironment.setQualifiers(FOLDED)
            scenario.recreate()
            compose.waitForIdle()
            compose.onNodeWithTag(CREATE_TITLE).performScrollTo().performTextInput("보고서")
            compose.waitForIdle()
            assertEquals("중간 보고서", app.graph.agenda.creator.form.value?.draft?.title)
        }
    }

    @Test
    fun `what is typed and where stay as the keyboard comes over the bar and goes`() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.goTo(Destination.LINK)
            compose.onNodeWithText(app.getString(R.string.pairing_type)).performScrollTo().performClick()
            compose.onNode(hasSetTextAction() and hasText(app.getString(R.string.pairing_hub_url))).performScrollTo()
                .performTextInput("https://laptop.example.invalid")

            for (height in listOf(300, 0)) {
                scenario.keyboard(height)
                compose.waitForIdle()

                compose.onNode(hasSetTextAction() and hasText("https://laptop.example.invalid")).assertIsFocused()
            }
        }
    }

    @Test
    fun `the destination shown is in view in a rail too low for them all, as the window becomes it and as another is shown`() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.goTo(Destination.SETTINGS)
            RuntimeEnvironment.setFontScale(2f)
            RuntimeEnvironment.setQualifiers("w600dp-h480dp")
            scenario.recreate()
            compose.waitForIdle()
            assertInView(Destination.SETTINGS)

            // The alarm's "녹음 시작" shows it without a tap on its place, which is above the view now. ActivityScenario finds
            // its activity by the intent it launched, which onNewIntent replaces, so that one goes back.
            scenario.onActivity {
                val launched = it.intent
                it.onNewIntent(Intent(AlarmScheduler.ACTION_RECORD))
                it.intent = launched
            }
            compose.waitForIdle()
            assertInView(Destination.RECORD)
        }
    }

    @Test
    fun `the row above names the destination shown when the bar has no place for it`() {
        ActivityScenario.launch(MainActivity::class.java).use {
            for (destination in Destination.entries.filterNot { it.inBar }) {
                compose.goTo(destination)
                compose.onNode(
                    SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading) and
                        hasText(app.getString(destination.label)) and hasAnySibling(more()),
                ).assertExists()
            }
        }
    }

    /** The whole of the place of [destination] shows, and as the one selected. */
    private fun assertInView(destination: Destination) {
        val node = compose.place(destination).assertIsSelected().fetchSemanticsNode()
        assertEquals("$destination shows this much of its height", node.size.height, node.boundsInRoot.height.roundToInt())
    }

    /** The window made wide enough for a rail, and the activity made again for it, as the device unfolded. */
    private fun ActivityScenario<MainActivity>.unfold() {
        RuntimeEnvironment.setQualifiers("w750dp-h832dp")
        recreate()
        compose.waitForIdle()
    }

    private fun waitFor(text: String) =
        compose.waitUntil(10_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    /** The app's store refuses the main thread. */
    private fun store(write: () -> Unit) = runBlocking(Dispatchers.IO) { write() }

    internal companion object {
        const val FOLDED = "w411dp-h960dp"
    }
}
