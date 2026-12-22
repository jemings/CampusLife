package campuslife.wire

import kotlin.reflect.KClass
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/**
 * locator/locator: one place in an original (D13, E17), as the Hub sent it in a Suggestion's evidence. Each known kind
 * is typed; a kind this build does not know is [Unknown], kept whole. Pages and slides count from 1, other indexes
 * from 0. v may grow, and a known kind of a later v reads as its kind.
 */
sealed interface Locator {
    /** The Blob the place is in: absent only for a media_time on a Capture's recording, or an unknown kind without one. */
    val blob: String?

    @Serializable
    data class PdfPage(val v: Long, override val blob: String, val page: Long, val box: JsonArray? = null) : Locator

    @Serializable
    data class Slide(val v: Long, override val blob: String, val slide: Long, val shape: Long? = null) : Locator

    @Serializable
    data class DocPath(
        val v: Long,
        override val blob: String,
        @SerialName("heading_path") val headingPath: List<String>,
        @SerialName("block_index") val blockIndex: Long,
    ) : Locator {
        init {
            require(blockIndex >= 0) { "a doc_path block_index counts from 0" }
        }
    }

    @Serializable
    data class SheetRange(val v: Long, override val blob: String, val sheet: String? = null, val a1: String) : Locator

    /** A span, or with startMs = endMs an instant, of the timeline its anchor names (D15, D33). */
    @Serializable(with = MediaTimeSerializer::class)
    data class MediaTime(val v: Long, val anchor: MediaAnchor, val startMs: Long, val endMs: Long) : Locator {
        override val blob: String? get() = (anchor as? MediaAnchor.Blob)?.sha256
    }

    @Serializable
    data class ImageRegion(val v: Long, override val blob: String, val box: JsonArray) : Locator

    @Serializable
    data class WebSnapshot(val v: Long, override val blob: String, val url: String, val anchor: String? = null) : Locator

    @Serializable
    data class LineRange(
        val v: Long,
        override val blob: String,
        @SerialName("start_line") val startLine: Long,
        @SerialName("end_line") val endLine: Long,
    ) : Locator

    @Serializable
    data class ArchiveMember(val v: Long, override val blob: String, val member: List<String>) : Locator

    @Serializable
    data class Document(val v: Long, override val blob: String) : Locator

    /** Handwriting on a page of the PDF [blob]: the layer, and by its sha256 the revision that was read (D42). */
    @Serializable
    data class Annotation(
        val v: Long,
        override val blob: String,
        val page: Long,
        val layer: String,
        val strokes: String,
        val box: JsonArray? = null,
    ) : Locator

    /** A kind this build does not know: shown as evidence of its Blob when it has one (HARNESS "Locator·Suggestion"). */
    data class Unknown(val kind: String, val json: JsonObject) : Locator {
        override val blob: String? get() = (json["blob"] as? JsonPrimitive)?.contentOrNull
    }

    fun toJson(): JsonObject = when (this) {
        is Unknown -> json
        else -> knownKinds.first { it.type.isInstance(this) }.encode(this)
    }

    companion object {
        fun read(json: JsonObject): Locator {
            val kind = (json["kind"] as? JsonPrimitive)?.contentOrNull ?: error("a Locator without a kind")
            return knownKinds.firstOrNull { it.kind == kind }?.decode(json) ?: Unknown(kind, json)
        }
    }
}

/** The timeline a media_time is on: a Capture's recording (capture) or a Blob's own timeline (blob). */
sealed interface MediaAnchor {
    data class Capture(val id: String) : MediaAnchor

    data class Blob(val sha256: String) : MediaAnchor
}

/** A media_time as the Hub writes it: capture and blob are two members, of which exactly one is there. */
@Serializable
private class MediaTimeMembers(
    val v: Long,
    val capture: String? = null,
    val blob: String? = null,
    @SerialName("start_ms") val startMs: Long,
    @SerialName("end_ms") val endMs: Long,
)

internal object MediaTimeSerializer : KSerializer<Locator.MediaTime> {
    override val descriptor: SerialDescriptor = MediaTimeMembers.serializer().descriptor

    override fun serialize(encoder: Encoder, value: Locator.MediaTime) {
        val members = when (val anchor = value.anchor) {
            is MediaAnchor.Capture -> MediaTimeMembers(value.v, capture = anchor.id, startMs = value.startMs, endMs = value.endMs)
            is MediaAnchor.Blob -> MediaTimeMembers(value.v, blob = anchor.sha256, startMs = value.startMs, endMs = value.endMs)
        }
        encoder.encodeSerializableValue(MediaTimeMembers.serializer(), members)
    }

    override fun deserialize(decoder: Decoder): Locator.MediaTime {
        val members = decoder.decodeSerializableValue(MediaTimeMembers.serializer())
        val anchor = when {
            members.capture != null && members.blob == null -> MediaAnchor.Capture(members.capture)
            members.blob != null && members.capture == null -> MediaAnchor.Blob(members.blob)
            else -> throw SerializationException("a media_time has exactly one of capture and blob")
        }
        return Locator.MediaTime(members.v, anchor, members.startMs, members.endMs)
    }
}

private class KnownLocator<T : Locator>(val kind: String, val type: KClass<T>, val serializer: KSerializer<T>) {
    fun decode(json: JsonObject): Locator = wireJson.decodeFromJsonElement(serializer, json)

    fun encode(locator: Locator): JsonObject =
        JsonObject(mapOf("kind" to JsonPrimitive(kind)) + wireJson.encodeToJsonElement(serializer, type.java.cast(locator)).jsonObject)
}

private val knownKinds = listOf(
    KnownLocator("pdf_page", Locator.PdfPage::class, Locator.PdfPage.serializer()),
    KnownLocator("slide", Locator.Slide::class, Locator.Slide.serializer()),
    KnownLocator("doc_path", Locator.DocPath::class, Locator.DocPath.serializer()),
    KnownLocator("sheet_range", Locator.SheetRange::class, Locator.SheetRange.serializer()),
    KnownLocator("media_time", Locator.MediaTime::class, Locator.MediaTime.serializer()),
    KnownLocator("image_region", Locator.ImageRegion::class, Locator.ImageRegion.serializer()),
    KnownLocator("web_snapshot", Locator.WebSnapshot::class, Locator.WebSnapshot.serializer()),
    KnownLocator("line_range", Locator.LineRange::class, Locator.LineRange.serializer()),
    KnownLocator("archive_member", Locator.ArchiveMember::class, Locator.ArchiveMember.serializer()),
    KnownLocator("document", Locator.Document::class, Locator.Document.serializer()),
    KnownLocator("annotation", Locator.Annotation::class, Locator.Annotation.serializer()),
)

/**
 * The words a screen puts around a place's numbers and names. The rule that arranges them is the contract's
 * locator_text vectors (#64 decision 6), which hold the Hub's English words; a screen passes its own.
 */
class LocatorWords(
    val page: (Long) -> String,
    val partOfPage: String,
    val slide: (Long) -> String,
    val shape: (Long) -> String,
    /** The paragraph under the headings of a doc_path, counted from 1: up to 2^63, past a Long. */
    val paragraph: (ULong) -> String,
    val line: (Long) -> String,
    val lines: (start: Long, end: Long) -> String,
    val partOfImage: String,
    val wholeFile: String,
    val unknownKind: (String) -> String,
)

/** Where the Locator points, as a person reads it (#9 decision 10). */
fun Locator.text(words: LocatorWords): String = when (this) {
    is Locator.PdfPage -> words.page(page) + if (box != null) words.partOfPage else ""
    is Locator.Annotation -> words.page(page) + if (box != null) words.partOfPage else ""
    is Locator.Slide -> words.slide(slide) + (shape?.let(words.shape) ?: "")
    is Locator.DocPath -> {
        val paragraph = words.paragraph(blockIndex.toULong() + 1u)
        if (headingPath.isEmpty()) paragraph else "§ ${headingPath.joinToString(" › ")} $paragraph"
    }
    is Locator.SheetRange -> sheet?.let { "$it!$a1" } ?: a1
    is Locator.MediaTime -> {
        val start = clock(startMs)
        val end = clock(endMs)
        if (start == end) start else "$start–$end"
    }
    is Locator.ImageRegion -> words.partOfImage
    is Locator.WebSnapshot -> url + (anchor?.let { "#$it" } ?: "")
    is Locator.LineRange -> if (startLine == endLine) words.line(startLine) else words.lines(startLine, endLine)
    is Locator.ArchiveMember -> member.joinToString(" › ")
    is Locator.Document -> words.wholeFile
    is Locator.Unknown -> words.unknownKind(kind)
}

/** HH:MM:SS of whole seconds; the hours grow past two digits. */
private fun clock(milliseconds: Long): String {
    val seconds = milliseconds / 1000
    return listOf(seconds / 3600, seconds / 60 % 60, seconds % 60).joinToString(":") { it.toString().padStart(2, '0') }
}
