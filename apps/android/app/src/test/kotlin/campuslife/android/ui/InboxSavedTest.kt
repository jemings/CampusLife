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
    fun `a kind this build does not know is left out, and the rest is there`() {
        val saved = Begun(makes = mapOf(FIRST to Make("3주차 판서", "note"), SECOND to Make("공지", "announcement"))).toBundle()
        saved.getBundle("makes")!!.getBundle(FIRST)!!.putString("kind", "hologram")

        assertEquals(Begun(makes = mapOf(FIRST to Make("3주차 판서"), SECOND to Make("공지", "announcement"))), begunOf(saved))
    }

    @Test
    fun `what was being stored comes back as asked, and a failure told does not`() {
        val makes = mapOf(FIRST to Make("3주차 판서", "note"))

        val back = begunOf(Begun(makes = makes, storing = setOf(FIRST), failed = setOf(SECOND)).toBundle())

        assertEquals(Begun(makes = makes, asked = setOf(FIRST)), back)
    }

    private companion object {
        val FIRST = HubRows.id(1)
        val SECOND = HubRows.id(2)
    }
}
