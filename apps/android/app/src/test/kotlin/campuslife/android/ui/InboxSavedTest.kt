package campuslife.android.ui

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.ui.InboxModel.Begun
import campuslife.android.ui.InboxModel.Make
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** What the process before saved, and what another build did: the build is updated while the process is gone. */
@RunWith(AndroidJUnit4::class)
class InboxSavedTest {
    @Test
    fun `a kind this build does not offer is left out, and the rest is there`() {
        for (kind in listOf("hologram", "note", "announcement", "exam")) {
            val saved = Begun(makes = mapOf(FIRST to Make("3주차 판서", kind), SECOND to Make("공지", "opportunity"))).toBundle()

            assertEquals(Begun(makes = mapOf(FIRST to Make("3주차 판서"), SECOND to Make("공지", "opportunity"))), begunOf(saved))
        }
    }

    @Test
    fun `the course chosen for an assignment is there`() {
        val begun = Begun(makes = mapOf(FIRST to Make("보고서", "assignment", course = SECOND)))

        assertEquals(begun, begunOf(begun.toBundle()))
    }

    @Test
    fun `a title no Item can have is not saved, and the rest is`() {
        val makes = mapOf(FIRST to Make("가".repeat(100_001), "task"), SECOND to Make("가".repeat(100_000), "task"))

        assertEquals(Begun(makes = makes - FIRST), begunOf(Begun(makes = makes).toBundle()))
    }

    @Test
    fun `what was being stored comes back as asked, and a failure told does not`() {
        val makes = mapOf(FIRST to Make("3주차 판서", "task"))

        val back = begunOf(Begun(makes = makes, storing = setOf(FIRST), failed = mapOf(SECOND to InboxModel.Failure.NOT_STORED)).toBundle())

        assertEquals(Begun(makes = makes, asked = setOf(FIRST)), back)
    }

    private companion object {
        val FIRST = HubRows.id(1)
        val SECOND = HubRows.id(2)
    }
}
