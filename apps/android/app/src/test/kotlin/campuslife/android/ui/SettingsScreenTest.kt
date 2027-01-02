package campuslife.android.ui

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.R
import campuslife.android.backup.Backup
import campuslife.android.backup.LastBackup
import campuslife.android.data.StoreFolder.Damaged
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SettingsScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun `it says that there is no backup, and that the data is in this phone alone`() {
        show()

        compose.onNodeWithText("아직 백업하지 않았습니다.", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("이 휴대폰에만", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(text(R.string.device_not_secure)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.settings_damaged)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.settings_unnamed)).assertDoesNotExist()
    }

    @Test
    fun `it says of which state the last backup is, and that the originals are in this phone alone`() {
        show(last = LastBackup.Made(Backup("a", "2026-03-04T15:30:00.000Z", 5, 4, "e"), isLate = true))

        compose.onNodeWithText("마지막 백업: 2026-03-05 00:30, 기록 4개").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(text(R.string.backup_rows_late)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("녹음·사진·파일 원본은 이 휴대폰에만", substring = true).performScrollTo().assertIsDisplayed()
        for (apart in listOf(R.string.settings_backup_none, R.string.settings_only_here)) compose.onNodeWithText(text(apart)).assertDoesNotExist()
    }

    /** That there is none, and that the rows are in this phone alone, is known only after a look or where there never was a repository. */
    @Test
    fun `what is not known of the last backup is not said`() {
        var last by mutableStateOf<LastBackup?>(null)
        val model = model()
        compose.setContent { SettingsScreen(model, last = last) }
        for ((known, says) in listOf(
            null to emptyList(),
            LastBackup.Unknown(isLookedFor = true) to listOf(R.string.backup_rows_unknown),
            LastBackup.Unknown(isLookedFor = false) to listOf(R.string.backup_rows_unknown_still),
            LastBackup.Apart(isCertain = true) to listOf(R.string.settings_backup_apart),
            LastBackup.Apart(isCertain = false) to listOf(R.string.settings_backup_apart_unknown),
            LastBackup.None(hadOne = true) to listOf(R.string.settings_backup_none),
            LastBackup.None(hadOne = false) to listOf(R.string.settings_backup_none),
        )) {
            last = known
            compose.waitForIdle()
            val all = listOf(R.string.backup_rows_unknown, R.string.backup_rows_unknown_still, R.string.settings_backup_apart, R.string.settings_backup_apart_unknown, R.string.settings_backup_none, R.string.settings_only_here, R.string.settings_originals_only_here)
            val isOnly = known == LastBackup.None(hadOne = false)
            assertEquals("$known", says + if (isOnly) R.string.settings_only_here else R.string.settings_originals_only_here, all.filter { compose.onAllNodesWithText(text(it)).fetchSemanticsNodes().isNotEmpty() })
        }
    }

    /** Nothing deletes them on its own: without a word they would only be space that is gone. */
    @Test
    fun `how many originals no row names is told, and that they stay`() {
        show(unnamed = 3)

        compose.onNodeWithText("원본 3개", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("직접 지우기 전에는 이 휴대폰에 그대로 둡니다", substring = true).assertIsDisplayed()
    }

    @Test
    fun `a phone with no screen lock is warned of`() {
        show(secure = false)

        compose.onNodeWithText(text(R.string.device_not_secure)).assertIsDisplayed()
    }

    @Test
    fun `each database moved aside is told with when it was found, read of or not`() {
        show(damaged = listOf(Damaged(Instant.parse("2026-03-04T15:30:00Z"), read = false), Damaged(Instant.parse("2026-03-02T01:00:00Z"), read = true)))

        compose.onNodeWithText(text(R.string.damaged_kept)).performScrollTo().assertIsDisplayed()
        for (at in listOf("2026-03-05 00:30", "2026-03-02 10:00")) compose.onNodeWithText(at, substring = true).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun `a database of which nothing was left is not said to be kept`() {
        show(damaged = listOf(Damaged(Instant.parse("2026-03-04T15:30:00Z"), read = false, left = false)))

        compose.onNodeWithText(text(R.string.damaged_gone)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("2026-03-05 00:30에 기록이 없어진 것을 발견했습니다.").performScrollTo().assertIsDisplayed()
        for (kept in listOf("두었지만", "따로 두었")) compose.onNodeWithText(kept, substring = true).assertDoesNotExist()
    }

    private fun show(secure: Boolean = true, damaged: List<Damaged> = emptyList(), unnamed: Int = 0, last: LastBackup? = LastBackup.None(hadOne = false)) {
        val model = model(secure, damaged, unnamed)
        compose.setContent { SettingsScreen(model, last = last) }
    }

    private fun model(secure: Boolean = true, damaged: List<Damaged> = emptyList(), unnamed: Int = 0) =
        SettingsModel({ secure }, { damaged }, {}, { unnamed }, CoroutineScope(Dispatchers.Unconfined)).also { it.load() }

    private fun text(id: Int): String = context.getString(id)
}
