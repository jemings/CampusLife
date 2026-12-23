package campuslife.android

import campuslife.android.HubRows.id
import campuslife.android.data.CachedRow
import campuslife.android.ui.LecturesRig
import campuslife.wire.Locator
import campuslife.wire.MediaAnchor
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/** What evidence may cite, one of each kind, as the Hub sends its rows, and the citations of it. */
internal object EvidenceRows {
    val PDF = "d0".repeat(32)
    val DECK = "d1".repeat(32)
    val RENDITION = "d2".repeat(32)
    val EXTRACTION = "d3".repeat(32)
    val FIRST = "b1".repeat(32)
    val SECOND = "b2".repeat(32)
    val PHOTO = "b3".repeat(32)
    val SOUND = "b4".repeat(32)
    val SUBTITLE = "b5".repeat(32)
    val UNKNOWN = "b6".repeat(32)

    /** The slides of [DECK], as many as the pages of its rendition. */
    const val SLIDES = 12
    private const val PPTX = "application/vnd.openxmlformats-officedocument.presentationml.presentation"

    val rows: List<CachedRow> = listOf(
        HubRows.captured(30, "2026-03-01T00:00:00.000Z", origin = "import"),
        HubRows.attachment(31, 30, PDF, "file", "과제.pdf", "application/pdf"),
        HubRows.attachment(32, 30, DECK, "file", "3주차.pptx", PPTX),
        HubRows.artifact(42, "rendition", "blob:$DECK", RENDITION),
        HubRows.artifact(43, "extraction", "blob:$DECK", EXTRACTION),
        HubRows.attachment(33, 30, SOUND, "file", "강의.m4a", "audio/mp4"),
        HubRows.attachment(34, 30, SUBTITLE, "file", "자막.srt", "application/x-subrip"),
        HubRows.captured(20, "2026-03-02T01:00:00.000Z", timeline = HubRows.timeline(0, 60_000, end = 120_000)),
        HubRows.part(21, 20, FIRST, 0),
        HubRows.part(22, 20, SECOND, 1),
        HubRows.attachment(23, 20, PHOTO, "photo"),
    )

    /** The bodies of the Blobs, by sha256. */
    val bodies: Map<String, String> = mapOf(
        PDF to "%PDF-1.7",
        RENDITION to "%PDF-1.7",
        EXTRACTION to LecturesRig.body(*(1..SLIDES).map { LecturesRig.block("s$it", "슬라이드 $it", refs = LecturesRig.slide(DECK, it)) }.toTypedArray()),
        FIRST to "소리",
        SECOND to "소리",
        PHOTO to "그림",
        SOUND to "소리",
    )

    val page = Locator.PdfPage(1, PDF, 7)
    val slide = Locator.Slide(1, DECK, 7)
    val time = timeOf(MediaAnchor.Capture(id(20)), 70_000)
    val photo = Locator.ImageRegion(1, PHOTO, JsonArray(listOf(0, 0, 1, 1).map(::JsonPrimitive)))
    val file = Locator.Document(1, PDF)

    fun timeOf(anchor: MediaAnchor, ms: Long) = Locator.MediaTime(1, anchor, ms, ms + 1_000)

    /** A citation of each kind that opens, as JSON: what its button is called, and what it is called once open. */
    class Kind(val name: String, val json: String, val button: (CampusText) -> String, val title: (CampusText) -> String)

    val kinds: List<Kind> = listOf(
        Kind("쪽", LecturesRig.page(PDF, 7), { it.of(R.string.inbox_open_page_named, 7L) }) { "과제.pdf" },
        Kind("슬라이드", LecturesRig.slide(DECK, 7), { it.of(R.string.inbox_open_slide_named, 7L) }) { "3주차.pptx" },
        Kind("녹음", LecturesRig.time(id(20), 70_000, 71_000, capture = true), { it.of(R.string.inbox_play_named, "00:01:10") }) {
            it.of(R.string.lectures_recording, "2026-03-02 10:00")
        },
        Kind("사진", LecturesRig.photo(PHOTO), { it.of(R.string.inbox_open_photo_named) }) { it.of(R.string.lectures_photo, "2026-03-02 10:00") },
        Kind("파일", """{"v":1,"kind":"document","blob":"$PDF"}""", { it.of(R.string.inbox_open_file_named) }) { "과제.pdf" },
    )

    /** The words of the app. */
    fun interface CampusText {
        fun of(id: Int, vararg args: Any): String
    }

    /** What a card, whose refs these are, rests on. */
    fun refs(vararg cited: String) = """[{"key":"1","locators":[${cited.joinToString(",")}]}]"""
}
