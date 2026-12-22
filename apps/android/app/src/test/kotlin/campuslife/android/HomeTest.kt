package campuslife.android

import android.Manifest
import android.content.Intent
import android.os.Looper
import androidx.compose.ui.test.assertCountEquals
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
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.text.TextRange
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
import campuslife.android.ui.TestClock
import campuslife.wire.CommitCapture
import campuslife.wire.CourseFields
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.LocalTimeRule
import campuslife.wire.MutationOutcome
import campuslife.wire.MutationResult
import campuslife.wire.MutationSerializer
import campuslife.wire.Origin
import campuslife.wire.OriginType
import campuslife.wire.RejectReason
import campuslife.wire.wireJson
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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

                // Another open Capture is not the recording's.
                store { app.graph.captures.open(Origin(OriginType.CAMERA)) }
                compose.goTo(Destination.CAPTURE)
                val open = app.getString(R.string.capture_open)
                compose.waitUntil(TIMEOUT) { compose.onAllNodes(hasText(open)).fetchSemanticsNodes().isNotEmpty() }
                // The status line, and the recording's own Capture in the list.
                compose.onAllNodes(hasText(app.getString(R.string.record_recording, "자료구조"))).assertCountEquals(2)
                compose.onNodeWithText(open).assertExists()
                compose.onNodeWithText(app.getString(R.string.capture_transfer_pending)).assertDoesNotExist()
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
            val toSend = hasText(app.getString(R.string.home_to_send)) and hasText("1")
            compose.waitUntil(TIMEOUT) { compose.onAllNodes(toSend).fetchSemanticsNodes().isNotEmpty() }
        }
    }

    @Test
    fun `typing goes on where it was left as the window unfolds, and as the note is opened again`() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            press(R.string.home_note)
            compose.onNodeWithTag(QUICK_NOTE_TEXT).performTextInput("내일 ")

            RuntimeEnvironment.setQualifiers("w750dp-h832dp")
            scenario.recreate()
            compose.waitForIdle()
            compose.onNodeWithTag(QUICK_NOTE_TEXT).performTextInput("휴강")
            compose.waitForIdle()
            assertEquals("내일 휴강", app.graph.quickNote.state.value.text)

            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            compose.waitForIdle()
            press(R.string.home_note)
            compose.onNodeWithTag(QUICK_NOTE_TEXT).performTextInput(" 아님")
            compose.waitForIdle()
            assertEquals("내일 휴강 아님", app.graph.quickNote.state.value.text)
        }
    }

    @Test
    fun `a capture the Hub refused needs the user, and is no more to send`() {
        val captures = app.graph.captures
        store { captures.capture(Origin(OriginType.MANUAL), emptyList(), userNote = "거절될 기록") }
        val commit = store { app.graph.store.nextBatch() }.single().mutationId
        store { app.graph.store.onResults(listOf(MutationResult(commit, MutationOutcome.REJECTED, reason = RejectReason.SCHEMA))) }

        ActivityScenario.launch(MainActivity::class.java).use {
            val card = hasText(app.getString(R.string.home_to_send)) and hasText("0") and hasText(app.getString(R.string.home_attention, 1))
            compose.waitUntil(TIMEOUT) { runCatching { compose.onNodeWithTag(HOME_LIST).performScrollToNode(card) }.isSuccess }
        }
    }

    @Test
    fun `a quick note a full disk refuses leaves no capture, and is kept once there is room`() {
        ActivityScenario.launch(MainActivity::class.java).use {
            press(R.string.home_note)
            compose.onNodeWithTag(QUICK_NOTE_TEXT).performTextInput("내일 휴강")
            val disk = store { app.graph.db.openHelper.writableDatabase }
            store { disk.execSQL("CREATE TRIGGER disk_full BEFORE INSERT ON mutation_outbox BEGIN SELECT RAISE(ABORT, 'disk full'); END") }

            compose.onNodeWithText(app.getString(R.string.item_save)).performClick()
            compose.waitUntil(TIMEOUT) { compose.onAllNodes(hasText(app.getString(R.string.capture_failed))).fetchSemanticsNodes().isNotEmpty() }
            assertEquals(0, store { app.graph.captures.views() }.size)

            store { disk.execSQL("DROP TRIGGER disk_full") }
            compose.onNodeWithText(app.getString(R.string.item_save)).performClick()
            compose.waitUntil(TIMEOUT) { compose.onAllNodes(hasText(app.getString(R.string.capture_kept))).fetchSemanticsNodes().isNotEmpty() }
            assertTrue(store { app.graph.captures.views() }.single().sealed)
        }
    }

    /** A cursor put within the text is kept as the window changes, not only one at its end. */
    @Test
    fun `typing within the note goes on there as the window unfolds`() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            press(R.string.home_note)
            compose.onNodeWithTag(QUICK_NOTE_TEXT).performTextInput("내일 휴강")
            compose.onNodeWithTag(QUICK_NOTE_TEXT).performTextInputSelection(TextRange(3))

            scenario.recreate()
            compose.waitForIdle()
            compose.onNodeWithTag(QUICK_NOTE_TEXT).performTextInput("오전 ")
            compose.waitForIdle()

            assertEquals("내일 오전 휴강", app.graph.quickNote.state.value.text)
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

    /** The day stays, as a new day turns the "할 일" list and home with it. */
    @Test
    fun `a clock set within the day turns home at once`() {
        var now = Instant.parse("2026-03-04T01:00:00Z")
        val graph = AppGraph(app, clock = TestClock { now }) { error("home reads no link") }
        val following = CoroutineScope(Dispatchers.IO).launch { graph.home.board.collect {} }
        try {
            runBlocking { withTimeout(TIMEOUT) { graph.home.board.filterNotNull().first() } }

            now = Instant.parse("2026-03-04T02:00:00Z")
            app.sendBroadcast(Intent(Intent.ACTION_TIME_CHANGED))
            shadowOf(Looper.getMainLooper()).idle()

            runBlocking { withTimeout(TIMEOUT) { graph.home.board.filterNotNull().first { it.now == now } } }
        } finally {
            runBlocking { following.cancelAndJoin() }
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
