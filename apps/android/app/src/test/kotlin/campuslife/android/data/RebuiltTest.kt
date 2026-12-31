package campuslife.android.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.wire.AttachmentRole
import campuslife.wire.CaptureLink
import campuslife.wire.CaptureLinkType
import campuslife.wire.CloudPolicy
import campuslife.wire.CourseFields
import campuslife.wire.CreateItem
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.MutableEntity
import campuslife.wire.Mutation
import campuslife.wire.MutationOutcome
import campuslife.wire.MutationResult
import campuslife.wire.Origin
import campuslife.wire.OriginType
import java.time.Duration
import java.util.UUID
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/**
 * The ids, the revs and the tombstones the rows have from the first day are enough to make the store again on an empty phone
 * (#311). It is made here as a backup would make it: each time from what is newer than the last change_seq, and no more.
 */
@RunWith(AndroidJUnit4::class)
class RebuiltTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val time = PhoneTime()

    @Test
    fun `an empty phone given what is newer each time holds the same rows, and answers what comes next the same`() {
        Phone(folder.newFolder("first"), time).use { phone ->
            Phone(folder.newFolder("rebuilt"), time).use { rebuilt ->
                val course = phone.course("자료구조")
                val trashed = phone.course("지울 과목")
                phone.photo("남을 사진", trashed)
                val kept = phone.stored()
                phone.photo("지울 사진", course)
                val purged = (phone.stored() - kept).single()
                phone.owner.look()
                val firstSeq = phone.copyNewer(rebuilt, than = 0)

                phone.items.patch(EntityRef(MutableEntity.ITEM, course), UserData.Drawn(mapOf("title" to JsonPrimitive("자료구조")))) { mapOf("title" to JsonPrimitive("알고리즘")) }
                phone.items.delete(EntityRef(MutableEntity.ITEM, trashed))
                phone.owner.purge(purged)
                phone.owner.look()
                time.pass(Duration.ofDays(31))
                phone.owner.look()
                assertTrue("the trashed course is gone for good", phone.db.ask("SELECT id FROM tombstone").contains(listOf(trashed)))
                phone.copyNewer(rebuilt, than = firstSeq)
                rebuilt.db.owner().begin(phone.owner.identity())

                assertEquals(phone.rows(), rebuilt.rows())
                assertEquals(phone.stored(), rebuilt.stored())

                val next = listOf(
                    CreateItem(id(1), course, ItemData(ItemKind.COURSE, "자료구조", fields = CourseFields().toJson())),
                    CreateItem(id(2), course, ItemData(ItemKind.COURSE, "다른 과목", fields = CourseFields().toJson())),
                    CreateItem(id(3), trashed, ItemData(ItemKind.COURSE, "지울 과목", fields = CourseFields().toJson())),
                    CreateItem(id(4), id(5), ItemData(ItemKind.COURSE, "새 과목", fields = CourseFields().toJson())),
                )
                val answers = next.map { phone.answer(it) }
                assertEquals(listOf(MutationOutcome.APPLIED, MutationOutcome.REJECTED, MutationOutcome.APPLIED, MutationOutcome.APPLIED), answers.map { it.result })
                assertEquals(answers, next.map { rebuilt.answer(it) })
                assertEquals(phone.rows(), rebuilt.rows())
            }
        }
    }

    /** What the owner answers [mutation], a refusal too. */
    private fun Phone.answer(mutation: Mutation): MutationResult = try {
        owner.write { apply(mutation) }
    } catch (refused: NotApplied) {
        refused.result
    }

    /** The tables a backup reads. */
    private fun Phone.rows() = db.everything().filterKeys { it in setOf("entity_cache", "tombstone", "created_content", "owner") }

    /** Gives [to] each row and tombstone of this phone whose rev is over [than], and the originals; returns the change_seq by now. */
    private fun Phone.copyNewer(to: Phone, than: Long): Long {
        for ((entity, id, rev, data) in db.ask("SELECT entity, id, rev, data FROM entity_cache WHERE rev > $than")) {
            to.db.cache().put(CachedRow(entity!!, id!!, rev!!.toLong(), data!!))
            to.db.owner().removeTombstone(entity, id)
            copyCreated(to, entity, id)
        }
        for ((entity, id, rev, purgedAt) in db.ask("SELECT entity, id, rev, purged_at FROM tombstone WHERE rev > $than")) {
            to.db.owner().put(TombstoneRow(entity!!, id!!, rev!!.toLong(), purgedAt))
            to.db.cache().remove(entity, id)
            copyCreated(to, entity, id)
        }
        blobs.copyRecursively(to.blobs, overwrite = true)
        to.blobs.listFiles().orEmpty().filter { it.name !in stored() }.forEach { it.delete() }
        return db.owner().changeSeq()
    }

    private fun Phone.copyCreated(to: Phone, entity: String, id: String) {
        val content = db.owner().createdContent(entity, id) ?: return
        if (to.db.owner().createdContent(entity, id) == null) to.db.owner().remember(CreatedRow(entity, id, content))
    }

    private fun Phone.course(title: String): String = items.create(ItemData(ItemKind.COURSE, title, fields = CourseFields().toJson()))

    private fun Phone.photo(content: String, about: String) = captures.capture(
        Origin(OriginType.CAMERA),
        listOf(Captures.Incoming({ content.byteInputStream() }, Captures.NewFile(AttachmentRole.PHOTO, CloudPolicy.LOCAL_ONLY, declaredMime = "image/jpeg"))),
        listOf(CaptureLink(CaptureLinkType.ABOUT, "item:$about")),
    )

    private fun id(n: Int): String = UUID(0x4000L, Long.MIN_VALUE + n).toString()
}
