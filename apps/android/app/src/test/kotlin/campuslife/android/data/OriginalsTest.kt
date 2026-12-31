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

    /** What a process that died left with no row written, and what is left when rows are lost: a look cannot tell the two apart. */
    @Test
    fun `an original no row names stays, however often the owner looks, and is counted`() {
        unnamed(ABC)
        photo(OTHER)
        assertEquals(1, phone.owner.unnamed().size)

        repeat(100) {
            time.pass(Duration.ofDays(1))
            phone.owner.look()
        }

        assertEquals(setOf(ABC_SHA, OTHER_SHA), phone.stored())
        assertEquals(1, phone.owner.unnamed().size)
        photo(ABC)
        assertEquals("a row names it again", 0, phone.owner.unnamed().size)
    }

    @Test
    fun `what any row names is not counted as unnamed`() {
        val (content, input, pdf, strokes, drawing) = listOf("노트", "입력", "문서", "획", "그림").map(::unnamed)
        assertEquals(5, phone.owner.unnamed().size)

        phone.db.cache().put(CachedRow("artifact", "a", 1, """{"content_blob":"$content","input_hashes":["$input"]}"""))
        phone.db.cache().put(CachedRow("annotation_layer", "l", 2, """{"drawing_blob":"$drawing","strokes_blob":"$strokes","target_blob_sha256":"$pdf"}"""))
        photo(ABC)
        phone.captures.addFile(phone.captures.open(Origin(OriginType.RECORD)), OTHER.byteInputStream(), PHOTO)

        assertEquals(0, phone.owner.unnamed().size)
    }

    /** What the rows no longer say is written down apart: a purge whose file could not be deleted, or that the process died in. */
    @Test
    fun `a purge whose file could not be deleted is ended by a later look, and holds up no other`() {
        photo(ABC)
        photo(OTHER)
        phone.files.failing = ABC_SHA
        assertEquals(Purge.Purged(listOf(ABC_SHA)), phone.owner.purge(ABC_SHA))
        assertEquals(Purge.Purged(listOf(OTHER_SHA)), phone.owner.purge(OTHER_SHA))
        assertEquals(setOf(ABC_SHA), phone.stored())
        assertEquals("it is on its way out, and not one that stays", 0, phone.owner.unnamed().size)

        phone.owner.look()
        assertEquals(setOf(ABC_SHA), phone.stored())

        phone.close()
        phone = Phone(folder.root, time)
        phone.owner.look()

        assertEquals(emptySet<String>(), phone.stored())
        assertEquals(emptyList<PurgedBlob>(), phone.db.owner().purgedBlobs())
    }

    /** Each names the Blob without a write of this phone, as a restore does: the row counts, whatever was written down. */
    @Test
    fun `what a purge wrote down stays once a row of any kind names it`() {
        val naming = mapOf<String, (String) -> Unit>(
            "attachment" to { phone.db.cache().put(CachedRow("attachment", "a", 100, """{"blob_sha256":"$it"}""")) },
            "artifact" to { phone.db.cache().put(CachedRow("artifact", "b", 101, """{"content_blob":"$it"}""")) },
            "annotation_layer" to { phone.db.cache().put(CachedRow("annotation_layer", "c", 102, """{"strokes_blob":"$it"}""")) },
            "a file of an open Capture" to { sha256 ->
                val open = phone.captures.open(Origin(OriginType.RECORD))
                phone.db.captures().addAttachment(LocalAttachment("d", open, 0, sha256, "{}"))
            },
        )
        for ((kind, name) in naming) {
            photo(kind)
            val sha256 = phone.files.all().single { phone.files.file(it).readText() == kind }
            phone.files.failing = sha256
            phone.owner.purge(sha256)
            phone.files.failing = null
            assertEquals(listOf(sha256), phone.db.owner().purgedBlobs().map { it.sha256 })
            name(sha256)

            phone.owner.look()

            assertTrue("$kind names it", phone.files.has(sha256))
            assertEquals("the purge is over", emptyList<PurgedBlob>(), phone.db.owner().purgedBlobs())
        }
    }

    /** Else the rows of the new Capture, lost later with nothing said, would leave it to what the purge had written down. */
    @Test
    fun `a write that names a purged Blob again takes away what the purge wrote down`() {
        val open = phone.captures.open(Origin(OriginType.RECORD))
        for (again in listOf<() -> Unit>({ photo(ABC) }, { phone.captures.addFile(open, ABC.byteInputStream(), PHOTO) })) {
            photo(ABC)
            phone.files.failing = ABC_SHA
            phone.owner.purge(ABC_SHA)
            phone.files.failing = null
            assertEquals(1, phone.db.owner().purgedBlobs().size)
            phone.items.create(ItemData(ItemKind.COURSE, "딴 과목", fields = CourseFields().toJson()))
            assertEquals("a write of something else", 1, phone.db.owner().purgedBlobs().size)

            again()

            assertEquals(emptyList<PurgedBlob>(), phone.db.owner().purgedBlobs())
        }
    }

    /** The purge is of the copy there was. One that came since, and whose rows were lost, is another and the only one. */
    @Test
    fun `an original put in the place of a purged one stays, though its rows are lost`() {
        photo(ABC)
        assertTrue(phone.files.file(ABC_SHA).setLastModified(1_000_000_000_000))
        phone.files.failing = ABC_SHA
        phone.owner.purge(ABC_SHA)
        phone.files.failing = null
        unnamed(ABC)

        phone.owner.look()

        assertEquals(setOf(ABC_SHA), phone.stored())
        assertEquals(1, phone.owner.unnamed().size)
    }

    @Test
    fun `a look leaves what is named neither as an original nor as a part`() {
        val others = listOf("notes.txt", ABC_SHA.uppercase(), "$ABC_SHA.part", ABC_SHA.drop(1), "incoming-1.tmp", "1.part")
        for (name in others) phone.files.file(name).writeText("x")
        assertTrue(phone.files.file(OTHER_SHA).mkdir())

        phone.owner.look()

        assertEquals((others + OTHER_SHA).toSet(), phone.stored())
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
    fun `a part that could not be deleted waits for a later look, and holds up no other`() {
        val (held, other) = listOf("incoming-1.part", "incoming-2.part")
        for (part in listOf(held, other)) phone.files.file(part).writeText("ab")
        phone.files.failing = held

        phone.owner.look()
        assertEquals(setOf(held), phone.stored())

        phone.files.failing = null
        phone.owner.look()
        assertEquals(emptySet<String>(), phone.stored())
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
    fun `bytes captured as a look ends the purge of an older copy keep the new copy`() {
        purgedAndLeft(ABC)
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
        purgedAndLeft(ABC)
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

    /** Else the purge took the rows there were, and the ones being written then named a Blob the user was told is gone. */
    @Test
    fun `a purge begun while a Capture of the same bytes is being written takes nothing until its rows are there`() {
        photo(ABC)
        lateinit var purging: Writer
        var during = 0

        phone.files.put(listOf({ ABC.byteInputStream() })) {
            purging = Writer { phone.owner.purge(ABC_SHA) }
            purging.waits()
            during = phone.db.cache().rowsOf("attachment").size
        }
        purging.ends()

        assertEquals("the rows went while the Capture was written", 1, during)
        assertEquals(emptySet<String>(), phone.stored())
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

    /** Such an original is of rows that were lost: it goes as any other does, once the user names it. */
    @Test
    fun `a purge takes an original no row names, and no other such original`() {
        listOf(ABC, OTHER).forEach(::unnamed)

        assertEquals(Purge.Purged(listOf(ABC_SHA)), phone.owner.purge(ABC_SHA))

        assertEquals(setOf(OTHER_SHA), phone.stored())
        assertEquals(emptyList<List<String?>>(), phone.db.ask("SELECT * FROM purged_blob"))
    }

    /** One of several that is refused takes back the rows of all, and no file goes. */
    @Test
    fun `a purge of several takes all or none`() {
        photo(ABC)
        photo(OTHER)
        phone.db.cache().put(CachedRow("artifact", "a", 100, """{"content_blob":"${maxOf(ABC_SHA, OTHER_SHA)}"}"""))
        val rows = phone.db.everything()

        assertEquals(Purge.Refused(Purge.Why.STILL_NAMED), phone.owner.purge(setOf(ABC_SHA, OTHER_SHA)))

        assertEquals(rows, phone.db.everything())
        assertEquals(setOf(ABC_SHA, OTHER_SHA), phone.stored())
    }

    /** Its file would go first, and only the rows would come back as the write around it fails. */
    @Test
    fun `a purge within a write is refused at once and takes nothing`() {
        photo(ABC)
        val rows = phone.db.everything()

        phone.owner.write { assertThrows(IllegalStateException::class.java) { phone.owner.purge(ABC_SHA) } }

        assertEquals(rows, phone.db.everything())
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

    /** Purges a photo of [content] whose file could not be deleted then. */
    private fun purgedAndLeft(content: String) {
        photo(content)
        phone.files.failing = phone.files.all().single { phone.files.file(it).readText() == content }
        phone.owner.purge(phone.files.failing!!)
        phone.files.failing = null
    }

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
        const val ABC = "abc"
        const val ABC_SHA = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        const val OTHER = "abcd"
        const val OTHER_SHA = "88d4266fd4e6338d13b845fcf289579d209c897823b9217da3e161936f031589"
    }
}
