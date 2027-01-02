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
    enum class What { ITEM, FILE, QUICK_NOTE, ADDRESS, NOTE, SHARED }

    companion object {
        fun keyOf(what: What, id: String): String = "${what.name}:$id"

        /** What [keyOf] made [key] of. */
        fun ofKey(key: String): Pair<What, String> = What.valueOf(key.substringBefore(':')) to key.substringAfter(':')
    }

    /** Unlike that of every other thing. */
    val key: String get() = keyOf(what, id)
}

/** How many things of each sort were looked through. */
data class Looked(val items: Int = 0, val files: Int = 0, val words: Int = 0, val shared: Int = 0)

/** What there is to search, ready to be scanned: in the order it is shown in. */
class Index internal constructor(
    private val entries: List<Entry>,
    val looked: Looked,
    /** Whether shared texts are still to be read ([IndexReader.readShared]): their words are not among these yet. */
    val pending: Boolean,
) {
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
 * time the rows are given, for as long as its rev is the same and it is among them. The words of a shared text are in no row:
 * [wordsIn] gives them from its original, which never changes under its sha256, so they are kept by it while a row here names
 * it. Only one call at a time.
 */
class IndexReader(private val wordsIn: (sha256: String) -> String? = { null }) {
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

        /** [shared] is the sha256 of a text another app shared, null for any other. What has no [name] either is not found itself. */
        class Attachment(val captureId: String, val name: Text?, val cameAs: Text?, val shared: String?) : Read

        class Capture(val note: Text?, val url: Text?, val day: LocalDate?) : Read
    }

    /** A text as it shows and as it is searched. */
    private class Text(val shown: String, val folded: String)

    private class Kept(val rev: Long, val read: Read?)

    /** What was read of the rows given last. */
    private class Rows(
        val items: Map<String, Read.Item>,
        val attachments: Map<String, Read.Attachment>,
        val captures: Map<String, Read.Capture>,
        val about: Map<String, List<String>>,
    ) {
        val shared: Set<String> = attachments.values.mapNotNullTo(HashSet()) { it.shared }
    }

    private var kept = HashMap<String, Kept>()
    private var last = Rows(emptyMap(), emptyMap(), emptyMap(), emptyMap())

    /** The words of the shared texts read so far, by sha256; null for one that could not be. */
    private val words = HashMap<String, Text?>()

    /** Reads the shared texts of the rows given last that were not read yet, and makes their [Index] anew. [check] as [Index.find]'s. */
    fun readShared(check: () -> Unit = {}): Index {
        for (sha256 in last.shared) {
            if (sha256 in words) continue
            check()
            words[sha256] = wordsIn(sha256)?.let(::textOf)
        }
        return indexOf(last)
    }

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
        last = Rows(items, attachments, captures, about)
        words.keys.retainAll(last.shared)
        return indexOf(last)
    }

    private fun indexOf(rows: Rows): Index {
        val items = rows.items
        val attachments = rows.attachments
        val captures = rows.captures
        val about = rows.about

        fun courseNamed(id: String?): String? =
            items[id]?.takeIf { it.kind == ItemKind.COURSE && !it.isTrashed }?.title?.shown

        /** The course of what [from] is about: one itself, or a lecture of it. */
        fun courseAbout(from: List<String>): String? = from.asSequence()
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
        var ofShared = 0
        for ((id, item) in items) {
            if (item.isTrashed) continue
            val course = courseNamed(item.courseId) ?: courseAbout(listOf("item:$id")).takeIf { item.kind != ItemKind.COURSE }
            entries += entry(Hit.What.ITEM, id, item.kind, item.title, course, item.day, item.progress, item.others)
            ofItems++
        }
        for ((id, file) in attachments) {
            val content = file.shared?.let { words[it] }
            // Without a name there is nothing to find until its words are read.
            val name = file.name ?: if (content != null) NONE else continue
            val others = listOfNotNull(file.cameAs?.takeIf { it.shown != name.shown }, content)
            val course = courseAbout(listOf("attachment:$id", "capture:${file.captureId}"))
            val what = if (file.shared == null) Hit.What.FILE else Hit.What.SHARED
            entries += entry(what, id, null, name, course, captures[file.captureId]?.day, null, others)
            if (file.shared == null) ofFiles++ else if (content != null) ofShared++
        }
        val parts = attachments.entries.groupBy({ it.value.captureId }) { "attachment:${it.key}" }
        for ((id, capture) in captures) {
            val texts = listOfNotNull(capture.note, capture.url)
            if (texts.isEmpty()) continue
            val originals = parts[id].orEmpty()
            val what = when {
                originals.isNotEmpty() -> Hit.What.NOTE
                capture.url != null -> Hit.What.ADDRESS
                else -> Hit.What.QUICK_NOTE
            }
            entries += entry(what, id, null, NONE, courseAbout(originals + "capture:$id"), capture.day, null, texts)
            ofWords++
        }
        entries.sortWith(SHOWN)
        return Index(entries, Looked(ofItems, ofFiles, ofWords, ofShared), pending = rows.shared.any { it !in words })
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
        val others = listOfNotNull(json.text("body")) + TYPED.mapNotNull { fields.text(it) } + choices + listOfNotNull(fields.text("url"))
        return Read.Item(kind, title, others, fields.string("course_id"), day, progress, isTrashed = json.string("deleted_at") != null)
    }

    private fun attachmentOf(json: JsonObject): Read.Attachment? {
        val role = wireJson.decodeFromJsonElement(AttachmentRole.serializer(), json["role"] ?: return null)
        val capture = json.string("capture_id") ?: return null
        if (role != AttachmentRole.FILE && role != AttachmentRole.TEXT) return Read.Attachment(capture, name = null, cameAs = null, shared = null)
        val came = json.text("original_filename")
        val shared = if (role == AttachmentRole.TEXT) json.string("blob_sha256") ?: return null else null
        return Read.Attachment(capture, json.text("title") ?: came, came, shared)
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

        /** The members of the fields of an Item that are whatever was typed (FreeTextTest reads them off the schemas). */
        val TYPED = listOf(
            "instructor", "room", "place_text", "scope_text", "submission", "eligibility_text", "documents_text", "due_text",
        )
        val ZONE: ZoneId = ZoneId.of(DISPLAY_ZONE)
        val NONE = Text("", "")

        val SHOWN: Comparator<Index.Entry> = compareByDescending<Index.Entry, LocalDate?>(nullsFirst<LocalDate>()) { it.hit.day }
            .thenBy { it.hit.title }
            .thenBy { it.hit.key }
    }
}
