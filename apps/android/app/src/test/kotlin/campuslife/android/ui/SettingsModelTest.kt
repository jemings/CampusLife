package campuslife.android.ui

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.data.LocalCleanup
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** The settings screen's model: decision 8's settings and "free up space", and decision 12's screen-lock warning. */
@RunWith(AndroidJUnit4::class)
class SettingsModelTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val rigs = mutableListOf<SettingsRig>()

    @After
    fun close() = rigs.forEach(SettingsRig::close)

    @Test
    fun `the screen shows the settings, the copies waiting for a backup, and a phone with no screen lock`() {
        val rig = rig(secure = false)
        rig.settings.retentionDays = 30
        rig.committed("abc")

        rig.model.load()

        assertEquals(
            SettingsModel.State(retentionDays = 30, largeBlobsOnMetered = false, deviceSecure = false, waitingForBackup = 1),
            rig.model.state.value,
        )
    }

    @Test
    fun `what the user sets is kept and shown`() {
        val rig = rig()
        rig.model.load()

        rig.model.setRetentionDays(14)
        rig.model.setLargeBlobsOnMetered(true)

        assertEquals(14, rig.settings.retentionDays)
        assertEquals(true, rig.settings.largeBlobsOnMetered)
        assertEquals(14, rig.model.state.value.retentionDays)
        assertEquals(true, rig.model.state.value.largeBlobsOnMetered)
        assertTrue(rig.model.state.value.deviceSecure)
    }

    @Test
    fun `free up space shows what would go and its warnings first, and drops nothing until the user confirms`() {
        val rig = rig()
        val sha = rig.committed("abc")
        rig.model.load()

        rig.model.askToFree()

        assertEquals(LocalCleanup.Plan(files = 1, bytes = 3, notBackedUp = setOf(sha), previousHubOnly = emptySet(), copies = setOf(sha)), rig.model.state.value.freeing)
        assertTrue(rig.files.has(sha))

        rig.model.confirmFree(rig.shown())

        assertFalse(rig.files.has(sha))
        assertNull(rig.model.state.value.freeing)
        assertEquals(1, rig.model.state.value.freed)
        assertEquals(0, rig.model.state.value.waitingForBackup)
    }

    @Test
    fun `free up space the user cancels drops nothing`() {
        val rig = rig()
        val sha = rig.committed("abc")
        rig.model.load()

        rig.model.askToFree()
        val shown = rig.shown()
        rig.model.cancelFree()
        rig.model.confirmFree(shown)

        assertTrue(rig.files.has(sha))
        assertNull(rig.model.state.value.freeing)
        assertNull(rig.model.state.value.freed)
    }

    @Test
    fun `free up space drops what the dialog showed, not a capture a pass acknowledged meanwhile`() {
        val rig = rig()
        val warned = rig.committed("abc")
        rig.model.load()
        rig.model.askToFree()
        val later = rig.committed("de")

        rig.model.confirmFree(rig.shown())

        assertFalse(rig.files.has(warned))
        assertTrue(rig.files.has(later))
        assertEquals(1, rig.model.state.value.freed)
    }

    @Test
    fun `free up space keeps a copy the dialog did not warn of as only on the previous Hub, and asks about it the next time`() {
        val rig = rig()
        val sha = rig.committed("abc")
        rig.model.askToFree()
        rig.movedHub()

        rig.model.confirmFree(rig.shown())

        assertTrue(rig.files.has(sha))
        assertEquals(0, rig.model.state.value.freed)
        rig.model.askToFree()
        assertEquals(setOf(sha), rig.model.state.value.freeing?.previousHubOnly)
    }

    @Test
    fun `the user confirms what the dialog showed them, though what would go was read again behind it`() {
        val rig = rig()
        val sha = rig.committed("abc")
        rig.model.askToFree()
        val shown = rig.shown()
        val later = rig.committed("de")
        rig.model.askToFree()
        assertEquals(setOf(sha, later), rig.shown().copies)

        rig.model.confirmFree(shown)

        assertFalse(rig.files.has(sha))
        assertTrue(rig.files.has(later))
        assertEquals(1, rig.model.state.value.freed)
    }

    /** What the dialog shows now. */
    private fun SettingsRig.shown(): LocalCleanup.Plan = checkNotNull(model.state.value.freeing)

    private fun rig(secure: Boolean = true) = SettingsRig(folder.newFolder(), secure).also { rigs += it }
}
