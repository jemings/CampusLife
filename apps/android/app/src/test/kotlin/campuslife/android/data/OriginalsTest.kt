package campuslife.android.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.data.Captures.Incoming
import campuslife.android.data.Captures.NewFile
import campuslife.owner.Purge
import campuslife.wire.AttachmentRole
import campuslife.wire.CaptureLink
import campuslife.wire.CaptureLinkType
import campuslife.wire.CloudPolicy
import campuslife.wire.CourseFields
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.MutableEntity
import campuslife.wire.Origin
import campuslife.wire.OriginType
import java.io.FilterInputStream
import java.io.IOException
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** The originals are the only copies there are (D50): which go, and that no other ever does. */
@RunWith(AndroidJUnit4::class)
class OriginalsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val time = PhoneTime()
    private lateinit var phone: Phone

    @Before
    fun open() {
        phone = Phone(folder.root, time)
        phone.owner.identity()
        phone.blobs.mkdirs()
    }

    @After
    fun close() = phone.close()

    @Test
    fun `an original a Capture names stays, however long ago it came, and when what it is about is gone for good`() {
        val course = phone.items.create(ItemData(ItemKind.COURSE, "자료구조", fields = CourseFields().toJson()))
        phone.captures.capture(Origin(OriginType.CAMERA), listOf(Incoming({ ABC.byteInputStream() }, PHOTO)), listOf(CaptureLink(CaptureLinkType.ABOUT, "item:$course")))
        phone.items.delete(EntityRef(MutableEntity.ITEM, course))

        repeat(400) {
            time.pass(Duration.ofDays(1))
            phone.owner.look()
        }

        assertEquals("the course is gone", null, phone.db.cache().get("item", course))
        assertEquals(setOf(ABC_SHA), phone.stored())
        assertEquals(ABC, phone.files.file(ABC_SHA).readText())
    }

    @Test
    fun `an original of a Capture that is not finished stays`() {
        val id = phone.captures.open(Origin(OriginType.RECORD))
        phone.captures.addFile(id, ABC.byteInputStream(), PHOTO)

        phone.owner.look()

        assertEquals(setOf(ABC_SHA), phone.stored())
    }

    @Test
    fun `what an Artifact or a layer of handwriting names stays, in any place of its row`() {
        val (content, input, pdf, strokes, drawing) = listOf("노트", "입력", "문서", "획", "그림").map(::unnamed)
        phone.db.cache().put(CachedRow("artifact", "a", 1, """{"content_blob":"$content","input_hashes":["$input"]}"""))
        phone.db.cache().put(CachedRow("annotation_layer", "l", 2, """{"drawing_blob":"$drawing","strokes_blob":"$strokes","target_blob_sha256":"$pdf"}"""))

        phone.owner.look()

        assertEquals(setOf(content, input, pdf, strokes, drawing), phone.stored())
    }

    /** An Attachment this build does not read may name an original it does not know of. */
    @Test
    fun `nothing goes while a row that should name an original does not`() {
        val unnamed = unnamed(ABC)
        phone.db.cache().put(CachedRow("attachment", "a", 1, """{"id":"a"}"""))

        assertThrows(IllegalStateException::class.java) { phone.owner.look() }

        assertEquals(setOf(unnamed), phone.stored())
    }

    /** What a process that died left in place with no row written. */
    @Test
    fun `an original no row names goes with the next look`() {
        unnamed(ABC)
        photo(OTHER)

        phone.owner.look()

        assertEquals(setOf(OTHER_SHA), phone.stored())
    }

    @Test
    fun `a look leaves what is named neither as an original nor as a part`() {
        val others = listOf("notes.txt", ABC_SHA.uppercase(), "$ABC_SHA.part", ABC_SHA.drop(1), "incoming-1.tmp", "1.part")
        for (name in others) phone.files.file(name).writeText("x")
        assertTrue(phone.files.file(OTHER_SHA).mkdir())

        phone.owner.look()

        assertEquals((others + OTHER_SHA).toSet(), phone.stored())
    }

    @Test
    fun `an original that could not be deleted keeps no other, and goes with the next look`() {
        // Each in turn, as either may be the first the folder lists.
        for (failing in listOf(ABC_SHA, OTHER_SHA)) {
            unnamed(ABC)
            unnamed(OTHER)
            phone.files.failing = failing
            phone.owner.look()
            assertEquals(setOf(failing), phone.stored())
        }

        phone.files.failing = null
        phone.owner.look()

        assertEquals(emptySet<String>(), phone.stored())
    }

    /** What a process that died while copying left goes; the part of the copy going on is another. */
    @Test
    fun `a part nothing writes goes, and the part being written stays`() {
        val abandoned = "incoming-123.part"
        phone.files.file(abandoned).writeText("ab")
        var during = emptySet<String>()
        val source = object : FilterInputStream(ABC.byteInputStream()) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = super.read(buffer, offset, length).also { read ->
                if (read < 0) {
                    phone.owner.look()
                    during = phone.stored()
                }
            }
        }

        val id = phone.captures.capture(Origin(OriginType.SHARE), listOf(Incoming({ source }, PHOTO)))

        assertFalse("the abandoned part is still there", abandoned in during)
        assertEquals("the part being written", 1, during.size)
        assertEquals(setOf(ABC_SHA), phone.stored())
        assertEquals(ABC, phone.files.file(ABC_SHA).readText())
        assertEquals(1, attachmentsOf(id).size)
    }

    @Test
    fun `the part of a copy whose source fails to close goes`() {
        val source = object : FilterInputStream(ABC.byteInputStream()) {
            override fun close(): Unit = throw IOException("the source did not close")
        }

        assertThrows(IOException::class.java) { phone.captures.capture(Origin(OriginType.SHARE), listOf(Incoming({ source }, PHOTO))) }

        assertEquals(emptySet<String>(), phone.stored())
        assertEquals(emptyList<List<String?>>(), phone.db.ask("SELECT * FROM entity_cache"))
    }

    /** Two files of one Capture: the first is in place as the second is still copied, and no row names it yet. */
    @Test
    fun `a look while a Capture is being written takes none of its files`() {
        val id = phone.captures.capture(
            Origin(OriginType.SHARE),
            listOf(
                Incoming({ ABC.byteInputStream() }, PHOTO),
                Incoming({ OTHER.byteInputStream().also { phone.owner.look() } }, PHOTO),
            ),
        )

        assertEquals(setOf(ABC_SHA, OTHER_SHA), phone.stored())
        assertEquals(2, attachmentsOf(id).size)
    }

    /** Between the two a look would find an original that no row names. */
    @Test
    fun `a look waits from when an original is in its place until its rows are written`() {
        lateinit var looking: Writer
        phone.files.put(listOf({ ABC.byteInputStream() })) {
            assertEquals(setOf(ABC_SHA), phone.stored())
            looking = Writer { phone.owner.look() }
            looking.waits()
        }
        looking.ends()
    }

    /** The same bytes come again as the look is deleting their old copy: the Capture waits, and its copy is the one that stays. */
    @Test
    fun `bytes captured as a look deletes an unnamed copy of them keep the new copy`() {
        unnamed(ABC)
        lateinit var capturing: Writer
        phone.files.beforeDrop = {
            capturing = Writer { photo(ABC) }
            capturing.waits()
        }

        phone.owner.look()

        capturing.ends()
        assertEquals(setOf(ABC_SHA), phone.stored())
        assertEquals(ABC, phone.files.file(ABC_SHA).readText())
    }

    /** A copy that came in before the look began is put in place only once the look is over. */
    @Test
    fun `a copy already made waits to be put in place until the look ends`() {
        unnamed(ABC)
        val copied = CountDownLatch(1)
        val go = CountDownLatch(1)
        // Closed once its bytes are in the part, outside the lock.
        val source = object : FilterInputStream(ABC.byteInputStream()) {
            override fun close() {
                copied.countDown()
                go.await(WRITER_MS, TimeUnit.MILLISECONDS)
                super.close()
            }
        }
        val capturing = Writer { phone.captures.capture(Origin(OriginType.SHARE), listOf(Incoming({ source }, PHOTO))) }
        assertTrue("the copy was not made", copied.await(WRITER_MS, TimeUnit.MILLISECONDS))
        phone.files.beforeDrop = {
            go.countDown()
            capturing.waits()
        }

        phone.owner.look()

        assertEquals("the look deleted nothing", 0L, go.count)
        capturing.ends()
        assertEquals(setOf(ABC_SHA), phone.stored())
    }

    /** The owner takes a Capture because its files are here: none may go between that and its rows. */
    @Test
    fun `a purge of the same bytes and a Capture of them wait for each other`() {
        photo(ABC)
        lateinit var capturing: Writer
        phone.files.beforeDrop = {
            capturing = Writer { photo(ABC) }
            capturing.waits()
        }

        assertEquals(Purge.Purged(listOf(ABC_SHA)), phone.owner.purge(ABC_SHA))

        capturing.ends()
        assertEquals("the new Capture has its file", setOf(ABC_SHA), phone.stored())
        assertEquals(1, phone.db.ask("SELECT * FROM entity_cache WHERE entity = 'attachment'").size)
    }

    @Test
    fun `a purge takes one original, and none that a row it does not take names`() {
        photo(ABC)
        photo(OTHER)
        phone.db.cache().put(CachedRow("artifact", "a", 100, """{"content_blob":"$OTHER_SHA"}"""))

        assertEquals(Purge.Refused(Purge.Why.STILL_NAMED), phone.owner.purge(OTHER_SHA))
        assertEquals(Purge.Purged(listOf(ABC_SHA)), phone.owner.purge(ABC_SHA))

        assertEquals(setOf(OTHER_SHA), phone.stored())
    }

    /** No row names a file with nothing said: such originals are of a database that was lost, and a purge is of what a screen shows. */
    @Test
    fun `a purge of an original no row names is refused`() {
        unnamed(ABC)

        assertEquals(Purge.Refused(Purge.Why.NOTHING_HELD), phone.owner.purge(ABC_SHA))

        assertEquals(setOf(ABC_SHA), phone.stored())
    }

    @Test
    fun `the originals there when a database is made stay, though no row names them`() {
        phone.close()
        val lost = listOf(ABC, OTHER)
        folder.root.listFiles().orEmpty().forEach { it.deleteRecursively() }
        phone = Phone(folder.root, time)
        phone.blobs.mkdirs()
        lost.forEach(::unnamed)

        phone.owner.look()
        unnamed("나중 것")
        phone.owner.look()

        assertEquals(setOf(ABC_SHA, OTHER_SHA, KEPT), phone.stored())
        assertEquals(setOf(ABC_SHA, OTHER_SHA), phone.files.file(KEPT).readLines().toSet())
    }

    @Test
    fun `an original kept from a lost database is purged as another once a row names it`() {
        phone.close()
        folder.root.listFiles().orEmpty().forEach { it.deleteRecursively() }
        phone = Phone(folder.root, time)
        phone.blobs.mkdirs()
        unnamed(ABC)
        phone.owner.look()
        photo(ABC)

        assertEquals(Purge.Purged(listOf(ABC_SHA)), phone.owner.purge(ABC_SHA))

        assertEquals(emptySet<String>(), phone.stored())
    }

    /** Reading the rows may be what opens the database, and so what finds it damaged and makes it anew. */
    @Test
    fun `the originals listed as kept while the look reads the rows stay`() {
        unnamed(ABC)

        val swept = phone.files.sweep {
            assertEquals(1, phone.files.keepUnnamed())
            emptySet()
        }

        assertEquals(BlobFiles.Swept(left = emptyMap(), listUnread = null), swept)
        assertTrue(phone.files.has(ABC_SHA))
    }

    /** Another thread may be making the database while a Capture, holding the store, waits for it to open. */
    @Test
    fun `the originals are listed as kept while a Capture holds the store`() {
        phone.files.put(listOf({ ABC.byteInputStream() })) {
            val opening = thread { phone.files.keepUnnamed() }
            opening.join(WINDOW_MS)
            assertFalse("listing them waits for the Capture, which may wait for the database", opening.isAlive)
        }
    }

    @Test
    fun `no original goes when those to be kept cannot be listed`() {
        unnamed(ABC)
        phone.files.file(KEPT).writeText("이것은 목록이 아닙니다")

        phone.owner.look()

        assertTrue(phone.files.has(ABC_SHA))
    }

    @Test
    fun `a write that began in a transaction of its own is refused, as a deletion could wait for it and it for the deletion`() {
        assertThrows(IllegalStateException::class.java) { phone.db.inTransaction { phone.owner.write { } } }
    }

    /** What a thread of its own does while this one holds the store. */
    private inner class Writer(work: () -> Unit) {
        private var failure: Throwable? = null
        private val running = thread {
            try {
                work()
            } catch (thrown: Throwable) {
                failure = thrown
            }
        }

        fun waits() {
            running.join(WINDOW_MS)
            assertTrue("it did not wait", running.isAlive)
        }

        fun ends() {
            running.join(WRITER_MS)
            assertFalse("it did not finish", running.isAlive)
            failure?.let { throw it }
        }
    }

    private fun photo(content: String): String = phone.captures.capture(Origin(OriginType.CAMERA), listOf(Incoming({ content.byteInputStream() }, PHOTO)))

    private fun attachmentsOf(capture: String): List<String> = phone.db.cache().attachmentsOf(emptyList(), listOf(capture), emptyList()).map { it.id }

    /** Puts [content] in place, with a process that dies before any row names it; returns its sha256. */
    private fun unnamed(content: String): String {
        lateinit var sha256: String
        assertThrows(IllegalStateException::class.java) {
            phone.files.put(listOf({ content.byteInputStream() })) { (kept) ->
                sha256 = kept.sha256
                error("the rows were not written")
            }
        }
        return sha256
    }

    private companion object {
        val PHOTO = NewFile(role = AttachmentRole.PHOTO, cloudPolicy = CloudPolicy.LOCAL_ONLY, declaredMime = "image/jpeg")
        const val WINDOW_MS = 1_000L
        const val WRITER_MS = 30_000L
        const val KEPT = "kept-unnamed"
        const val ABC = "abc"
        const val ABC_SHA = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        const val OTHER = "abcd"
        const val OTHER_SHA = "88d4266fd4e6338d13b845fcf289579d209c897823b9217da3e161936f031589"
    }
}
