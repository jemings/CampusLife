package campuslife.android.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.owner.Purge
import campuslife.wire.AttachmentRole
import campuslife.wire.CloudPolicy
import campuslife.wire.CourseFields
import campuslife.wire.CreateRecall
import campuslife.wire.Delete
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.MutableEntity
import campuslife.wire.MutationOutcome
import campuslife.wire.Origin
import campuslife.wire.OriginType
import campuslife.wire.Rating
import campuslife.wire.RecallData
import campuslife.wire.Restore
import java.time.Duration
import java.util.concurrent.CyclicBarrier
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** The phone as the owner (D50): who it is, that a write is whole, and what goes for good, when. */
@RunWith(AndroidJUnit4::class)
class OwnerDeviceTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val time = PhoneTime()
    private lateinit var phone: Phone

    @Before
    fun open() {
        phone = Phone(folder.root, time)
    }

    @After
    fun close() = phone.close()

    private fun startAgain() {
        phone.close()
        open()
    }

    @Test
    fun `the owner is made once and stays through every start`() {
        val made = phone.owner.identity()
        assertEquals(3, setOf(made.hubId, made.epoch, made.deviceId).size)

        startAgain()

        assertEquals(made, phone.owner.identity())
    }

    @Test
    fun `two starts at the same time make one owner`() {
        Phone(folder.root, time).use { other ->
            val barrier = CyclicBarrier(2)
            val made = arrayOfNulls<OwnerRow>(2)
            val starts = listOf(phone, other).mapIndexed { at, each ->
                thread {
                    barrier.await()
                    made[at] = each.owner.identity()
                }
            }
            starts.forEach { it.join() }

            assertNotEquals(null, made[0])
            assertEquals(made[0], made[1])
            assertEquals(1, phone.db.ask("SELECT * FROM owner").size)
        }
    }

    @Test
    fun `a write that fails half way stores nothing of what it applied`() {
        val kept = course("남는 과목")
        val before = phone.db.everything()

        assertThrows(IllegalStateException::class.java) {
            phone.owner.write {
                apply(Delete(Captures.newId(), MutableEntity.ITEM, kept))
                error("the process gave up")
            }
        }

        assertEquals(before, phone.db.everything())
    }

    @Test
    fun `what the owner refuses ends the write and leaves nothing`() {
        val before = phone.db.everything()

        val refused = assertThrows(NotApplied::class.java) {
            phone.owner.write {
                val made = course("함께 사라질 과목")
                apply(CreateRecall(Captures.newId(), Captures.newId(), RecallData(made, Rating.GOOD, time.instant())))
            }
        }

        assertEquals(MutationOutcome.REJECTED, refused.result.result)
        assertEquals(before["entity_cache"], phone.db.everything()["entity_cache"])
        assertEquals(emptyList<List<String?>>(), phone.db.everything()["mutation_outbox"])
    }

    /** What the user deleted is kept for thirty days, by the clock of the phone and by the time it ran. */
    @Test
    fun `an Item leaves the trash for good after thirty days, and what it held leaves with it`() {
        val gone = course("지운 과목")
        val kept = course("남은 과목")
        phone.items.delete(EntityRef(MutableEntity.ITEM, gone))

        daily(30)
        assertEquals(setOf(gone, kept), itemRows())
        daily(1)

        assertEquals(setOf(kept), itemRows())
        assertEquals(listOf(listOf(gone, null)), phone.db.ask("SELECT id, purged_at FROM tombstone"))
        assertEquals(emptyList<List<String?>>(), phone.db.ask("SELECT body FROM mutation_outbox WHERE body LIKE '%지운 과목%'"))
        assertEquals(emptyList<String>(), phone.db.broken())
    }

    @Test
    fun `a clock set months ahead lets nothing go, nor when it is set back`() {
        val deleted = course("지운 과목").also { phone.items.delete(EntityRef(MutableEntity.ITEM, it)) }
        daily(2)

        time.now += Duration.ofDays(200)
        phone.owner.look()
        startAgain()
        phone.owner.look()
        assertEquals(setOf(deleted), itemRows())

        time.now -= Duration.ofDays(200)
        daily(27)
        assertEquals(setOf(deleted), itemRows())

        daily(3)
        assertEquals(emptySet<String>(), itemRows())
    }

    /** What a phone in use for months knows to be thirty days old is not what was deleted yesterday. */
    @Test
    fun `a clock set months ahead lets nothing go on a phone that has long been in use`() {
        daily(40)
        val deleted = course("어제 지운 과목").also { phone.items.delete(EntityRef(MutableEntity.ITEM, it)) }
        daily(1)

        time.now += Duration.ofDays(200)
        daily(28)
        assertEquals(setOf(deleted), itemRows())

        daily(3)
        assertEquals(emptySet<String>(), itemRows())
    }

    @Test
    fun `an Item deleted while the clock was behind stays for thirty days that passed`() {
        time.now -= Duration.ofDays(365)
        val deleted = course("지운 과목").also { phone.items.delete(EntityRef(MutableEntity.ITEM, it)) }
        phone.owner.look()

        time.now += Duration.ofDays(365)
        daily(29)
        assertEquals(setOf(deleted), itemRows())

        daily(2)
        assertEquals(emptySet<String>(), itemRows())
    }

    @Test
    fun `an Item deleted while the clock was ahead goes once the clock gets there`() {
        time.now += Duration.ofDays(10)
        val deleted = course("지운 과목").also { phone.items.delete(EntityRef(MutableEntity.ITEM, it)) }
        time.now -= Duration.ofDays(10)

        daily(40)
        assertEquals(setOf(deleted), itemRows())

        daily(2)
        assertEquals(emptySet<String>(), itemRows())
    }

    @Test
    fun `the days a phone is off only have an Item go later`() {
        val deleted = course("지운 과목").also { phone.items.delete(EntityRef(MutableEntity.ITEM, it)) }
        daily(20)

        time.off(Duration.ofDays(60))
        phone.owner.look()
        startAgain()
        daily(9)
        assertEquals(setOf(deleted), itemRows())

        daily(2)
        assertEquals(emptySet<String>(), itemRows())
    }

    @Test
    fun `an Item taken out of the trash and deleted again has its thirty days anew`() {
        val item = course("지운 과목").also { phone.items.delete(EntityRef(MutableEntity.ITEM, it)) }
        daily(20)
        phone.owner.write { apply(Restore(Captures.newId(), MutableEntity.ITEM, item)) }
        phone.items.delete(EntityRef(MutableEntity.ITEM, item))

        daily(29)
        assertEquals(setOf(item), itemRows())

        daily(2)
        assertEquals(emptySet<String>(), itemRows())
    }

    @Test
    fun `the answers are kept for sixty days the phone ran`() {
        course("첫 과목")
        daily(30)
        val second = course("둘째 과목")
        fun answered() = phone.db.outbox().all().map { it.entityId }

        time.now += Duration.ofDays(500)
        phone.owner.look()
        time.now -= Duration.ofDays(500)
        daily(29)
        assertEquals(2, answered().size)

        daily(2)
        assertEquals(listOf(second), answered())
        assertEquals("the Items stay", 2, itemRows().size)
    }

    @Test
    fun `looks do not pile up`() {
        daily(200)
        repeat(50) {
            time.pass(Duration.ofMinutes(1))
            phone.owner.look()
        }

        val looks = phone.db.ask("SELECT * FROM owner_look").size
        assertEquals("$looks looks", true, looks in 60..64)
    }

    @Test
    fun `a phone that looks seldom lets an Item go at the first look thirty days after one that saw it deleted`() {
        val deleted = course("지운 과목").also { phone.items.delete(EntityRef(MutableEntity.ITEM, it)) }

        time.pass(Duration.ofDays(90))
        phone.owner.look()
        assertEquals("no look has seen it deleted before", setOf(deleted), itemRows())

        time.pass(Duration.ofDays(31))
        phone.owner.look()
        assertEquals(emptySet<String>(), itemRows())
    }

    @Test
    fun `a purge takes the rows and the file, and says what refused it`() {
        val photo = photo("사진")
        val sha256 = phone.stored().single()

        assertEquals(Purge.Refused(Purge.Why.NOTHING_HELD), phone.owner.purge("ab".repeat(32)))
        assertEquals(Purge.Purged(listOf(sha256)), phone.owner.purge(sha256))

        assertEquals(emptySet<String>(), phone.stored())
        assertEquals("the Capture stays without its file", Captures.Seal.SEALED, phone.captures.sealOf(photo))
        assertEquals(emptyList<List<String?>>(), phone.db.ask("SELECT * FROM entity_cache WHERE instr(data, '$sha256') > 0"))
        assertEquals(emptyList<List<String?>>(), phone.db.ask("SELECT * FROM mutation_outbox WHERE instr(body, '$sha256') > 0"))
        assertEquals(emptyList<String>(), phone.db.broken())
    }

    private fun course(title: String): String = phone.items.create(ItemData(ItemKind.COURSE, title, fields = CourseFields().toJson()))

    private fun photo(content: String): String = phone.captures.capture(
        Origin(OriginType.CAMERA),
        listOf(Captures.Incoming({ content.byteInputStream() }, Captures.NewFile(AttachmentRole.PHOTO, CloudPolicy.LOCAL_ONLY))),
    )

    /** [days] pass, and the phone looks on each. */
    private fun daily(days: Int) = repeat(days) {
        time.pass(Duration.ofDays(1))
        phone.owner.look()
    }

    private fun itemRows(): Set<String> = phone.db.cache().rowsOf("item").map { it.id }.toSet()
}
