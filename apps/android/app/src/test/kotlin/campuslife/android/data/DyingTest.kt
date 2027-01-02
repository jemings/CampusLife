package campuslife.android.data

import android.database.sqlite.SQLiteFullException
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.lectures.Thing
import campuslife.owner.Purge
import campuslife.owner.contentOfWhatIsGone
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
import campuslife.wire.wireJson
import java.io.File
import java.time.Duration
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/**
 * The process may die at any point of a write. The disk as it is right before each statement the database runs, and right
 * before each file goes, is copied, and a new process starts on each copy: it finds all of the write or none, and finishes a
 * purge that had begun. The disk is copied without the -shm, which SQLite makes anew.
 */
@RunWith(AndroidJUnit4::class)
class DyingTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val time = PhoneTime()

    /** A phone with a course and a photo of it, on which [write] is done, and what every start after a death in it finds. */
    private fun dyingIn(before: Phone.() -> Unit = {}, write: Phone.() -> Unit): Deaths {
        val alive = folder.newFolder("alive")
        val copies = mutableListOf<File>()
        var watching = false
        val writer = Thread.currentThread()
        // Room asks on threads of its own what changed; only this one writes.
        fun copy() {
            if (!watching || Thread.currentThread() != writer) return
            val to = File(folder.root, "died-${copies.size}")
            alive.copyRecursively(to)
            // The disk of a dead process keeps when each file was written.
            for (file in alive.walk().filter { it.isFile }) File(to, file.relativeTo(alive).path).setLastModified(file.lastModified())
            to.walk().filter { it.name.endsWith("-shm") }.forEach { it.delete() }
            copies += to
        }
        Phone(alive, time, onStatement = ::copy).use { phone ->
            phone.owner.identity()
            phone.before()
            phone.files.beforeDrop = { copy() }
            val old = phone.db.everything()
            val oldFiles = phone.stored()
            watching = true
            phone.write()
            copy()
            watching = false
            return Deaths(old, phone.db.everything(), oldFiles, copies)
        }
    }

    private inner class Deaths(val old: Rows, val new: Rows, val oldFiles: Set<String>, val copies: List<File>) {
        /**
         * Each start finds the rows [old] or [new], and both are found; then it looks. The files its rows name are there, and the
         * others are those that came as the process died, [came] of them at most: they stay, as their rows may be lost. Once the
         * write is there no file holds the words that [went] with it.
         */
        fun areWhole(came: Int = 0, went: String? = null) {
            assertTrue("the write changed nothing", old != new)
            val found = copies.map { copy ->
                Phone(copy, time).use { phone ->
                    val rows = phone.db.everything()
                    val which = when (rows) {
                        old -> "none"
                        new -> "all"
                        else -> "some of the write"
                    }
                    assertEquals("$copy", emptyList<String>(), phone.db.broken() + contentOfWhatIsGone(RoomSeededStore(phone.db).state()))
                    if (which == "none") assertTrue("$copy lost an original", phone.stored().containsAll(oldFiles))
                    phone.owner.look()
                    assertEquals("$copy, after the look", emptySet<String>(), named(phone) - phone.stored())
                    val others = phone.stored() - named(phone)
                    assertTrue("$copy keeps $others", others.size <= came && (others intersect oldFiles).isEmpty())
                    if (went != null) assertEquals("$copy, $which", which == "none", copy.walk().any { it.isFile && went.inBytes() in it.readText(Charsets.ISO_8859_1) })
                    which
                }
            }
            assertEquals("${copies.size} deaths: $found", listOf("none", "all"), found.distinct())
        }
    }

    @Test
    fun `a Capture taken in one step is there whole or not at all`() = dyingIn { photos("새 사진", "또 새 사진") }.areWhole(came = 2)

    @Test
    fun `a Capture finished after its files came is there whole, or still open with every file`() {
        lateinit var open: String
        dyingIn({
            open = captures.open(Origin(OriginType.RECORD), links = listOf(about(course("자료구조"))))
            for (content in listOf("첫 구간", "둘째 구간")) captures.addFile(open, content.byteInputStream(), PHOTO)
        }) { captures.seal(open) }.areWhole()
    }

    @Test
    fun `a file added to an open Capture is of it, or is not and stays`() {
        lateinit var open: String
        dyingIn({ open = captures.open(Origin(OriginType.RECORD)) }) { captures.addFile(open, "구간".byteInputStream(), PHOTO) }.areWhole(came = 1)
    }

    @Test
    fun `an Item is patched or is as it was`() {
        lateinit var course: String
        dyingIn({ course = course("자료구조") }) {
            items.patch(EntityRef(MutableEntity.ITEM, course), UserData.Drawn(mapOf("title" to JsonPrimitive("자료구조")))) { mapOf("title" to JsonPrimitive("알고리즘")) }
        }.areWhole()
    }

    @Test
    fun `a purge is done whole once it began, its file too`() {
        lateinit var gone: String
        dyingIn({
            photos("지울 사진")
            gone = stored().single()
            photos("남을 사진")
        }) { assertEquals(Purge.Purged(listOf(gone)), owner.purge(gone)) }.areWhole()
    }

    @Test
    fun `an Item leaves the trash whole or stays there`() = dyingIn({
        val course = course("지운 과목")
        photos("사진", links = listOf(about(course)))
        items.delete(EntityRef(MutableEntity.ITEM, course))
        owner.look()
        time.pass(Duration.ofDays(31))
    }) { owner.look() }.areWhole()

    @Test
    fun `what the user deletes from the trash is gone whole or stays there`() {
        lateinit var gone: Set<String>
        dyingIn({
            gone = setOf(course("지운 과목"), course("또 지운 과목"))
            photos("사진", links = gone.map(::about))
            for (id in gone) items.delete(EntityRef(MutableEntity.ITEM, id))
        }) { assertEquals(gone, Trash(owner).deleteForGood(gone)) }.areWhole()
    }

    /** Two files, an Item in use and one in the trash: none of the four goes without the others, and their words go with them. */
    @Test
    fun `an original deleted with the Items made of it is gone whole once it began, words and all`() = dyingIn({
        val capture = captures.capture(
            Origin(OriginType.RECORD),
            listOf("지울 소리", "지울 소리 둘").mapIndexed { at, sound -> Captures.Incoming({ sound.byteInputStream() }, SOUND.copy(seq = at.toLong())) },
        )
        val review = Review(owner, files)
        review.makeItem(capture, "지울 말", ItemKind.TASK)
        val trashed = items.create(ItemData(ItemKind.NOTE, "지울 말 또", fields = JsonObject(mapOf("refs" to refsTo(stored().first())))))
        items.delete(EntityRef(MutableEntity.ITEM, trashed))
        photos("남을 사진")
    }) {
        val deleting = Deleting(owner)
        val sound = runBlocking { Lectures(db, items).observeStock().first() }.things.single { it is Thing.Sound }
        val plan = (deleting.plan(sound) as Deleting.Answer.Ask).plan
        assertEquals(2 to 2, plan.originals.size to plan.made.size)
        assertEquals(Deleting.Outcome.Deleted(filesLeft = false), deleting.delete(sound, plan, plan.made.map { it.id }.toSet()))
    }.areWhole(went = "지울")

    /** As on a full disk: neither the deletion nor the look after it could empty the log, and then the process died. */
    @Test
    fun `a log that could not be emptied is, by the look of whichever process can`() = dyingIn({
        captures.capture(Origin(OriginType.SHARE), listOf(Captures.Incoming({ "비밀".byteInputStream() }, PHOTO.copy(filename = "지울 이름"))))
    }) {
        logFails = true
        owner.purge(stored().single())
        time.pass(Duration.ofDays(1))
        assertThrows(SQLiteFullException::class.java, owner::look)
    }.areWhole(went = "지울 이름")

    /** What cites all of the original [sha256], as a card made of it does. */
    private fun refsTo(sha256: String) = wireJson.parseToJsonElement("""[{"key":"p","locators":[{"v":1,"kind":"document","blob":"$sha256"}]}]""")

    /** This text as a file read byte by byte has it. */
    private fun String.inBytes() = String(toByteArray(), Charsets.ISO_8859_1)

    private fun Phone.course(title: String): String = items.create(ItemData(ItemKind.COURSE, title, fields = CourseFields().toJson()))

    private fun Phone.photos(vararg contents: String, links: List<CaptureLink> = emptyList()) =
        captures.capture(Origin(OriginType.CAMERA), contents.map { Captures.Incoming({ it.byteInputStream() }, PHOTO) }, links)

    private fun about(item: String) = CaptureLink(CaptureLinkType.ABOUT, "item:$item")

    /** The originals a row names, read from the text of the rows. */
    private fun named(phone: Phone): Set<String> =
        phone.db.ask("SELECT data FROM entity_cache WHERE entity = 'attachment' UNION ALL SELECT body FROM local_attachment")
            .map { (json) -> Regex("\"blob_sha256\":\"([0-9a-f]{64})\"").find(json!!)!!.groupValues[1] }.toSet()

    private companion object {
        val PHOTO = Captures.NewFile(AttachmentRole.PHOTO, CloudPolicy.LOCAL_ONLY, declaredMime = "image/jpeg")
        val SOUND = Captures.NewFile(AttachmentRole.AUDIO_SEGMENT, CloudPolicy.LOCAL_ONLY, declaredMime = "audio/mp4")
    }
}

private typealias Rows = Map<String, List<List<String?>>>
