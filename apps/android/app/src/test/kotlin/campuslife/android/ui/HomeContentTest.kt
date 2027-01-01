package campuslife.android.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.CampusLifeApplication
import campuslife.android.R
import campuslife.android.agenda.AgendaList
import campuslife.android.data.StoreFolder
import campuslife.android.ui.HomeFixtures.board
import campuslife.android.ui.HomeFixtures.course
import campuslife.android.ui.HomeFixtures.row
import campuslife.android.ui.HomeFixtures.slot
import campuslife.wire.ItemKind
import campuslife.wire.Progress
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** What home says and what pressing on it asks for (#15 decisions 5, 17 and 18), in one column. */
@RunWith(AndroidJUnit4::class)
class HomeContentTest {
    @get:Rule
    val compose = createComposeRule()

    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()
    private val pressed = mutableListOf<String>()
    private var shown by mutableStateOf(HomeShown(null))
    private val wednesday = course("자료구조", slot(listOf(3), "09:00", "10:15"))

    @Test
    fun `the class to come says its time, one on another day its day too, and one going on that it is on`() {
        show(HomeShown(board("2026-03-04T08:59", wednesday)))
        sees(text(R.string.home_class_next), "09:00 ~ 10:15 · 301호")

        shown = HomeShown(board("2026-03-04T09:00", wednesday))
        sees(text(R.string.home_class_now), "09:00 ~ 10:15 · 301호")

        shown = HomeShown(board("2026-03-04T10:15", wednesday))
        sees(text(R.string.home_class_next), "3/11(수) 09:00 ~ 10:15 · 301호")

        shown = HomeShown(board("2026-06-30T09:00", wednesday))
        sees(text(R.string.home_no_class))
        compose.onNodeWithTag(HOME_RECORD).assertDoesNotExist()
    }

    @Test
    fun `start recording asks for the course of the class shown, and while one records leads to it instead`() {
        show(HomeShown(board("2026-03-04T08:59", wednesday)))
        compose.onNodeWithTag(HOME_RECORD).performClick()
        assertEquals(listOf("record id of 자료구조"), pressed)

        shown = shown.copy(recording = true)
        compose.onNodeWithTag(HOME_RECORD).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.home_recording)).performClick()

        assertEquals("go RECORD", pressed.last())
        assertEquals(2, pressed.size)
    }

    @Test
    fun `a refused microphone is said beside the button`() {
        show(HomeShown(board("2026-03-04T08:59", wednesday), microphoneRefused = true))

        sees(text(R.string.record_microphone_needed))
    }

    @Test
    fun `each quick action and each number asks for its own`() {
        show(HomeShown(board("2026-03-04T08:59", wednesday)))

        for (each in listOf(R.string.home_note, R.string.capture_photo, R.string.capture_import)) press(text(each))
        for (each in listOf(R.string.home_this_week, R.string.home_remaining, R.string.home_awaiting)) press(text(each))

        assertEquals(listOf("note", "photo", "import", "go CAMPUS", "go AGENDA", "go INBOX"), pressed)
    }

    @Test
    fun `that a damaged database was moved aside is said above all else, until the user read it`() {
        val kept = StoreFolder.Damaged(Instant.parse("2026-03-02T01:00:00Z"), read = false)
        show(HomeShown(board("2026-03-04T08:59", wednesday), damaged = listOf(kept)))

        sees(text(R.string.damaged_kept))
        press(text(R.string.damaged_read))
        assertEquals(listOf("damaged read"), pressed)

        shown = shown.copy(damaged = listOf(kept.copy(left = false)))
        sees(text(R.string.damaged_gone))
        compose.onNodeWithText(text(R.string.damaged_kept)).assertDoesNotExist()

        shown = shown.copy(damaged = emptyList())
        for (words in listOf(R.string.damaged_kept, R.string.damaged_gone)) compose.onNodeWithText(text(words)).assertDoesNotExist()
    }

    /** Above the class, as what was lost is: nobody looks into the settings by themselves (#312). */
    @Test
    fun `that there was no backup for long is said until there is one, with the way to why`() {
        show(HomeShown(board("2026-03-04T08:59", wednesday), backupLate = true))

        sees(text(R.string.backup_rows_late))
        press(text(R.string.backup_open))
        assertEquals(listOf("backup"), pressed)

        shown = shown.copy(backupLate = false)
        compose.onNodeWithText(text(R.string.backup_rows_late)).assertDoesNotExist()
    }

    @Test
    fun `cards to review today are a line that leads to them, and none is no line`() {
        show(HomeShown(board("2026-03-04T08:59", wednesday), cardsDue = 3))

        press(app.getString(R.string.home_cards_due, 3))
        assertEquals(listOf("go CARDS"), pressed)

        shown = shown.copy(cardsDue = 0)
        compose.onNode(hasText("카드", substring = true)).assertDoesNotExist()
    }

    /** Decision 17: a check here would leave two places its 되돌리기 ends. */
    @Test
    fun `a row of today is read here and opened where it is changed`() {
        val agenda = AgendaList(mapOf(AgendaList.Bucket.TODAY to listOf(row("a", ItemKind.TASK, Progress.COMPLETED, title = "보고서"))))
        show(HomeShown(board("2026-03-04T08:59", wednesday, agenda = agenda)))

        press("보고서")

        compose.onNode(hasText("보고서") and hasText(text(R.string.progress_completed), substring = true)).assertExists()
        compose.onAllNodes(isToggleable()).assertCountEquals(0)
        assertEquals(listOf("open a"), pressed)
    }

    @Test
    fun `how the last quick note ended is said, a failure too`() {
        show(HomeShown(board("2026-03-04T08:59"), noteKept = true))
        sees(text(R.string.capture_kept))

        shown = shown.copy(noteKept = false)
        sees(text(R.string.capture_failed))
    }

    @Test
    fun `before anything is read home loads, and quick actions work already`() {
        show(HomeShown(null))

        sees(text(R.string.agenda_loading))
        press(text(R.string.home_note))
        assertEquals(listOf("note"), pressed)
    }

    private fun show(first: HomeShown) {
        shown = first
        compose.setContent { HomeContent(ONE_PANE, shown, actions) }
    }

    private fun sees(vararg texts: String) {
        for (each in texts) compose.onNodeWithText(each).assertExists()
    }

    private fun press(text: String) {
        compose.onNodeWithTag(HOME_LIST).performScrollToNode(hasText(text))
        compose.onNodeWithText(text).performScrollTo().performClick()
    }

    private fun text(id: Int): String = app.getString(id)

    private val actions = HomeActions(
        onRecord = { pressed += "record $it" },
        onPhoto = { pressed += "photo" },
        onImport = { pressed += "import" },
        onNote = { pressed += "note" },
        onOpenItem = { pressed += "open $it" },
        onGo = { pressed += "go $it" },
        onDamagedRead = { pressed += "damaged read" },
        onBackup = { pressed += "backup" },
    )
}
