package campuslife.android.agenda

import campuslife.android.agenda.AgendaList.Bucket
import campuslife.android.agenda.AgendaList.Fold
import campuslife.android.data.UserData
import campuslife.wire.Agenda
import campuslife.wire.ItemKind
import campuslife.wire.Progress
import java.time.LocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The "할 일" list of #117 decision 3, on Wednesday 2026-03-04 in Seoul: the week runs to Sunday 2026-03-08. */
class AgendaListTest {
    private val today = LocalDate.of(2026, 3, 4)

    @Test
    fun `an instant falls on its day in Seoul, so 15_00Z is the next day`() {
        val list = of(
            task("어제 끝", due = "\"2026-03-03T14:59:59.999Z\""),
            task("오늘 0시", due = "\"2026-03-03T15:00:00.000Z\""),
            task("오늘 끝", due = "\"2026-03-04T14:59:59.999Z\""),
            task("내일 0시", due = "\"2026-03-04T15:00:00.000Z\""),
        )

        assertEquals(
            mapOf(Bucket.PAST to listOf("어제 끝"), Bucket.TODAY to listOf("오늘 0시", "오늘 끝"), Bucket.THIS_WEEK to listOf("내일 0시")),
            titles(list),
        )
    }

    @Test
    fun `this week is tomorrow to Sunday, and an all-day date is its own date whatever its zone`() {
        val list = of(
            task("일요일", due = date("2026-03-08")),
            task("월요일", due = date("2026-03-09")),
            task("다른 zone의 일요일", due = date("2026-03-08", "America/Los_Angeles")),
        )

        assertEquals(
            mapOf(Bucket.THIS_WEEK to listOf("일요일", "다른 zone의 일요일"), Bucket.LATER to listOf("월요일")),
            titles(list),
        )
    }

    @Test
    fun `on a Sunday the week ends today, so the Monday after is later`() {
        val sunday = LocalDate.of(2026, 3, 8)
        val items = listOf(task("일요일", due = date("2026-03-08")), task("월요일", due = date("2026-03-09")), task("다음 일요일", due = date("2026-03-15")))

        val list = AgendaList.of(items, emptySet(), sunday)

        assertEquals(mapOf(Bucket.TODAY to listOf("일요일"), Bucket.LATER to listOf("월요일", "다음 일요일")), titles(list))
    }

    @Test
    fun `on a Monday the week runs to the Sunday six days on`() {
        val monday = LocalDate.of(2026, 3, 9)
        val items = listOf(
            task("어제 일요일", due = date("2026-03-08")),
            task("화요일", due = date("2026-03-10")),
            task("일요일", due = date("2026-03-15")),
            task("다음 월요일", due = date("2026-03-16")),
        )

        val list = AgendaList.of(items, emptySet(), monday)

        assertEquals(
            mapOf(Bucket.PAST to listOf("어제 일요일"), Bucket.THIS_WEEK to listOf("화요일", "일요일"), Bucket.LATER to listOf("다음 월요일")),
            titles(list),
        )
    }

    @Test
    fun `an entry over days that reaches today is today's, and one that ended before today is past`() {
        val list = of(
            item("축제", "event", starts = date("2026-03-02"), ends = date("2026-03-05"), allDay = true),
            item("지난 행사", "event", starts = date("2026-03-01"), ends = date("2026-03-03"), allDay = true),
        )

        assertEquals(mapOf(Bucket.PAST to listOf("지난 행사"), Bucket.TODAY to listOf("축제")), titles(list))
    }

    @Test
    fun `the window is today minus 14 days to today plus 27`() {
        val list = of(
            task("창 앞", due = date("2026-02-17")),
            task("창 첫날", due = date("2026-02-18")),
            task("창 끝날", due = date("2026-03-31")),
            task("창 뒤", due = date("2026-04-01")),
        )

        assertEquals(mapOf(Bucket.PAST to listOf("창 첫날"), Bucket.LATER to listOf("창 끝날")), titles(list))
        assertEquals(AgendaList.window(today).first to AgendaList.window(today).last, LocalDate.of(2026, 2, 18) to LocalDate.of(2026, 3, 31))
    }

    @Test
    fun `an item with no date shows under no date only for a kind with progress, and not when done`() {
        val list = of(
            task("날짜 없는 할 일"),
            task("끝낸 할 일", progress = "completed"),
            item("과제", "assignment", fields = """{"course_id":"$COURSE"}"""),
            item("기회", "opportunity", fields = """{"progress":"cancelled"}"""),
            item("메모", "note"),
            item("행사", "event"),
        )

        assertEquals(mapOf(Bucket.UNDATED to listOf("과제", "날짜 없는 할 일")), titles(list))
        assertEquals(listOf(null, Progress.PLANNED), list.rows.map { it.progress })
    }

    @Test
    fun `a done item shows checked from today on and not among the past`() {
        val list = of(
            task("지난 완료", progress = "completed", due = date("2026-03-03")),
            task("오늘 완료", progress = "completed", due = date("2026-03-04")),
            task("취소", progress = "cancelled", due = date("2026-03-20")),
            task("지난 미완료", due = date("2026-03-03")),
        )

        assertEquals(mapOf(Bucket.PAST to listOf("지난 미완료"), Bucket.TODAY to listOf("오늘 완료"), Bucket.LATER to listOf("취소")), titles(list))
        val done = list.rows.single { it.title == "오늘 완료" }
        assertTrue(done.checked && done.checkable)
        val cancelled = list.rows.single { it.title == "취소" }
        assertTrue(cancelled.cancelled)
        assertFalse(cancelled.checkable)
    }

    /** With no other list of them, and no search, a check would else hide for good what an Item says. */
    @Test
    fun `every done item stands in a bucket or among the done, the last changed first`() {
        val list = of(
            task("처음 끝낸 일", progress = "completed"),
            task("지난 완료", progress = "completed", due = date("2026-03-03")),
            task("오래전 완료", progress = "completed", due = date("2025-03-03")),
            task("오늘 완료", progress = "completed", due = date("2026-03-04")),
            task("먼 완료", progress = "completed", due = date("2026-09-01")),
            item("그만둔 기회", "opportunity", starts = date("2026-02-01"), due = date("2026-02-02"), fields = """{"progress":"cancelled"}"""),
            item("접수가 지난 기회", "opportunity", starts = date("2026-02-01"), due = date("2026-03-10"), fields = """{"progress":"completed"}"""),
            task("하지 않은 일"),
            item("메모", "note"),
        )

        assertEquals(listOf("그만둔 기회", "먼 완료", "오래전 완료", "지난 완료", "처음 끝낸 일"), list.done.map { it.title })
        assertEquals(listOf("오늘 완료", "접수가 지난 기회", "하지 않은 일"), list.rows.map { it.title })
        assertEquals(listOf(Agenda.Role.DUE, Agenda.Role.DUE, Agenda.Role.DUE, Agenda.Role.DUE, null), list.done.map { it.role })
        assertEquals(listOf(false, true, true, true, true), list.done.map { it.checkable && it.checked })
    }

    /** #311: an Item is never out of reach for its date (D55). The buckets hold 14 days back and 27 ahead. */
    @Test
    fun `what is open and beyond the buckets is past, the latest first, or to come, the soonest first`() {
        val list = of(
            task("지난해 일", due = date("2025-03-04")),
            task("14일 전", due = date("2026-02-18")),
            task("15일 전", due = date("2026-02-17")),
            task("27일 뒤", due = date("2026-03-31")),
            item("여름 시험", "exam", starts = date("2026-06-20"), fields = """{"course_id":"$COURSE"}"""),
            task("28일 뒤", due = date("2026-04-01")),
            task("끝낸 것", progress = "completed", due = date("2025-03-04")),
            item("지난 접수", "opportunity", starts = date("2026-01-01"), due = date("2026-05-01"), fields = """{"progress":"planned"}"""),
            item("열린 접수", "opportunity", starts = date("2026-01-01"), due = date("2026-03-05"), fields = """{"progress":"planned"}"""),
            item("강의", "lecture_session", fields = """{"course_id":"$COURSE","date":{"date":"2026-06-04","tz":"Asia/Seoul"}}"""),
        )

        assertEquals(listOf("15일 전", "지난해 일"), list.folded[Fold.PAST]?.map { it.title })
        assertEquals(listOf("28일 뒤", "지난 접수", "여름 시험"), list.folded[Fold.LATER]?.map { it.title })
        assertEquals(listOf(Agenda.Role.DUE, Agenda.Role.DUE, Agenda.Role.HAPPENS), list.folded[Fold.LATER]?.map { it.role })
        assertEquals(listOf("14일 전", "열린 접수", "27일 뒤"), list.rows.map { it.title })
        assertEquals(listOf("끝낸 것"), list.done.map { it.title })
    }

    @Test
    fun `classes and lecture sessions are no rows, and a kind without progress takes no check`() {
        val list = of(
            item("강의", "lecture_session", fields = """{"course_id":"$COURSE","date":{"date":"2026-03-04","tz":"Asia/Seoul"}}"""),
            item("자료구조", "course", fields = """{"schedule_slots":[]}"""),
            item("중간고사", "exam", due = "\"2026-03-04T01:00:00.000Z\"", fields = """{"course_id":"$COURSE"}"""),
            item("공지", "announcement", due = "\"2026-03-04T02:00:00.000Z\""),
        )

        assertEquals(mapOf(Bucket.TODAY to listOf("중간고사", "공지")), titles(list))
        assertEquals(listOf(false, false), list.rows.map { it.checkable })
    }

    @Test
    fun `a row carries the progress shown as it is, and its conflict`() {
        val unknown = task("새 값", progress = "archived", due = date("2026-03-04"))
        val absent = item("진행 없는 과제", "assignment", due = date("2026-03-04"), fields = """{"course_id":"$COURSE"}""")
        val list = AgendaList.of(listOf(unknown, absent), setOf(unknown.id), today)

        val rows = list.rows.associateBy { it.title }
        assertEquals(JsonPrimitive("archived") as JsonElement, rows.getValue("새 값").shownProgress)
        assertEquals(null, rows.getValue("새 값").progress)
        assertTrue(rows.getValue("새 값").checkable)
        assertTrue(rows.getValue("새 값").conflicted)
        assertEquals(JsonNull as JsonElement, rows.getValue("진행 없는 과제").shownProgress)
        assertFalse(rows.getValue("진행 없는 과제").conflicted)
    }

    @Test
    fun `a lecture session whose fields do not read is left out, and the rest of the list shows`() {
        val broken = item("깨진 강의", "lecture_session", fields = """{"course_id":"$COURSE","date":"어제"}""")

        val list = AgendaList.of(listOf(broken, task("과제", due = date("2026-03-04"))), emptySet(), today)

        assertEquals(listOf("과제"), list.rows.map { it.title })
    }

    @Test
    fun `an item with a start and a due time shows once for each, and one whose row says less than it may shows too`() {
        val unread = JsonObject(
            mapOf(
                "id" to JsonPrimitive(ID_2),
                "kind" to JsonPrimitive("task"),
                "title" to JsonPrimitive("제목과 기한만"),
                "due_at" to JsonPrimitive("2026-03-05T01:00:00.000Z"),
                "fields" to JsonObject(mapOf("progress" to JsonPrimitive("planned"))),
            ),
        )
        val list = AgendaList.of(
            listOf(
                item("발표", "task", starts = "\"2026-03-04T01:00:00.000Z\"", due = "\"2026-03-10T01:00:00.000Z\"", fields = """{"progress":"planned"}"""),
                UserData.ItemView(ID_2, ItemKind.TASK, unread),
            ),
            emptySet(),
            today,
        )

        assertEquals(
            listOf("발표" to Agenda.Role.HAPPENS, "제목과 기한만" to Agenda.Role.DUE, "발표" to Agenda.Role.DUE),
            list.rows.map { it.title to it.role },
        )
        assertEquals(list.rows.size, list.rows.map { it.key }.toSet().size)
    }

    private fun of(vararg items: UserData.ItemView) = AgendaList.of(items.toList(), emptySet(), today)

    private fun titles(list: AgendaList): Map<Bucket, List<String>> =
        list.buckets.filterValues { it.isNotEmpty() }.mapValues { (_, rows) -> rows.map { it.title } }

    private var made = 0

    private fun task(title: String, progress: String = "planned", due: String? = null) =
        item(title, "task", due = due, fields = """{"progress":"$progress"}""")

    private fun item(
        title: String,
        kind: String,
        starts: String? = null,
        due: String? = null,
        ends: String? = null,
        allDay: Boolean = false,
        fields: String = "{}",
    ): UserData.ItemView {
        val id = "%08x-0000-4000-8000-%012x".format(++made, made)
        val columns = listOfNotNull(
            starts?.let { "\"starts_at\":$it" },
            due?.let { "\"due_at\":$it" },
            ends?.let { "\"ends_at\":$it" },
            "\"all_day\":true".takeIf { allDay || listOfNotNull(starts, due, ends).any { it.startsWith("{") } },
        ).joinToString("") { ",$it" }
        val row = Json.parseToJsonElement(
            """{"id":"$id","kind":"$kind","schema_version":1,"title":"$title","fields":$fields,"rev":$made$columns}""",
        ) as JsonObject
        return UserData.ItemView(id, ItemKind(kind), row)
    }

    private fun date(day: String, tz: String = "Asia/Seoul") = """{"date":"$day","tz":"$tz"}"""

    private companion object {
        const val COURSE = "0b6c8f2e-3d4a-4e5b-9c6d-7e8f9a0b1c2d"
        const val ID_2 = "0000ffff-0000-4000-8000-00000000ffff"
    }
}
