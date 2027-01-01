package campuslife.android.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.owner.BackupFiles
import campuslife.owner.Said
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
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
    private fun CampusLifeDatabase.write(number: Int, padding: String) = inTransaction {
        owner().countUp()
        val rev = owner().changeSeq()
        val id = "id-${number / 2}"
        if (number % 2 == 0) {
            cache().put(CachedRow("item", id, rev, """{"id":"$id","text":"$padding"}"""))
            owner().remember(CreatedRow("item", id, "0".repeat(64)))
        } else if (number % 4 == 1) {
            cache().remove("item", id)
            owner().put(TombstoneRow("item", id, rev, null))
        } else {
            cache().put(CachedRow("item", id, rev, """{"id":"$id","text":"again"}"""))
        }
    }

    /** More rows than one window of a cursor holds: the platform asks the query again for each, and so sees what was written since. */
    @Test
    fun `the rows are those of one moment, whatever is written meanwhile`() {
        Phone(folder.root).use { phone ->
            val moments = OwnerMoments(phone.owner)
            assertEquals(0, moments.read().rows.size)
            val padding = "x".repeat(4_000)
            repeat(2_000) { phone.db.write(it, padding) }
            val over = AtomicBoolean()
            val failure = AtomicReference<Throwable>()
            val writer = thread {
                var number = 2_000
                try {
                    while (!over.get()) phone.db.write(number++, padding)
                } catch (thrown: Throwable) {
                    failure.set(thrown)
                }
            }
            val seqs = mutableListOf<Long>()
            try {
                repeat(20) {
                    val moment = moments.read()
                    // It looks at the last rev, at the ids and at what each was made with.
                    BackupFiles(moment, Said("phone", "2026-03-02T00:00:00.000Z", null))
                    assertEquals("a row of each two writes", (moment.changeSeq + 1) / 2, moment.rows.size.toLong())
                    seqs += moment.changeSeq
                }
            } finally {
                over.set(true)
                writer.join()
            }
            assertNull(failure.get())
            assertTrue("nothing was written meanwhile: $seqs", seqs.last() > seqs.first())
        }
    }

    @Test
    fun `it counts what was written and deleted since`() = Phone(folder.root).use { phone ->
        val moments = OwnerMoments(phone.owner)
        assertNull(runBlocking { moments.observeChangeSeq().first() })
        moments.read()
        repeat(4) { phone.db.write(it, "") }
        runBlocking {
            assertEquals(4L, moments.observeChangeSeq().first())
            assertEquals(listOf(2, 1, 0), listOf(0L, 2L, 4L).map { moments.observeChangedSince(it).first() })
        }
    }
}
