package campuslife.android.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.wire.CourseFields
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.MutableEntity
import campuslife.wire.Origin
import campuslife.wire.OriginType
import campuslife.wire.Progress
import campuslife.wire.TaskFields
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** SQLite takes a row of any length, and Android reads none back that is over the 2 MB of a CursorWindow. */
@RunWith(AndroidJUnit4::class)
class TextsTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `a row that could not be read again is not written, and every list reads on`() {
        Phone(folder.root).use { phone ->
            val note = "가".repeat(700_000)
            phone.captures.capture(Origin(OriginType.MANUAL), emptyList(), userNote = "짧은 기록")
            val course = phone.items.create(ItemData(ItemKind.COURSE, "과목", fields = CourseFields().toJson()))
            val rows = phone.db.everything()

            assertThrows(Exception::class.java) { phone.captures.capture(Origin(OriginType.MANUAL), emptyList(), userNote = note) }
            assertThrows(Exception::class.java) { phone.items.create(ItemData(ItemKind.COURSE, note, fields = CourseFields().toJson())) }

            assertEquals(rows, phone.db.everything())
            assertEquals(listOf(course), phone.items.items().map { it.id })
            assertEquals(1, phone.db.cache().rowsOf("capture").size)
        }
    }

    /** Each edit is short enough to be read again, and the row they make together is not. */
    @Test
    fun `an edit that makes a row too long to be read again is refused`() {
        Phone(folder.root).use { phone ->
            val half = "가".repeat(400_000)
            val id = phone.items.create(ItemData(ItemKind.TASK, "보고서", body = half, fields = TaskFields(Progress.PLANNED).toJson()))
            val drawn = UserData.Drawn(mapOf("title" to JsonPrimitive("보고서")), phone.items.item(id)!!.mark)
            val rows = phone.db.everything()

            assertThrows(IllegalStateException::class.java) {
                phone.items.patch(EntityRef(MutableEntity.ITEM, id), drawn) { mapOf("title" to JsonPrimitive(half)) }
            }

            assertEquals(rows, phone.db.everything())
            assertEquals("보고서", phone.items.items().single().title)
        }
    }

    /** An edit is in a row of the Outbox with the value it goes over, and that row is over the limit before the Item's is. */
    @Test
    fun `an edit whose row of the Outbox alone would be too long is refused`() {
        Phone(folder.root).use { phone ->
            val (long, other) = listOf("가".repeat(380_000), "나".repeat(380_000))
            val id = phone.items.create(ItemData(ItemKind.TASK, long, fields = TaskFields(Progress.PLANNED).toJson()))
            val drawn = UserData.Drawn(mapOf("title" to JsonPrimitive(long)), phone.items.item(id)!!.mark)
            val rows = phone.db.everything()

            assertThrows(IllegalStateException::class.java) {
                phone.items.patch(EntityRef(MutableEntity.ITEM, id), drawn) { mapOf("title" to JsonPrimitive(other)) }
            }

            assertEquals(rows, phone.db.everything())
            assertEquals(long, phone.items.items().single().title)
        }
    }

    /** As long as each may be: the title before and after an edit are in one row of the Outbox. */
    @Test
    fun `an Item whose texts are all as long as they may be is written, edited and read`() {
        Phone(folder.root).use { phone ->
            val (long, other) = listOf("가".repeat(100_000), "나".repeat(100_000))
            val id = phone.items.create(ItemData(ItemKind.TASK, long, body = long, fields = TaskFields(Progress.PLANNED).toJson()))
            val drawn = UserData.Drawn(mapOf("title" to JsonPrimitive(long)), phone.items.item(id)!!.mark)

            phone.items.patch(EntityRef(MutableEntity.ITEM, id), drawn) { mapOf("title" to JsonPrimitive(other)) }

            assertEquals(other, phone.items.items().single().title)
            assertEquals(2, phone.db.outbox().all().size)
        }
    }

    @Test
    fun `a text is too long from its first byte over the limit, whatever it is written in`() {
        for (letter in listOf("a", "é", "가", "😀")) {
            val most = TEXT_BYTES / bytesOf(letter)
            assertFalse(letter, isTooLong(letter.repeat(most)))
            assertTrue(letter, isTooLong(letter.repeat(most) + letter))
        }
    }

    @Test
    fun `the pieces of a text are the text, each short enough and none ending within a letter`() {
        val family = "👩‍👩‍👧‍👦"
        val texts = listOf("", "한 줄", "가".repeat(25), "첫 줄\n둘째\n셋째 줄은 조금 더 깁니다\n", family.repeat(3), "\n\n\n\n\n\n\n\n\n\n\n\n")
        for (text in texts) {
            val pieces = piecesOf(text, 12)

            assertEquals(text, pieces.joinToString(""))
            assertTrue("$pieces", pieces.all { it.length <= 12 })
        }
        assertEquals(listOf(family, family, family), piecesOf(family.repeat(3), 12))
        assertEquals(listOf("첫 줄\n둘째\n", "셋째 줄"), piecesOf("첫 줄\n둘째\n셋째 줄", 8))
    }

    @Test
    fun `a body cut short ends within no letter`() {
        val body = bodyOf("a" + "😀".repeat(100_000))

        assertEquals("a" + "😀".repeat((body.substringBefore("\n\n(").length - 1) / 2), body.substringBefore("\n\n("))
        assertFalse(isTooLong(body))
    }
}
