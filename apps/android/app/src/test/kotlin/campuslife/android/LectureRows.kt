package campuslife.android

import campuslife.android.HubRows.id
import campuslife.android.data.CachedRow
import campuslife.android.ui.LecturesRig
import java.io.File

/** A lecture with everything one may have, and its note, its recording and the transcript of it among the originals. */
internal object LectureRows {
    const val TITLE = "3주차 연결 리스트의 삽입과 삭제 그리고 순회"
    const val COURSE = "데이터 구조와 알고리즘 그리고 그 응용"
    const val FILE = "3주차 데이터 구조와 알고리즘 강의 자료.pdf"
    const val FIRST = "앞 노드를 알면 삽입은 O(1)이다."

    /** One word longer than the narrowest pane is wide. */
    val LONG = "연결리스트삽입삭제".repeat(12)
    const val PARAGRAPHS = 40
    val NOTE = "a1".repeat(32)
    val AUDIO = "b1".repeat(32)
    val QUIZ_BLOCK = "0f".repeat(32)
    const val SPOKEN = "그래서 앞 노드를 먼저 찾습니다."
    private val TRANSCRIPT = "a4".repeat(32)
    val PDF = "a3".repeat(32)

    val rows: List<CachedRow> = listOf(
        HubRows.course(5, COURSE),
        HubRows.lecture(1, TITLE, course = 5, summary = """{"pending":1}"""),
        HubRows.note(41, 1, NOTE),
        HubRows.note(40, 1, "a0".repeat(32), "2026-03-01T05:00:00.000Z"),
        HubRows.captured(30, "2026-03-01T00:00:00.000Z", origin = "import"),
        HubRows.attachment(31, 30, PDF, "file", FILE, "application/pdf"),
        HubRows.relation("attachment:${id(31)}", "about", "item:${id(1)}"),
        HubRows.captured(20, "2026-03-02T01:00:00.000Z", timeline = HubRows.timeline(0, end = 60_000)),
        HubRows.part(21, 20, AUDIO, 0),
        HubRows.artifact(43, "transcript", "blob:$AUDIO", TRANSCRIPT),
        HubRows.attachment(22, 20, "b2".repeat(32), "photo"),
        HubRows.relation("capture:${id(20)}", "about", "item:${id(1)}"),
    )

    /** Puts [rows] in the store of [graph], the one of [app], and what is here of them among its originals. */
    fun put(app: CampusLifeApplication, graph: AppGraph = app.graph) {
        for (row in rows) graph.db.cache().put(row)
        val originals = File(app.filesDir, AppGraph.BLOBS).apply { mkdirs() }
        val blocks = buildList {
            add(LecturesRig.block("h", "삽입과 삭제", "heading"))
            add(LecturesRig.block("a", FIRST, refs = LecturesRig.page(PDF, 7)))
            add(LecturesRig.block("l", LONG))
            add(LecturesRig.block(QUIZ_BLOCK, "스택에서 먼저 나오는 것은?", "quiz", payload = """{"choices":["먼저 넣은 것","나중에 넣은 것"],"answer":1}"""))
            for (at in 1..PARAGRAPHS) add(LecturesRig.block("p$at", "문단 $at"))
        }
        val warnings = """{"code":"inputs_excluded","payload":{"count":2}},{"code":"moon_phase"}"""
        File(originals, NOTE).writeText(LecturesRig.body(*blocks.toTypedArray(), warnings = warnings))
        File(originals, AUDIO).writeText("소리")
        val lines = (0 until 30).map { LecturesRig.block("s$it", if (it == 1) SPOKEN else "$it. $LONG", "segment", LecturesRig.time(AUDIO, it * 2_000L, it * 2_000L + 2_000)) }
        File(originals, TRANSCRIPT).writeText(LecturesRig.body(*lines.toTypedArray()))
    }
}
