package campuslife.android.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.capture.Shares
import campuslife.wire.AttachmentRole
import campuslife.wire.CloudPolicy
import campuslife.wire.ItemKind
import campuslife.wire.Origin
import campuslife.wire.OriginType
import java.io.IOException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** An Item made of a Capture takes it out of the Inbox, the one list that shows it, so the Item has to say what it said. */
@RunWith(AndroidJUnit4::class)
class ReviewWordsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var phone: Phone
    private lateinit var review: Review

    @Before
    fun open() {
        phone = Phone(folder.root)
        review = Review(phone.owner, phone.files)
    }

    @After
    fun close() = phone.close()

    private fun share(text: String): String = Shares(phone.captures).keep(Origin(OriginType.SHARE), text, emptyList())!!

    private fun make(capture: String, kind: ItemKind = ItemKind.TASK): String = review.makeItem(capture, "제목", kind)!!

    private fun bodyOfItem(id: String): String? = phone.items.item(id)!!.row["body"]?.jsonPrimitive?.content

    private fun waiting(): List<String> = runBlocking { review.observe().first() }.captures.map { it.id }

    @Test
    fun `an Item has the note, the text and the address of its Capture, and the original stays as it was`() {
        val text = Captures.Incoming({ "공유한 글\n둘째 줄".byteInputStream() }, Captures.NewFile(AttachmentRole.TEXT, CloudPolicy.LOCAL_ONLY))
        val all = phone.captures.capture(Origin(OriginType.SHARE), listOf(text), url = "https://example.invalid/a", userNote = "내 메모")

        val item = make(all)

        assertEquals("내 메모\n\n공유한 글\n둘째 줄\n\nhttps://example.invalid/a", bodyOfItem(item))
        assertEquals(null, review.beyondBody(item))
        assertEquals("공유한 글\n둘째 줄", phone.files.file(phone.files.all().single()).readText())
    }

    @Test
    fun `each word of a Capture alone comes over, and one without words leaves the body out`() {
        val note = phone.captures.capture(Origin(OriginType.MANUAL), emptyList(), userNote = "내일 휴강")
        val photo = Captures.Incoming({ "사진".byteInputStream() }, Captures.NewFile(AttachmentRole.PHOTO, CloudPolicy.LOCAL_ONLY))
        val picture = phone.captures.capture(Origin(OriginType.CAMERA), listOf(photo))

        assertEquals("내일 휴강", bodyOfItem(make(note)))
        assertEquals("https://example.invalid/b", bodyOfItem(make(share("https://example.invalid/b"), ItemKind.OPPORTUNITY)))
        assertEquals("동아리 모집", bodyOfItem(make(share("동아리 모집"), ItemKind.OPPORTUNITY)))
        assertEquals(null, bodyOfItem(make(picture)))
    }

    @Test
    fun `a text longer than a body may be leaves its beginning there and says so, and the whole is read from the Item`() {
        val whole = (1..20_000).joinToString("\n") { "공유한 글의 %05d번째 줄".format(it) }

        val item = make(share(whole))

        val body = bodyOfItem(item)!!
        val (beginning, told) = body.split("\n\n(")
        assertTrue(whole.startsWith(beginning))
        assertTrue("the body says that it is cut: $told", told.contains("여기까지만"))
        assertTrue("${bytesOf(body)} bytes", bytesOf(body) in TEXT_BYTES - 10..TEXT_BYTES)
        assertEquals(whole, review.beyondBody(item))
    }

    @Test
    fun `no Item is made while the text cannot be read, and the Capture waits on`() {
        val capture = share("동아리 모집")
        val original = phone.files.file(phone.files.all().single())
        val rows = phone.db.everything()
        val bytes = original.readBytes()

        for (unreadable in listOf({ original.delete() }, { original.writeBytes(byteArrayOf(0x41, 0xFF.toByte())) })) {
            unreadable()
            assertThrows(IOException::class.java) { make(capture) }
        }

        assertEquals(rows, phone.db.everything())
        assertEquals(listOf(capture), waiting())
        original.writeBytes(bytes)
        assertEquals("동아리 모집", bodyOfItem(make(capture)))
        assertEquals(emptyList<String>(), waiting())
    }
}
