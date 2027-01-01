package campuslife.android.search

import android.util.Log
import campuslife.android.data.CachedRow
import campuslife.wire.AttachmentRole
import campuslife.wire.DISPLAY_ZONE
import campuslife.wire.EntityName
import campuslife.wire.ItemKind
import campuslife.wire.Progress
import campuslife.wire.RelationType
import campuslife.wire.wireJson
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/** A thing on this phone that the search can find. Its texts are in NFC. */
data class Hit(
    val what: What,
    /** The id of the Item, of the Attachment for a file, and of the Capture for the rest. */
    val id: String,
    /** The kind of an Item, null for the rest. */
    val kind: ItemKind?,
    /** What it is called; empty for what has no name. */
    val title: String,
    val course: String?,
    val day: LocalDate?,
    val progress: Progress?,
    /** What else of it is searched. */
    val others: List<String>,
) {
    enum class What { ITEM, FILE, QUICK_NOTE, ADDRESS, NOTE }

    companion object {
        fun keyOf(what: What, id: String): String = "${what.name}:$id"
    }


    /** Unlike that of every other thing. */
    val key: String get() = keyOf(what, id)
}

/** How many things of each sort were looked through. */
data class Looked(val items: Int = 0, val files: Int = 0, val words: Int = 0)

/** What there is to search, ready to be scanned: in the order it is shown in. */
class Index internal constructor(private val entries: List<Entry>, val looked: Looked) {
    internal class Entry(val hit: Hit, val title: String, val all: String)

    /**
     * The things that have every word of [words], as [wordsOf] gives them: those whose name has them all first, each group
     * with the latest day first, those without a day last, then by name. None of no words. [check] is run now and then, and
     * ends the scan by throwing.
     */
    fun find(words: List<String>, check: () -> Unit = {}): List<Hit> {
        if (words.isEmpty()) return emptyList()
        val named = ArrayList<Hit>()
        val rest = ArrayList<Hit>()
        for ((at, entry) in entries.withIndex()) {
            if (at % BETWEEN_CHECKS == 0) check()
            if (words.all { it in entry.all }) (if (words.all { it in entry.title }) named else rest).add(entry.hit)
        }
        return named.apply { addAll(rest) }
    }

    /** The thing under [key], when it is among what is searched. */
    fun hit(key: String): Hit? = entries.firstOrNull { it.hit.key == key }?.hit

    /** Every text kept, for the test that nothing of what is deleted stays. */
    internal fun texts(): List<String> = entries.flatMap { listOf(it.hit.title, it.all) + it.hit.others }

    private companion object {
        const val BETWEEN_CHECKS = 1024
    }
}

/**
 * Makes an [Index] of the rows of items, captures, attachments and relations. What was read of a row is kept for the next
 * time the rows are given, for as long as its rev is the same and it is among them.
 */
class IndexReader {
    private sealed interface Read {
        class Item(
            val kind: ItemKind,
            val title: Text,
            val others: List<Text>,
            val courseId: String?,
            val day: LocalDate?,
            val progress: Progress?,
            val isTrashed: Boolean,
        ) : Read

        class Attachment(val captureId: String, val name: Text?, val cameAs: Text?) : Read

        class Capture(val note: Text?, val url: Text?, val day: LocalDate?) : Read
    }

    /** A text as it shows and as it is searched. */
    private class Text(val shown: String, val folded: String)

    private class Kept(val rev: Long, val read: Read?)

    private var kept = HashMap<String, Kept>()

    fun read(rows: List<CachedRow>): Index {
        val items = HashMap<String, Read.Item>()
        val attachments = HashMap<String, Read.Attachment>()
        val captures = HashMap<String, Read.Capture>()
        val about = HashMap<String, MutableList<String>>()
        val now = HashMap<String, Kept>(rows.size * 2)
        for (row in rows) {
            if (row.entity == EntityName.RELATION.value) {
                val (from, type, to) = row.id.split('|').takeIf { it.size == 3 } ?: continue
                if (type == RelationType.ABOUT.value) about.getOrPut(from) { ArrayList(1) }.add(to)
                continue
            }
            val key = "${row.entity}:${row.id}"
            val had = kept[key]?.takeIf { it.rev == row.rev } ?: Kept(row.rev, readOf(row))
            now[key] = had
            when (val read = had.read) {
                is Read.Item -> items[row.id] = read
                is Read.Attachment -> attachments[row.id] = read
                is Read.Capture -> captures[row.id] = read
                null -> Unit
            }
        }
        kept = now
        return indexOf(items, attachments, captures, about)
    }

    private fun indexOf(
        items: Map<String, Read.Item>,
        attachments: Map<String, Read.Attachment>,
        captures: Map<String, Read.Capture>,
        about: Map<String, List<String>>,
    ): Index {
        fun courseNamed(id: String?): String? =
            items[id]?.takeIf { it.kind == ItemKind.COURSE && !it.isTrashed }?.title?.shown

        /** The course of what [from] is about: one itself, or a lecture of it. */
        fun courseAbout(vararg from: String): String? = from.asSequence()
            .flatMap { about[it].orEmpty().asSequence() }
            .sorted()
            .firstNotNullOfOrNull { to ->
                val id = to.removePrefix("item:")
                val item = items[id]?.takeUnless { it.isTrashed }
                courseNamed(id) ?: courseNamed(item?.courseId?.takeIf { item.kind == ItemKind.LECTURE_SESSION })
            }

        val entries = ArrayList<Index.Entry>()
        var ofItems = 0
        var ofFiles = 0
        var ofWords = 0
        for ((id, item) in items) {
            if (item.isTrashed) continue
            val course = courseNamed(item.courseId) ?: courseAbout("item:$id").takeIf { item.kind != ItemKind.COURSE }
            entries += entry(Hit.What.ITEM, id, item.kind, item.title, course, item.day, item.progress, item.others)
            ofItems++
        }
        for ((id, file) in attachments) {
            val name = file.name ?: continue
            val came = listOfNotNull(file.cameAs?.takeIf { it.shown != name.shown })
            val course = courseAbout("attachment:$id", "capture:${file.captureId}")
            entries += entry(Hit.What.FILE, id, null, name, course, captures[file.captureId]?.day, null, came)
            ofFiles++
        }
        val filled = attachments.values.mapTo(HashSet()) { it.captureId }
        for ((id, capture) in captures) {
            val texts = listOfNotNull(capture.note, capture.url)
            if (texts.isEmpty()) continue
            val what = when {
                id in filled -> Hit.What.NOTE
                capture.url != null -> Hit.What.ADDRESS
                else -> Hit.What.QUICK_NOTE
            }
            entries += entry(what, id, null, NONE, courseAbout("capture:$id"), capture.day, null, texts)
            ofWords++
        }
        entries.sortWith(SHOWN)
        return Index(entries, Looked(ofItems, ofFiles, ofWords))
    }

    private fun entry(
        what: Hit.What,
        id: String,
        kind: ItemKind?,
        title: Text,
        course: String?,
        day: LocalDate?,
        progress: Progress?,
        others: List<Text>,
    ): Index.Entry {
        val hit = Hit(what, id, kind, title.shown, course, day, progress, others.map { it.shown })
        // A word has no space, and so none is found across two texts.
        val all = if (others.isEmpty()) title.folded else others.joinToString(" ", prefix = "${title.folded} ") { it.folded }
        return Index.Entry(hit, title.folded, all)
    }

    /** Null for a row of another sort, and for one that cannot be read, which is not found. */
    private fun readOf(row: CachedRow): Read? = try {
        val json = wireJson.parseToJsonElement(row.data).jsonObject
        when (row.entity) {
            EntityName.ITEM.value -> itemOf(json)
            EntityName.ATTACHMENT.value -> attachmentOf(json)
            EntityName.CAPTURE.value -> Read.Capture(json.text("user_note"), json.text("url"), dayOf(json["created_at"]))
            else -> null
        }
    } catch (unreadable: IllegalArgumentException) {
        Log.w(TAG, "a ${row.entity} ${row.id} cannot be read")
        null
    }

    private fun itemOf(json: JsonObject): Read.Item? {
        val kind = ItemKind(json.string("kind") ?: return null)
        val title = json.text("title") ?: return null
        val fields = json["fields"] as? JsonObject ?: JsonObject(emptyMap())
        val choices = ((fields["mcq"] as? JsonObject)?.get("choices") as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.takeIf { choice -> choice.isString }?.content?.let(::textOf) }
        val day = dayOf(fields["date"]) ?: dayOf(json["due_at"]) ?: dayOf(json["starts_at"])
        val progress = fields["progress"]?.let { wireJson.decodeFromJsonElement(Progress.serializer(), it) }
        val others = listOfNotNull(json.text("body")) + choices + listOfNotNull(fields.text("url"))
        return Read.Item(kind, title, others, fields.string("course_id"), day, progress, isTrashed = json.string("deleted_at") != null)
    }

    private fun attachmentOf(json: JsonObject): Read.Attachment? {
        val role = wireJson.decodeFromJsonElement(AttachmentRole.serializer(), json["role"] ?: return null)
        if (role != AttachmentRole.FILE && role != AttachmentRole.TEXT) return null
        val came = json.text("original_filename")
        return Read.Attachment(json.string("capture_id") ?: return null, json.text("title") ?: came, came)
    }

    /** The day of an instant, as it is in Korea, or of a local_date; null for neither. */
    private fun dayOf(value: JsonElement?): LocalDate? = try {
        when (value) {
            is JsonPrimitive -> value.takeIf { it.isString }?.let { Instant.parse(it.content).atZone(ZONE).toLocalDate() }
            is JsonObject -> value.string("date")?.let(LocalDate::parse)
            else -> null
        }
    } catch (unreadable: DateTimeParseException) {
        null
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.text(key: String): Text? = string(key)?.takeIf { it.isNotEmpty() }?.let(::textOf)

    private fun textOf(written: String): Text {
        val shown = nfcOf(written)
        return Text(shown, fold(shown))
    }

    private companion object {
        const val TAG = "IndexReader"
        val ZONE: ZoneId = ZoneId.of(DISPLAY_ZONE)
        val NONE = Text("", "")

        val SHOWN: Comparator<Index.Entry> = compareByDescending<Index.Entry, LocalDate?>(nullsFirst<LocalDate>()) { it.hit.day }
            .thenBy { it.hit.title }
            .thenBy { it.hit.key }
    }
}
