package campuslife.android

import android.Manifest
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.MainActivity.Destination
import campuslife.android.campus.Campus
import campuslife.android.lectures.Playing
import campuslife.android.lectures.Stop
import campuslife.android.play.Player
import campuslife.android.play.Sounds
import campuslife.android.ui.DETAIL_PANE
import campuslife.android.ui.LECTURE_PAGE
import campuslife.android.ui.LIST_PANE
import campuslife.wire.CourseFields
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/** A lecture read as the window unfolds and folds, the activity made again each time, and as another destination shows (#179 decision 8). */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = AppShellTest.FOLDED)
class LecturesFoldTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()

    @Test
    fun `the lecture, its note, the place in it and the material open stay through both folds and another tab`() {
        runBlocking(Dispatchers.IO) { LectureRows.put(app) }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.goTo(Destination.LECTURES)
            waitFor(LectureRows.TITLE)
            compose.onNode(hasText(LectureRows.TITLE) and hasClickAction()).performClick()
            waitFor(LectureRows.FIRST)
            compose.onNodeWithTag(LECTURE_PAGE).performScrollToNode(hasText("문단 20"))

            scenario.becomes(UNFOLDED)
            compose.onNodeWithTag(LIST_PANE).assertIsDisplayed()
            compose.onNodeWithText("문단 20").assertIsDisplayed()
            compose.onNodeWithTag(LECTURE_PAGE).performScrollToNode(hasContentDescription(cited()))
            compose.onNodeWithContentDescription(cited()).performClick()
            waitFor(app.getString(R.string.materials_to_pairing))
            compose.goTo(Destination.HOME)
            compose.goTo(Destination.LECTURES)
            compose.onNodeWithText(LectureRows.FIRST).assertIsDisplayed()
            val before = app.graph.lectures.open.value

            scenario.becomes(AppShellTest.FOLDED)
            compose.onNodeWithText(app.getString(R.string.materials_to_pairing)).assertIsDisplayed()
            compose.onNodeWithTag(DETAIL_PANE).assertIsNotDisplayed()
            assertEquals(before, app.graph.lectures.open.value)

            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            waitFor(LectureRows.FIRST)
            compose.onNodeWithText(LectureRows.FIRST).assertIsDisplayed()
        }
    }

    /** #179 decision 4: what plays stops as it is left, and a fold does not leave it. */
    @Test
    fun `a recording plays on through a fold, and stops as another destination or another app shows, or the phone records`() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val sounds = Sounds()
        ReflectionHelpers.setField(app, "graph\$delegate", lazyOf(AppGraph(app, openSound = sounds::open)))
        runBlocking(Dispatchers.IO) { LectureRows.put(app) }
        val lectures = app.graph.lectures
        val stopped = { why: Stop -> compose.waitUntil(TIMEOUT) { lectures.heard.value?.playing == Playing.Paused(why) } }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.goTo(Destination.LECTURES)
            waitFor(LectureRows.TITLE)
            compose.onNode(hasText(LectureRows.TITLE) and hasClickAction()).performClick()
            compose.waitUntil(TIMEOUT) { lectures.detail.value?.recordings?.isNotEmpty() == true }
            compose.runOnIdle { lectures.listen(lectures.detail.value!!.recordings.single()) }
            compose.waitUntil(TIMEOUT) { sounds.sounding() != null }
            val sound = sounds.sounding()!!

            scenario.becomes(UNFOLDED)
            assertEquals(sound, sounds.sounding())

            compose.goTo(Destination.HOME)
            stopped(Stop.AWAY)
            assertNull(sounds.sounding())
            compose.goTo(Destination.LECTURES)
            waitFor(app.getString(R.string.player_away))
            compose.onNodeWithText(app.getString(R.string.player_play)).performClick()
            compose.waitUntil(TIMEOUT) { sounds.sounding() == sound }

            scenario.moveToState(Lifecycle.State.CREATED)
            stopped(Stop.AWAY)
            scenario.moveToState(Lifecycle.State.RESUMED)
            compose.onNodeWithText(app.getString(R.string.player_play)).performClick()
            compose.waitUntil(TIMEOUT) { sounds.sounding() == sound }

            runBlocking(Dispatchers.IO) { app.graph.recordings.start(Campus(app.graph.items).addCourse("자료구조", CourseFields())) }
            stopped(Stop.RECORDING)
            waitFor(app.getString(R.string.player_recording))
            runBlocking(Dispatchers.IO) { app.graph.recordings.stop() }
            waitFor(app.getString(R.string.player_recorded))
            assertNull(sounds.sounding())
        }
    }

    /** #236 decision 10: the app's player is one, and leaving the app stops it whatever destination plays. */
    @Test
    fun `leaving the app stops what another destination than the lectures plays`() {
        val sounds = Sounds()
        ReflectionHelpers.setField(app, "graph\$delegate", lazyOf(AppGraph(app, openSound = sounds::open)))
        val seat = app.graph.player.seat(
            object : Player.Owner {
                override fun rests(ms: Long) = Unit

                override fun ended() = Unit

                override fun lost() = Unit
            },
        )
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            seat.begin(0, Playing.Waiting())
            seat.load(File.createTempFile("evidence", null).apply { deleteOnExit() }, 1)
            compose.waitUntil(TIMEOUT) { sounds.sounding() != null }

            scenario.moveToState(Lifecycle.State.CREATED)

            compose.waitUntil(TIMEOUT) { seat.heard.value?.playing == Playing.Paused(Stop.AWAY) }
            assertNull(sounds.sounding())
        }
    }

    private fun cited() = app.getString(R.string.inbox_open_page_named, 7)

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
    }
}
