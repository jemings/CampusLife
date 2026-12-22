package campuslife.android

import android.Manifest
import android.content.Intent
import android.os.Looper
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
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.MainActivity.Destination
import campuslife.android.campus.Campus
import campuslife.android.record.RecordingService
import campuslife.android.record.Recordings
import campuslife.android.ui.HOME_LIST
import campuslife.android.ui.HOME_RECORD
import campuslife.android.ui.QUICK_NOTE_TEXT
import campuslife.wire.CommitCapture
import campuslife.wire.CourseFields
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.LocalTimeRule
import campuslife.wire.MutationSerializer
import campuslife.wire.OriginType
import campuslife.wire.wireJson
import java.time.LocalDate
import java.time.LocalTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Home in the app itself (#15 decisions 5, 6, 17 and 18): what it starts, keeps and opens. */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = AppShellTest.FOLDED)
class HomeTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()

    @Test
    fun `start recording tapped twice before the service runs makes one recording, and home then leads to it`() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        store { Campus(app.graph.items).addCourse("자료구조", CourseFields(scheduleSlots = listOf(ALWAYS))) }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(HOME_RECORD)
            compose.onNodeWithTag(HOME_RECORD).performClick()
            compose.onNodeWithTag(HOME_RECORD).performClick()
            compose.waitForIdle()
            val sent = generateSequence { shadowOf(app).nextStartedService }.filter { it.action == RecordingService.ACTION_START }.toList()
            assertEquals(2, sent.size)

            val service = Robolectric.buildService(RecordingService::class.java, sent.first()).create()
            for ((n, start) in sent.withIndex()) service.get().onStartCommand(start, 0, n + 1)
            try {
                compose.waitUntil(TIMEOUT) { app.graph.recordings.state.value is Recordings.State.Recording }
                val opens = app.getString(R.string.home_recording)
                compose.waitUntil(TIMEOUT) { compose.onAllNodes(hasText(opens)).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText(opens).performClick()
                compose.waitForIdle()
                scenario.onActivity { assertEquals(Destination.RECORD, it.shown) }
                assertEquals(1, store { app.graph.captures.openIds(OriginType.RECORD) }.size)
            } finally {
                service.get().onStartCommand(Intent(app, RecordingService::class.java).setAction(RecordingService.ACTION_STOP), 0, 3)
                compose.waitUntil(TIMEOUT) { app.graph.recordings.state.value == Recordings.State.Idle }
                compose.waitUntil(TIMEOUT) { shadowOf(service.get()).isStoppedBySelf }
                shadowOf(Looper.getMainLooper()).idle()
                service.destroy()
            }
        }
    }

    @Test
    fun `a quick note half typed stays as the window unfolds, and is kept as a sealed capture of the note alone`() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            press(R.string.home_note)
            compose.onNodeWithTag(QUICK_NOTE_TEXT).performTextInput("내일 휴강")

            RuntimeEnvironment.setQualifiers("w750dp-h832dp")
            scenario.recreate()
            compose.waitForIdle()

            compose.onNode(hasSetTextAction() and hasText("내일 휴강")).assertExists()
            compose.onNodeWithText(app.getString(R.string.item_save)).performClick()

            compose.waitUntil(TIMEOUT) { compose.onAllNodes(hasText(app.getString(R.string.capture_kept))).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag(QUICK_NOTE_TEXT).assertDoesNotExist()
            val commit = store { app.graph.store.nextBatch() }
                .map { wireJson.decodeFromString(MutationSerializer, it.body) }.filterIsInstance<CommitCapture>().single().capture
            assertEquals("내일 휴강", commit.userNote)
            assertEquals(OriginType.MANUAL, commit.origin.type)
            assertEquals(0, commit.attachments.size + commit.links.size)
            assertTrue(store { app.graph.captures.views() }.single().sealed)
        }
    }

    @Test
    fun `Back from the quick note returns to home and leaves the app open, with what was typed waiting`() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            press(R.string.home_note)
            compose.onNodeWithTag(QUICK_NOTE_TEXT).performTextInput("쓰다 만 것")

            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            compose.waitForIdle()

            compose.onNodeWithTag(QUICK_NOTE_TEXT).assertDoesNotExist()
            press(R.string.home_note)
            compose.onNode(hasSetTextAction() and hasText("쓰다 만 것")).assertExists()
        }
    }

    @Test
    @Config(qualifiers = "w750dp-h832dp")
    fun `a row pressed on home opens its Item where it can be changed`() {
        val task = store { app.graph.items.create(ItemData(kind = ItemKind.TASK, title = "보고서", fields = JsonObject(emptyMap()))) }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.waitUntil(TIMEOUT) { runCatching { compose.onNodeWithTag(HOME_LIST).performScrollToNode(hasText("보고서")) }.isSuccess }

            compose.onNodeWithText("보고서").performScrollTo().performClick()
            compose.waitForIdle()

            scenario.onActivity { assertEquals(Destination.AGENDA, it.shown) }
            assertEquals(task, app.graph.agenda.openItem.value)
        }
    }

    @Test
    fun `a photo from home opens the camera on the capture tab`() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            press(R.string.capture_photo)

            scenario.onActivity { assertEquals(Destination.CAPTURE, it.shown) }
            assertTrue(app.graph.capture.camera.value)
        }
    }

    @Test
    fun `a phone with no link is offered one, and it leads to the connection screen`() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val connect = app.getString(R.string.home_connect)
            compose.waitUntil(TIMEOUT) { compose.onAllNodes(hasText(connect)).fetchSemanticsNodes().isNotEmpty() }

            compose.onNodeWithText(connect).performClick()
            compose.waitForIdle()

            scenario.onActivity { assertEquals(Destination.LINK, it.shown) }
        }
    }

    private fun press(text: Int) {
        compose.waitForIdle()
        compose.onNodeWithTag(HOME_LIST).performScrollToNode(hasText(app.getString(text)))
        compose.onNodeWithText(app.getString(text)).performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun waitFor(tag: String) = compose.waitUntil(TIMEOUT) { compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }

    /** The app's store refuses the main thread. */
    private fun <T> store(use: () -> T): T = runBlocking(Dispatchers.IO) { use() }

    private companion object {
        const val TIMEOUT = 10_000L

        /** A class each day, all day, so that one is on or next whenever the test runs. */
        val ALWAYS = LocalTimeRule(
            listOf(1, 2, 3, 4, 5, 6, 7), LocalTime.of(0, 0), LocalTime.of(23, 59), "Asia/Seoul", LocalDate.of(2000, 1, 1), LocalDate.of(9999, 12, 31),
        )
    }
}
