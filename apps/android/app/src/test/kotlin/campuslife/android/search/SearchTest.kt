package campuslife.android.search

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.AppGraph
import campuslife.android.CampusLifeApplication
import campuslife.android.awaitUpkeep
import campuslife.android.data.CachedRow
import campuslife.android.ui.SearchModel
import campuslife.android.data.EntityRef
import campuslife.android.data.Lectures
import campuslife.android.lectures.Lecture
import campuslife.android.lectures.Thing
import campuslife.android.data.Captures.Incoming
import campuslife.android.data.Captures.NewFile
import campuslife.wire.AttachmentRole
import campuslife.wire.CloudPolicy
import campuslife.wire.Origin
import campuslife.wire.OriginType
import campuslife.wire.ItemKind
import campuslife.wire.MutableEntity
import campuslife.wire.Progress
import java.io.File
import java.text.Normalizer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import kotlinx.coroutines.flow.filterNotNull
import java.time.LocalDate
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** What the search finds of all that is on the phone (#311 decision 11), over the store the app has. */
@RunWith(AndroidJUnit4::class)
class SearchTest {
    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()
    private val graph get() = app.graph
    private val shelf = Shelf(app)

    @Before
    fun open() = awaitUpkeep()

    @Test
    fun `items of every kind, cards by either side, lectures, files, notes and addresses are found`() = offMain {
        val course = shelf.item(ItemKind.COURSE, "자료구조")
        shelf.item(ItemKind.LECTURE_SESSION, "3강 트리", fields = """{"course_id":"$course","date":{"date":"2026-03-02","tz":"Asia/Seoul"}}""")
        shelf.item(ItemKind.NOTE, "필기", body = "이진 트리를 돌아본다")
        shelf.item(ItemKind.FLASHCARD, "루트란?", body = "트리의 맨 위")
        shelf.file("트리 정리.pdf")
        shelf.note("트리 과제 물어보기")
        shelf.address("https://example.invalid/%ED%8A%B8%EB%A6%AC/트리")

        assertEquals(
            setOf(
                Hit.What.ITEM to "3강 트리", Hit.What.ITEM to "필기", Hit.What.ITEM to "루트란?",
                Hit.What.FILE to "트리 정리.pdf", Hit.What.QUICK_NOTE to "", Hit.What.ADDRESS to "",
            ),
            shelf.answer("트리").hits.map { it.what to it.title }.toSet(),
        )
    }

    @Test
    fun `a note written beside a file is found as a note`() = offMain {
        val capture = graph.captures.capture(
            Origin(OriginType.SHARE),
            listOf(Incoming({ "x".byteInputStream() }, NewFile(AttachmentRole.FILE, CloudPolicy.LOCAL_ONLY, filename = "a.pdf"))),
            userNote = "시험 범위",
        )

        val found = shelf.answer("범위").hits.single()

        assertEquals(Hit.What.NOTE to capture, found.what to found.id)
    }

    @Test
    fun `two letters or one are enough, and a word is found with its particle on`() = offMain {
        shelf.task("트리를 그리기")

        assertEquals(listOf("트리를 그리기"), shelf.titles("트리"))
        assertEquals(listOf("트리를 그리기"), shelf.titles("리"))
        assertEquals(emptyList<String>(), shelf.titles("트리가"))
        assertEquals(emptyList<String>(), shelf.titles(""))
    }

    @Test
    fun `every word must be there, in any order, in one thing`() = offMain {
        shelf.task("트리 과제", body = "금요일까지")
        shelf.task("트리 읽기")
        shelf.task("과제 내기")

        assertEquals(listOf("트리 과제"), shelf.titles("과제 트리"))
        assertEquals(listOf("트리 과제"), shelf.titles("금요일  트리"))
    }

    @Test
    fun `a text typed in parts finds the same typed whole, and in any case and width`() = offMain {
        shelf.task(Normalizer.normalize("자료구조 B-Tree", Normalizer.Form.NFD))

        for (words in listOf("자료구조", Normalizer.normalize("자료구조", Normalizer.Form.NFD), "b-tree", "Ｂ－ＴＲＥＥ")) {
            assertEquals(words, 1, shelf.answer(words).hits.size)
        }
    }

    @Test
    fun `a file is found by the name it is shown by and by the one it came with`() = offMain {
        val capture = shelf.file("scan0001.pdf")
        val file = runBlocking { Lectures(graph.db, graph.items).observeStock().first() }.of(capture).single() as Thing.File
        graph.items.patch(EntityRef(MutableEntity.ATTACHMENT, file.id), graph.items.drawn(EntityRef(MutableEntity.ATTACHMENT, file.id), setOf("title"))!!) {
            mapOf("title" to JsonPrimitive("그래프 정리"))
        }

        assertEquals(listOf("그래프 정리"), shelf.titles("그래프"))
        assertEquals(listOf("그래프 정리"), shelf.titles("scan0001"))
    }

    @Test
    fun `what is in the trash is not found, and what is completed says so`() = offMain {
        val thrown = shelf.task("보고서 버림")
        shelf.task("보고서 끝", progress = "completed")
        graph.items.delete(EntityRef(MutableEntity.ITEM, thrown))

        val found = shelf.answer("보고서").hits

        assertEquals(listOf("보고서 끝"), found.map { it.title })
        assertEquals(Progress.COMPLETED, found.single().progress)
    }

    @Test
    fun `a result says what it is, its course and its day`() = offMain {
        val course = shelf.item(ItemKind.COURSE, "자료구조")
        val lecture = shelf.item(ItemKind.LECTURE_SESSION, "3강", fields = """{"course_id":"$course","date":{"date":"2026-03-02","tz":"Asia/Seoul"}}""")
        val capture = shelf.file("그래프.pdf")
        val file = runBlocking { Lectures(graph.db, graph.items).observeStock().first() }.of(capture).single()
        graph.binding.bind(file, Lecture(lecture, "3강", LocalDate.parse("2026-03-02"), course))
        shelf.item(ItemKind.ASSIGNMENT, "그래프 과제", fields = """{"course_id":"$course"}""")

        val found = shelf.answer("그래프").hits

        assertEquals(listOf(Hit.What.ITEM, Hit.What.FILE).sorted(), found.map { it.what }.sorted())
        assertEquals(listOf("자료구조", "자료구조"), found.map { it.course })
        assertTrue(found.single { it.what == Hit.What.ITEM }.kind == ItemKind.ASSIGNMENT)
    }

    /** Titles first, then the latest day, those without one last, then by name: the same words give the same order. */
    @Test
    fun `what is found by its title comes first, and then the latest day`() = offMain {
        fun dated(title: String, day: String, body: String? = null) =
            shelf.item(ItemKind.LECTURE_SESSION, title, body, """{"course_id":"00000000-0000-4000-8000-000000000001","date":{"date":"$day","tz":"Asia/Seoul"}}""")
        dated("트리 옛날", "2026-03-02")
        dated("트리 요즘", "2026-04-02")
        dated("요즘 본문", "2026-05-02", body = "트리")
        shelf.task("트리 날짜 없음")
        shelf.task("가 트리 날짜 없음")

        val order = listOf("트리 요즘", "트리 옛날", "가 트리 날짜 없음", "트리 날짜 없음", "요즘 본문")
        assertEquals(order, shelf.titles("트리"))
        assertEquals(emptyList<String>(), shelf.titles("없는말"))
        assertEquals(order, shelf.titles("트리"))
    }

    @Test
    fun `what is deleted for good leaves the results that are shown, and nothing of it is held`() = offMain {
        shelf.note("비밀 메모")
        val found = shelf.answer("비밀").hits.single()
        val capture = found.id
        graph.owner.purgeCapture(capture) {}

        shelf.until { it.hits.isEmpty() }
        assertTrue(graph.search.holding().none { "비밀" in it })
    }

    @Test
    fun `leaving the search drops the words typed and what was read`() = offMain {
        shelf.task("트리")
        shelf.answer("트리")

        graph.search.leave()

        assertEquals("", graph.search.words.value)
        runBlocking { withTimeout(10_000) { graph.search.found.first { it == null } } }
    }

    @Test
    fun `words another app shared are found, though they have no name`() = offMain {
        shelf.shared("다음 주까지 트리 문제를 풀 것")

        val hit = shelf.answer("트리").hits.single()

        assertEquals(Hit.What.SHARED to "", hit.what to hit.title)
        assertEquals("다음 주까지 트리 문제를 풀 것", excerptsOf(hit, wordsOf("트리")).single().text)
    }

    /** "ab" and 21,845 syllables of three bytes are one byte more than is read: the last is left out whole. */
    @Test
    fun `only the first 64 KiB of a shared text are searched, cut at a character`() = offMain {
        shelf.shared("ab" + "가".repeat(21_844) + "힣")
        shelf.shared("cd 안쪽" + " ".repeat(70_000) + "바깥")

        val cut = shelf.answer("ab").hits.single().others.single()

        assertEquals("ab" + "가".repeat(21_844), cut)
        assertEquals(emptyList<String>(), shelf.titles("힣"))
        assertEquals(1, shelf.answer("안쪽").hits.size)
        assertEquals(0, shelf.answer("바깥").hits.size)
    }

    @Test
    fun `a shared text whose original is gone or cannot be read hides nothing else`() = offMain {
        val gone = shelf.shared("트리 하나")
        val unreadable = shelf.shared("트리 둘")
        shelf.shared("트리 셋")
        shelf.task("트리 과제")
        originalOf(gone).delete()
        originalOf(unreadable).let {
            it.delete()
            it.mkdir()
        }

        val found = shelf.answer("트리")

        assertEquals(listOf("트리 셋", "트리 과제"), found.hits.map { it.others.singleOrNull() ?: it.title }.sortedBy { it != "트리 셋" })
        assertEquals(1, found.looked.shared)
    }

    @Test
    fun `names and bodies are found while shared texts are still read`() {
        val read = CountDownLatch(1)
        val rows = listOf(
            CachedRow("item", "one", 1, """{"kind":"task","title":"트리 과제","fields":{}}"""),
            CachedRow("attachment", "two", 2, """{"capture_id":"c","role":"text","blob_sha256":"$SHA"}"""),
        )
        val model = SearchModel({ flowOf(rows) }, CoroutineScope(Dispatchers.Default)) {
            read.await()
            "트리 글"
        }
        model.start()
        model.type("트리")

        val first = runBlocking { withTimeout(10_000) { model.found.filterNotNull().first { it.query == "트리" } } }
        assertEquals(listOf("트리 과제") to true, first.hits.map { it.title } to first.pending)

        read.countDown()
        val all = runBlocking { withTimeout(10_000) { model.found.filterNotNull().first { !it.pending } } }
        assertEquals(2, all.hits.size)
    }

    @Test
    fun `a shared text deleted for good leaves the results that are shown, and nothing of it is held`() = offMain {
        val capture = shelf.shared("비밀 글")
        shelf.answer("비밀").hits.single()
        graph.search.open(Hit.keyOf(Hit.What.SHARED, attachmentOf(capture)))

        graph.owner.purgeCapture(capture) {}

        shelf.until { it.hits.isEmpty() && !it.pending }
        assertEquals(null, graph.search.open.value)
        assertTrue(graph.search.holding().none { "비밀" in it })
    }

    /** What is open is the screen's: one that closed and opened again would have lost where it was. */
    @Test
    fun `what is open stays open, without its words, while all is read anew after a deletion`() {
        val read = Semaphore(1)
        val rows = listOf(CachedRow("attachment", "two", 2, """{"capture_id":"c","role":"text","blob_sha256":"$SHA"}"""))
        val model = SearchModel({ flowOf(rows) }, CoroutineScope(Dispatchers.Default)) {
            read.acquire()
            "트리 글"
        }
        model.start()
        model.type("트리")
        runBlocking { withTimeout(10_000) { model.found.filterNotNull().first { !it.pending } } }
        model.open(Hit.keyOf(Hit.What.SHARED, "two"))

        model.forget()

        runBlocking { withTimeout(10_000) { model.found.filterNotNull().first { it.pending } } }
        assertEquals("two", model.open.value?.id)
        assertTrue(model.holding().none { "트리" in it })
        read.release()
        runBlocking { withTimeout(10_000) { model.found.filterNotNull().first { !it.pending } } }
        assertEquals(listOf("트리 글"), model.open.value?.others)
    }

    /** What was read of an original is held for as long as a row names it, and no longer. */
    @Test
    fun `the words of a shared text are let go with its row`() {
        var reads = 0
        val reader = IndexReader {
            reads++
            "트리 글"
        }
        val row = CachedRow("attachment", "two", 2, """{"capture_id":"c","role":"text","blob_sha256":"$SHA"}""")

        reader.read(listOf(row))
        reader.readShared()
        reader.read(listOf(row, row.copy(id = "three")))
        reader.readShared()
        assertEquals(1, reads)
        reader.read(emptyList())

        assertTrue(reader.read(listOf(row)).pending)
    }

    private fun attachmentOf(capture: String): String =
        graph.db.cache().rowsOf("attachment").single { capture in it.data }.id

    private fun originalOf(capture: String): File {
        val sha256 = Regex("[0-9a-f]{64}").find(graph.db.cache().get("attachment", attachmentOf(capture))!!.data)!!.value
        return File(app.filesDir, "${AppGraph.BLOBS}/$sha256")
    }

    /** Before they are read again, which may take a while. */
    @Test
    fun `what is held goes at once as something is deleted for good`() {
        var reads = 0
        val row = CachedRow("capture", "id", 1, """{"created_at":"2026-03-02T00:00:00Z","user_note":"비밀"}""")
        val model = SearchModel({ if (reads++ == 0) flowOf(listOf(row)) else emptyFlow() }, CoroutineScope(Dispatchers.Default))
        model.start()
        model.type("비밀")
        runBlocking { withTimeout(10_000) { model.found.first { it?.hits?.size == 1 } } }

        model.forget()

        assertEquals(null, model.found.value)
        assertEquals(emptyList<String>(), model.holding())
    }

    /** Room refuses the main thread. */
    private fun offMain(work: () -> Unit) {
        var failure: Throwable? = null
        thread { failure = runCatching(work).exceptionOrNull() }.join()
        failure?.let { throw it }
    }

    private companion object {
        val SHA = "ab".repeat(32)
    }
}
