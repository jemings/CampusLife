package campuslife.android.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.HubRows.id
import campuslife.android.lectures.LectureDetail
import campuslife.android.lectures.Stock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** What is bound to a lecture is there, and what was not meant stays where it was. */
@RunWith(AndroidJUnit4::class)
class BindingTest {
    private val db = memoryDatabase()
    private val items = UserData(db)
    private val lectures = Lectures(db, items)
    private val binding = Binding(ownerOf(db), items)

    init {
        for (row in listOf(HubRows.lecture(1, "월요일"), HubRows.lecture(2, "수요일"), HubRows.lecture(3, "버린 강의", deleted = true), HubRows.course(4, "과목"))) {
            db.cache().put(row)
        }
    }

    @After
    fun close() = db.close()

    private fun put(vararg rows: CachedRow) = rows.forEach(db.cache()::put)

    private fun <T> now(of: Flow<T>): T = runBlocking { withTimeout(10_000) { of.first() } }

    private fun stock(): Stock = now(lectures.observeStock())

    private fun of(lecture: Int): LectureDetail = now(lectures.observe(id(lecture)))

    private fun bind(thing: Int, lecture: Int?): Binding.Made? = binding.bind(stock().things.single { it.id.endsWith(id(thing)) }, lecture?.let(::id))

    private fun about(from: String, item: Int) = HubRows.relation(from, "about", "item:${id(item)}")

    private fun file(at: Int, capture: Int, role: String = "file") = HubRows.attachment(at, capture, "%02x".format(at).repeat(32), role, "$at.pdf", "application/pdf")

    private fun ties() = db.cache().abouts().toSet()

    private fun LectureDetail.ids(): Set<Int> =
        (files.map { it.attachment.id } + photos.map { it.id } + recordings.map { it.capture } + words.map { it.id }).mapTo(HashSet()) { it.takeLast(12).toInt(16) }

    @Test
    fun `a file, a photo, a text and a quick note are bound, moved and loosened, and each lecture has what is of it`() {
        put(HubRows.captured(10, AT, "import"), file(11, 10), file(12, 10, "photo"), file(13, 10, "text"), HubRows.capture(20, "내일 휴강"))
        val all = listOf(11, 12, 13, 20)

        for (each in all) bind(each, 1)
        assertEquals(all.toSet() to emptySet<Int>(), of(1).ids() to of(2).ids())

        for (each in all) bind(each, 2)
        assertEquals(emptySet<Int>() to all.toSet(), of(1).ids() to of(2).ids())
        assertEquals(listOf("수요일"), stock().let { it.lecturesOf(it.things.first()) }.map { it.title })

        for (each in all) bind(each, null)
        assertEquals(emptySet<Int>(), of(1).ids() + of(2).ids())
        assertEquals(emptySet<String>(), ties())
    }

    /** All its parts go, or it would play in pieces; a photo of another lecture was put there on purpose. */
    @Test
    fun `a recording goes whole, with the photos taken in it that are of its lecture`() {
        put(
            HubRows.captured(10, AT, timeline = HubRows.timeline(0, 60_000, end = 90_000)),
            HubRows.part(11, 10, "11".repeat(32), 0),
            HubRows.part(12, 10, "12".repeat(32), 1),
            file(13, 10, "photo"),
            file(14, 10, "photo"),
            about("attachment:${id(11)}", 1),
            about("attachment:${id(12)}", 1),
            about("attachment:${id(13)}", 1),
            about("attachment:${id(14)}", 2),
        )

        bind(10, 2)

        assertEquals(emptySet<Int>() to setOf(10, 13, 14), of(1).ids() to of(2).ids())
        assertEquals(2, of(2).recordings.single().recording.segments.size)
        bind(13, 1)
        assertEquals(setOf(13) to setOf(10, 14), of(1).ids() to of(2).ids())
    }

    @Test
    fun `a recording that is loosened leaves the photo of another lecture there`() {
        put(
            HubRows.captured(10, AT, timeline = HubRows.timeline(0, end = 60_000)),
            HubRows.part(11, 10, "11".repeat(32), 0),
            file(12, 10, "photo"),
            about("attachment:${id(11)}", 1),
            about("attachment:${id(12)}", 2),
        )

        bind(10, null)

        assertEquals(emptySet<Int>() to setOf(12), of(1).ids() to of(2).ids())
    }

    @Test
    fun `of files bound as one Capture only the one meant is moved`() {
        put(HubRows.captured(10, AT, "import"), file(11, 10), file(12, 10), about("capture:${id(10)}", 1))

        val made = bind(11, 2)!!

        assertEquals(setOf(12) to setOf(11), of(1).ids() to of(2).ids())
        assertTrue(binding.takeBack(made))
        assertEquals(setOf("capture:${id(10)}|about|item:${id(1)}"), ties())
    }

    @Test
    fun `what else it is about stays, a lecture in the trash does not, and the last step is taken back as it was`() {
        val course = "attachment:${id(11)}|about|item:${id(4)}"
        put(HubRows.captured(10, AT, "import"), file(11, 10), about("attachment:${id(11)}", 4), about("attachment:${id(11)}", 3))
        val before = ties()

        val made = bind(11, 1)!!

        assertEquals(setOf(course, "attachment:${id(11)}|about|item:${id(1)}"), ties())
        assertNull("it is so already", bind(11, 1))
        assertTrue(binding.takeBack(made))
        assertEquals(before, ties())
    }

    @Test
    fun `a step that was followed by another is not taken back`() {
        put(HubRows.captured(10, AT, "import"), file(11, 10))
        val made = bind(11, 1)!!
        bind(11, 2)

        assertFalse(binding.takeBack(made))

        assertEquals(setOf(11), of(2).ids())
    }

    @Test
    fun `nothing is bound to what is no lecture, or to one in the trash`() {
        put(HubRows.captured(10, AT, "import"), file(11, 10), about("attachment:${id(11)}", 1))
        val before = ties()

        for (other in listOf(3, 4, 99)) assertThrows("$other", IllegalArgumentException::class.java) { bind(11, other) }

        assertEquals(before, ties())
    }

    private companion object {
        const val AT = "2026-03-02T01:00:00.000Z"
    }
}
