package campuslife.android.search

import campuslife.android.CampusLifeApplication
import campuslife.android.data.Captures.Incoming
import campuslife.android.data.Captures.NewFile
import campuslife.wire.AttachmentRole
import campuslife.wire.CloudPolicy
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.Origin
import campuslife.wire.OriginType
import campuslife.wire.wireJson
import campuslife.android.ui.SearchModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject

/** What the tests of the search put on the phone, through the ways the app has. Off the main thread, which Room refuses. */
internal class Shelf(private val app: CampusLifeApplication) {
    private val graph get() = app.graph

    fun item(kind: ItemKind, title: String, body: String? = null, fields: String = "{}"): String =
        graph.items.create(ItemData(kind, title, body = body, fields = wireJson.parseToJsonElement(fields).jsonObject))

    fun task(title: String, body: String? = null, progress: String = "planned"): String =
        item(ItemKind.TASK, title, body, """{"progress":"$progress"}""")

    fun file(name: String, content: String = name): String = graph.captures.capture(
        Origin(OriginType.IMPORT),
        listOf(Incoming({ content.byteInputStream() }, NewFile(AttachmentRole.FILE, CloudPolicy.LOCAL_ONLY, filename = name))),
    )

    fun note(text: String): String = graph.captures.capture(Origin(OriginType.MANUAL), emptyList(), userNote = text)

    fun address(url: String): String = graph.captures.capture(Origin(OriginType.SHARE), emptyList(), url = url)

    /** Words another app shared, as the app takes them in. */
    fun shared(text: String): String = graph.shares.keep(Origin(OriginType.SHARE), text, emptyList())!!

    /** What the search shows once it has answered [words]; it is started if it is not. */
    fun answer(words: String): SearchModel.Found = runBlocking {
        graph.search.start()
        graph.search.type(words)
        withTimeout(10_000) { graph.search.found.filterNotNull().first { it.query == words && !it.pending } }
    }

    fun titles(words: String): List<String> = answer(words).hits.map { it.title }

    /** What the search shows as the rows change, once [holds]. */
    fun until(holds: (SearchModel.Found) -> Boolean): SearchModel.Found = runBlocking {
        withTimeout(10_000) { graph.search.found.filterNotNull().first(holds) }
    }
}
