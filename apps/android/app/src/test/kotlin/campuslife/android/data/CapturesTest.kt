package campuslife.android.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.data.Captures.Incoming
import campuslife.android.data.Captures.NewFile
import campuslife.android.data.Captures.Seal
import campuslife.wire.Attachment
import campuslife.wire.AttachmentRole
import campuslife.wire.Capture
import campuslife.wire.CaptureLink
import campuslife.wire.CaptureLinkType
import campuslife.wire.CloudPolicy
import campuslife.wire.CourseFields
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.MutableEntity
import campuslife.wire.Origin
import campuslife.wire.OriginType
import campuslife.wire.Progress
import campuslife.wire.TaskFields
import campuslife.wire.wireJson
import java.io.IOException
import java.text.Normalizer
import java.time.Duration
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** A Capture is rows of the owner from the moment it is finished (D50), and until then keeps every file it was given. */
@RunWith(AndroidJUnit4::class)
class CapturesTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val time = PhoneTime()
    private lateinit var phone: Phone
    private val captures get() = phone.captures

    @Before
    fun open() {
        phone = Phone(folder.root, time)
    }

    @After
    fun close() = phone.close()

    /** As a new process does after the old one died. */
    private fun startAgain() {
        phone.close()
        open()
    }

    @Test
    fun `a finished Capture is its row, its Attachments' and what it is about, with no file apart any more`() {
        val course = course("자료구조")
        val id = captures.open(Origin(OriginType.RECORD), links = listOf(about(course)))
        captures.addFile(id, ABC.byteInputStream(), PHOTO)
        captures.addFile(id, NIST_448.byteInputStream(), PHOTO.copy(role = AttachmentRole.FILE, filename = "강의.pdf"))
        assertEquals(emptyList<CachedRow>(), phone.db.cache().rowsOf("capture"))

        captures.seal(id)

        assertEquals(listOf(id), rowsOf("capture").map { it.id })
        val files = attachments()
        assertEquals(setOf(ABC_SHA to null, NIST_448_SHA to "강의.pdf"), files.map { it.blobSha256 to it.originalFilename }.toSet())
        assertEquals(files.map { "attachment:${it.id}|about|item:$course" }.toSet(), rowsOf("relation").map { it.id }.toSet())
        assertEquals(listOf(about(course)), captures.links(id))
        assertEquals(emptyList<LocalCapture>(), phone.db.captures().all())
        assertEquals(emptyList<LocalAttachment>(), phone.db.captures().attachments(id))
        assertEquals(phone.owner.identity().deviceId, wireJson.decodeFromString(Capture.serializer(), rowsOf("capture").single().data).deviceId)
    }

    /** What is of a lecture whose Item went for good must not wait for it: the photo stays, about nothing. */
    @Test
    fun `a Capture about an Item that is gone for good is taken without it`() {
        val (gone, there) = listOf(course("지운 과목"), course("남은 과목"))
        val id = captures.open(Origin(OriginType.RECORD), links = listOf(about(gone), about(there)))
        captures.addFile(id, ABC.byteInputStream(), PHOTO)
        phone.items.delete(EntityRef(MutableEntity.ITEM, gone))
        phone.owner.look()
        time.pass(Duration.ofDays(31))
        phone.owner.look()
        assertNull(phone.db.cache().get("item", gone))

        captures.seal(id)

        assertEquals(listOf(about(there)), captures.links(id))
        assertEquals(1, attachments().size)
    }

    @Test
    fun `the capture screen lists the last captures, the last made first, and those that still take files`() {
        val open = captures.open(Origin(OriginType.RECORD))
        time.pass(Duration.ofSeconds(1))
        val photo = photo(ABC)
        time.pass(Duration.ofSeconds(1))
        val link = captures.capture(Origin(OriginType.SHARE, app = "com.example.notes"), emptyList(), url = "https://example.invalid/notice")

        fun listed(limit: Int = Captures.RECENT) = runBlocking { captures.observeRecent(limit).first() }
        assertEquals(listOf(link to false, photo to false, open to true), listed().map { it.id to it.open })
        assertEquals(Captures.Listed(link, Origin(OriginType.SHARE, app = "com.example.notes"), time.instant(), open = false), listed().first())
        assertEquals("one that still takes files is not cut off", listOf(link, open), listed(limit = 1).map { it.id })
    }

    @Test
    fun `a capture about an Item is listed as such, and one that an Item was made of is not`() {
        val session = phone.items.create(ItemData(ItemKind.TASK, "강의", fields = TaskFields(Progress.PLANNED).toJson()))
        val file = Captures.Incoming({ "사진".byteInputStream() }, Captures.NewFile(AttachmentRole.PHOTO, CloudPolicy.LOCAL_ONLY))
        val inLecture = captures.capture(Origin(OriginType.CAMERA), listOf(file), links = listOf(CaptureLink(CaptureLinkType.ABOUT, "item:$session")))
        val alone = captures.capture(Origin(OriginType.CAMERA), listOf(file))
        val made = captures.capture(Origin(OriginType.CAMERA), listOf(file))
        Review(phone.owner, phone.files).makeItem(made, "할 일", ItemKind.TASK)

        assertEquals(mapOf(inLecture to true, alone to false, made to false), captures.listed().associate { it.id to it.ofItem })
    }

    @Test
    fun `a link names an item`() {
        for (to in listOf(SESSION, "tag:$SESSION", "item:${SESSION.uppercase()}")) {
            assertThrows(to, IllegalArgumentException::class.java) {
                captures.open(Origin(OriginType.CAMERA), links = listOf(CaptureLink(CaptureLinkType.ABOUT, to)))
            }
        }
        assertEquals(emptyList<LocalCapture>(), phone.db.captures().all())
    }

    @Test
    fun `a capture with no file, url or note is not finished, and is dropped instead`() {
        val id = captures.open(Origin(OriginType.RECORD))

        assertThrows(IllegalArgumentException::class.java) { captures.seal(id) }
        assertEquals(Seal.OPEN, captures.sealOf(id))

        captures.discard(id)

        assertNull(captures.sealOf(id))
        assertEquals(emptyList<CachedRow>(), rowsOf("capture"))
    }

    @Test
    fun `a capture of a url or a note alone is taken, and one of an empty note is not`() {
        captures.seal(captures.open(Origin(OriginType.SHARE), url = "https://campuslife.invalid/notice"))
        captures.seal(captures.open(Origin(OriginType.MANUAL), userNote = "과제 공지"))
        val empty = captures.open(Origin(OriginType.MANUAL), userNote = "")

        assertThrows(IllegalArgumentException::class.java) { captures.seal(empty) }
        assertEquals(2, rowsOf("capture").size)
        assertEquals(Seal.OPEN, captures.sealOf(empty))
    }

    @Test
    fun `a capture that holds a file, or is finished, is not dropped`() {
        val id = captures.open(Origin(OriginType.CAMERA))
        captures.addFile(id, ABC.byteInputStream(), PHOTO)

        assertThrows(IllegalStateException::class.java) { captures.discard(id) }
        assertEquals(1, captures.fileCount(id))
        captures.seal(id)
        assertThrows(IllegalStateException::class.java) { captures.discard(id) }

        assertEquals(Seal.SEALED, captures.sealOf(id))
        assertEquals(1, attachments().size)
    }

    @Test
    fun `the same bytes are kept once, under the sha256 of what came in`() {
        photo(ABC)
        photo(ABC)
        photo("")

        assertEquals(setOf(ABC_SHA, EMPTY_SHA), phone.stored())
        assertEquals(ABC, phone.files.file(ABC_SHA).readText())
        assertEquals(3, attachments().size)
    }

    @Test
    fun `a finished capture takes no more files, and finishing it again changes nothing`() {
        val id = captures.open(Origin(OriginType.CAMERA))
        captures.addFile(id, ABC.byteInputStream(), PHOTO)
        captures.seal(id)
        val before = phone.db.everything()

        captures.seal(id)
        assertThrows(IllegalStateException::class.java) { captures.addFile(id, NIST_448.byteInputStream(), PHOTO) }

        assertEquals(before, phone.db.everything())
    }

    /** The row of a file purged since is gone, and what the process asks for again is still no new Capture. */
    @Test
    fun `a capture finished and purged since stays finished`() {
        val id = photo(ABC)
        phone.owner.purge(ABC_SHA)

        assertEquals(Seal.SEALED, captures.sealOf(id))
        assertEquals(id, captures.capture(Origin(OriginType.CAMERA), listOf(Incoming({ ABC.byteInputStream() }, PHOTO)), id = id))
        assertEquals(emptyList<Attachment>(), attachments())
    }

    @Test
    fun `text is kept NFC, and a name as received only when it was not`() {
        fun decomposed(text: String) = Normalizer.normalize(text, Normalizer.Form.NFD)
        val name = decomposed("강의 자료.pdf")
        captures.capture(
            Origin(OriginType.SHARE, app = decomposed("학교 앱"), publisher = decomposed("학생처")),
            listOf(Incoming({ ABC.byteInputStream() }, PHOTO.copy(filename = name)), Incoming({ NIST_448.byteInputStream() }, PHOTO.copy(filename = "notes.txt"))),
            url = "https://campuslife.invalid/" + decomposed("공지"),
            userNote = decomposed("과제 공지"),
        )

        val capture = wireJson.decodeFromString(Capture.serializer(), rowsOf("capture").single().data)
        assertEquals(Origin(OriginType.SHARE, app = "학교 앱", publisher = "학생처"), capture.origin)
        assertEquals(listOf("https://campuslife.invalid/공지", "과제 공지"), listOf(capture.url, capture.userNote))
        assertEquals(setOf("강의 자료.pdf" to name, "notes.txt" to null), attachments().map { it.originalFilename to it.originalFilenameRaw }.toSet())
    }

    @Test
    fun `a capture made in one step whose file fails on the way leaves nothing`() {
        assertThrows(IOException::class.java) {
            captures.capture(
                Origin(OriginType.SHARE),
                listOf(Incoming({ ABC.byteInputStream() }, PHOTO), Incoming({ throw IOException("the provider went away") }, PHOTO)),
            )
        }
        assertThrows(IllegalArgumentException::class.java) { captures.capture(Origin(OriginType.SHARE), emptyList()) }

        assertEquals(emptyList<CachedRow>(), rowsOf("capture"))
        assertEquals(emptySet<String>(), phone.stored())
    }

    /** A process that died before it heard of its Capture asks again with the same id. */
    @Test
    fun `a capture asked for again after a new start is taken once`() {
        val id = Captures.newId()
        val origin = Origin(OriginType.CAMERA)
        captures.capture(origin, listOf(Incoming({ ABC.byteInputStream() }, PHOTO)), id = id)
        val before = phone.db.everything()

        startAgain()
        captures.capture(origin, listOf(Incoming({ error("its file is copied again") }, PHOTO)), id = id)

        assertEquals(before, phone.db.everything())
    }

    @Test
    fun `an open capture keeps its files through a new start`() {
        val id = captures.open(Origin(OriginType.RECORD))
        captures.addFile(id, ABC.byteInputStream(), PHOTO.copy(seq = 4))

        startAgain()
        phone.owner.look()

        assertEquals(listOf(id), captures.openIds(OriginType.RECORD))
        assertEquals(5L, captures.nextSeq(id, AttachmentRole.PHOTO))
        captures.seal(id)
        assertEquals(listOf(ABC_SHA), attachments().map { it.blobSha256 })
        assertEquals(setOf(ABC_SHA), phone.stored())
    }

    /** A purge may take a file of a Capture that still takes files, and the next one gets no place in use. */
    @Test
    fun `a file purged from an open capture leaves it, and it goes on`() {
        val id = captures.open(Origin(OriginType.RECORD))
        for (content in listOf(ABC, NIST_448)) captures.addFile(id, content.byteInputStream(), PHOTO)

        phone.owner.purge(ABC_SHA)
        captures.addFile(id, "".byteInputStream(), PHOTO)
        captures.seal(id)

        assertEquals(setOf(NIST_448_SHA, EMPTY_SHA), attachments().map { it.blobSha256 }.toSet())
        assertEquals(setOf(NIST_448_SHA, EMPTY_SHA), phone.stored())
    }

    /** Its bytes say what a file is (D26); what the sender called it does not. */
    @Test
    fun `what is taken in has the kind its bytes show, whatever its name and its declared type say`() {
        fun kindOf(content: String, name: String?, declared: String?, role: AttachmentRole = AttachmentRole.FILE): String? {
            val file = Incoming({ content.byteInputStream(Charsets.ISO_8859_1) }, NewFile(role, CloudPolicy.LOCAL_ONLY, name, declared))
            val id = captures.capture(Origin(OriginType.IMPORT), listOf(file))
            return attachments().single { it.captureId == id }.detectedMime
        }

        assertEquals("application/pdf", kindOf("%PDF-1.7\n%%EOF\n", "사진.jpg", "image/jpeg"))
        assertEquals("image/png", kindOf("\u0089PNG\r\n\u001a\n", "강의.pdf", "application/pdf"))
        assertEquals("image/png", kindOf("\u0089PNG\r\n\u001a\n", null, "image/jpeg", AttachmentRole.PHOTO))
        assertEquals("text/plain", kindOf("not a document", "강의.pdf", "application/pdf"))
        assertEquals("application/octet-stream", kindOf("\u0000\u0001\u0002", "강의.pdf", "application/pdf"))
    }

    @Test
    fun `a damaged file is taken as any other, with no kind`() {
        val damaged = "PK\u0003\u0004 and nothing more"
        val file = Incoming({ damaged.byteInputStream() }, NewFile(AttachmentRole.FILE, CloudPolicy.LOCAL_ONLY, "과제.docx", "application/zip"))

        captures.capture(Origin(OriginType.IMPORT), listOf(file))

        assertEquals("과제.docx" to null, attachments().single().let { it.originalFilename to it.detectedMime })
        assertEquals(damaged, phone.files.file(attachments().single().blobSha256).readText())
    }

    private fun course(title: String): String = phone.items.create(ItemData(ItemKind.COURSE, title, fields = CourseFields().toJson()))

    private fun about(item: String) = CaptureLink(CaptureLinkType.ABOUT, "item:$item")

    private fun photo(content: String): String = captures.capture(Origin(OriginType.CAMERA), listOf(Incoming({ content.byteInputStream() }, PHOTO)))

    private fun rowsOf(entity: String): List<CachedRow> = phone.db.cache().rowsOf(entity)

    private fun attachments(): List<Attachment> = rowsOf("attachment").map { wireJson.decodeFromString(Attachment.serializer(), it.data) }

    private companion object {
        val PHOTO = NewFile(role = AttachmentRole.PHOTO, cloudPolicy = CloudPolicy.LOCAL_ONLY, declaredMime = "image/jpeg")
        const val SESSION = "0b0e0c1e-0000-4000-8000-00000000000a"
        const val ABC = "abc"
        const val ABC_SHA = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        const val NIST_448 = "abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq"
        const val NIST_448_SHA = "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1"
        const val EMPTY_SHA = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    }
}
