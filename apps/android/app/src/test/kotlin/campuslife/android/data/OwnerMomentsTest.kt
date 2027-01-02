package campuslife.android.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.owner.BackupFiles
import campuslife.owner.Said
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** What a backup reads of the owner's tables (D54, D58). */
@RunWith(AndroidJUnit4::class)
class OwnerMomentsTest {
    @get:Rule
    val folder = TemporaryFolder()

    /** Two writes for a row: it is made, and deleted for good by turns. Each leaves the three tables and the count in step. */
    private fun CampusLifeDatabase.write(number: Int) = inTransaction {
        owner().countUp()
        val rev = owner().changeSeq()
        val id = "id-${number / 2}"
        if (number % 2 == 0) {
            cache().put(CachedRow("item", id, rev, """{"id":"$id","text":"synthetic"}"""))
            owner().remember(CreatedRow("item", id, "0".repeat(64)))
        } else if (number % 4 == 1) {
            cache().remove("item", id)
            owner().put(TombstoneRow("item", id, rev, null))
        } else {
            cache().put(CachedRow("item", id, rev, """{"id":"$id","text":"again"}"""))
        }
    }

    /** A write comes before each statement of the reading in turn: it is whole in what was read, or not in it at all. */
    @Test
    fun `the rows are those of one moment, whenever a write comes`() {
        val reader = Thread.currentThread()
        var before = -1
        var statements = 0
        var comes: () -> Unit = {}
        Phone(folder.root) { if (Thread.currentThread() === reader && statements++ == before) comes() }.use { phone ->
            val moments = OwnerMoments(phone.owner)
            assertEquals(0, moments.read().rows.size)
            var written = 0
            repeat(6) { phone.db.write(written++) }
            val writers = mutableListOf<Thread>()
            comes = {
                // Where the reading holds the database the write waits for its end, and this does not wait for the write.
                writers += thread { phone.db.write(written++) }.also { it.join(300) }
            }
            do {
                before++
                statements = 0
                val moment = moments.read()

                // It looks at the last rev, at the ids and at what each was made with.
                BackupFiles(moment, Said("phone", "2026-03-02T00:00:00.000Z", null))
                assertEquals("before statement $before: a row of each two writes", (moment.changeSeq + 1) / 2, moment.rows.size.toLong())
                writers.forEach(Thread::join)
            } while (statements > before)
            assertTrue("$writers", writers.size > 4)
        }
    }

    @Test
    fun `it counts what was written and deleted since`() = Phone(folder.root).use { phone ->
        val moments = OwnerMoments(phone.owner)
        assertNull(runBlocking { moments.observeChangeSeq().first() })
        val epoch = moments.read().epoch
        repeat(4) { phone.db.write(it) }
        runBlocking {
            assertEquals(4L, moments.observeChangeSeq().first())
            assertEquals(listOf(2, 1, 0), listOf(0L, 2L, 4L).map { moments.observeChangedSince(epoch, it).first() })
            // The store was lost, whole or its last writes: the count says nothing of what there is now.
            assertEquals(listOf(2, 2, 2), listOf(null, "another", epoch).map { moments.observeChangedSince(it, if (it == epoch) 5 else 4).first() })
        }
    }
}
