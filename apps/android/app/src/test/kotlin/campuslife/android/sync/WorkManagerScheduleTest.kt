package campuslife.android.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class WorkManagerScheduleTest {
    @Test
    fun `what is asked before WorkManager can be set up is dropped, and what is asked after reaches it`() {
        val notYet = WorkManagerSchedule { throw IllegalStateException("WorkManager is not initialized properly") }
        notYet.requestSync()
        notYet.keepPeriodic()
        notYet.requestLarge()
        notYet.stopUntilUserActs()

        val recorded = RecordedSchedule()
        val up = WorkManagerSchedule { recorded }
        up.requestSync()
        up.keepPeriodic()
        up.requestLarge()
        up.stopUntilUserActs()

        assertEquals(RecordedSchedule(large = 1, stops = 1, syncs = 1, periodic = 1), recorded)
    }

    @Test
    fun `only WorkManager not being set up is dropped`() {
        val failing = WorkManagerSchedule { throw IllegalArgumentException("another fault") }
        assertThrows(IllegalArgumentException::class.java) { failing.keepPeriodic() }

        val refusing = WorkManagerSchedule {
            object : SyncSchedule by RecordedSchedule() {
                override fun keepPeriodic() = throw IllegalStateException("a fault of the call itself")
            }
        }
        assertThrows(IllegalStateException::class.java) { refusing.keepPeriodic() }
    }
}
