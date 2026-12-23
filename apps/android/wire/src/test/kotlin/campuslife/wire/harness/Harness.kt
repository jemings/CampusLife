@file:UseSerializers(InstantSerializer::class, CalendarDateSerializer::class)

package campuslife.wire.harness

import campuslife.wire.Agenda
import campuslife.wire.AnnotationLayer
import campuslife.wire.Attachment
import campuslife.wire.CachedEntity
import campuslife.wire.CalendarDateSerializer
import campuslife.wire.CloudPolicy
import campuslife.wire.DateRange
import campuslife.wire.DateValue
import campuslife.wire.Inbox
import campuslife.wire.InstantSerializer
import campuslife.wire.Item
import campuslife.wire.ItemData
import campuslife.wire.LocalTimeRule
import campuslife.wire.Locator
import campuslife.wire.LocatorWords
import campuslife.wire.Material
import campuslife.wire.NoteCards
import campuslife.wire.Occurrence
import campuslife.wire.Progress
import campuslife.wire.Recall
import campuslife.wire.Reminders
import campuslife.wire.Srs
import campuslife.wire.Timeline
import campuslife.wire.captureMs
import campuslife.wire.currentArtifact
import campuslife.wire.occurrences
import campuslife.wire.positionAt
import campuslife.wire.segmentStarts
import campuslife.wire.text
import campuslife.wire.textHash
import campuslife.wire.wireJson
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Instant
import java.time.LocalDate
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

/** What one run found. Only forward and vector problems fail the run itself; the comparator judges the outputs. */
class HarnessReport(
    val written: Int,
    val forwardRead: Int,
    val vectorsRun: Int,
    val validProblems: List<String>,
    val forwardProblems: List<String>,
    val vectorProblems: List<String>,
) {
    val problems: List<String> get() = validProblems + forwardProblems + vectorProblems
}

/** The protocol of packages/api-contracts/HARNESS.md: valid fixtures round-trip into [out], forward ones decode, vectors agree. */
fun runHarness(fixtureRoot: Path, out: Path): HarnessReport {
    val validProblems = mutableListOf<String>()
    var written = 0
    for (fixture in fixtures(fixtureRoot.resolve("valid"))) {
        val target = out.resolve(fixture.schemaId).resolve(fixture.path.name)
        runCatching { codecFor(fixture.schemaId).roundTrip(fixture.path.readText()) }
            .onSuccess {
                target.parent.createDirectories()
                target.writeText(it)
                written++
            }
            .onFailure {
                target.deleteIfExists()
                validProblems += "valid/$fixture: $it"
            }
    }
    val forward = fixtures(fixtureRoot.resolve("forward"))
    val forwardProblems = forward.mapNotNull { fixture ->
        runCatching { codecFor(fixture.schemaId).read(fixture.path.readText()) }
            .exceptionOrNull()
            ?.let { "forward/$fixture: $it" }
    }
    val vectors = vectorChecks(fixtureRoot)
    val vectorProblems = vectors.mapNotNull { it() }
    return HarnessReport(written, forward.size, vectors.size, validProblems, forwardProblems, vectorProblems)
}

fun main(args: Array<String>) {
    if (args.size != 2) {
        System.err.println("usage: HarnessKt <fixture root> <output directory>")
        exitProcess(2)
    }
    val report = runHarness(Paths.get(args[0]), Paths.get(args[1]))
    report.problems.forEach(::println)
    println("${report.written} outputs written, ${report.forwardRead} forward fixtures read, ${report.vectorsRun} vectors run")
    exitProcess(if (report.forwardProblems.isEmpty() && report.vectorProblems.isEmpty()) 0 else 1)
}

private class Fixture(val schemaId: String, val path: Path) {
    override fun toString() = "$schemaId/${path.name}"
}

private fun fixtures(base: Path): List<Fixture> =
    jsonFiles(base).map { Fixture(base.relativize(it.parent).joinToString("/"), it) }

private fun jsonFiles(dir: Path): List<Path> =
    if (!dir.isDirectory()) {
        emptyList()
    } else {
        Files.walk(dir).use { paths ->
            paths.iterator().asSequence().filter { it.isRegularFile() && it.name.endsWith(".json") }.sorted().toList()
        }
    }

@Serializable
private class ResolveVector(
    val explicit: CloudPolicy?,
    @SerialName("course_default") val courseDefault: CloudPolicy?,
    @SerialName("global_default") val globalDefault: CloudPolicy,
    val expected: CloudPolicy,
)

@Serializable
private class MinVector(val policies: List<CloudPolicy>, val expected: CloudPolicy)

@Serializable
private class TextHashVector(val text: String, val hash: String)

@Serializable
private class TimeRuleVector(val rule: LocalTimeRule, val occurrences: List<Occurrence>)

@Serializable
private class CurrentVector(
    val artifacts: List<JsonObject>,
    @SerialName("subject_ref") val subjectRef: String,
    @SerialName("artifact_type") val artifactType: String,
    val expected: String?,
)

@Serializable
private class SegmentStartsVector(val timeline: Timeline, val segments: Long, val expected: List<Long>?)

@Serializable
private class PositionVector(val timeline: Timeline, @SerialName("mono_ns") val monoNs: Long, val expected: Long?)

@Serializable
private class CaptureMsVector(
    val timeline: Timeline,
    val segments: Long,
    val seq: Long,
    @SerialName("local_ms") val localMs: Long,
    val expected: Long?,
)

@Serializable
private class LocatorTextVector(val locator: JsonObject, val text: String)

@Serializable
private class InboxVector(val rows: List<CachedEntity>, val suggestions: List<String>, val captures: List<String>)

@Serializable
private class MaterialVector(
    val attachment: Attachment,
    val artifacts: List<JsonObject>,
    val layers: List<AnnotationLayer>,
    val expected: JsonObject,
)

@Serializable
private class RenderedTypesVector(val types: List<String>)

@Serializable
private class WindowVector(val first: LocalDate, val last: LocalDate)

/** An agenda entry as the agenda vectors write it: its last day only when its date has an end. */
@Serializable
private data class EntryVector(val id: String, val role: String, val first: LocalDate, val last: LocalDate?)

@Serializable
private class EntriesVector(val items: List<Item>, val window: WindowVector, val entries: List<EntryVector>)

@Serializable
private class LateVector(@SerialName("due_at") val dueAt: DateValue?, val reminders: List<Instant>, val late: List<Instant>)

@Serializable
private class DoneVector(val progress: List<Progress>)

@Serializable
private class MovedVector(val reminders: List<Instant>, val from: DateValue, val to: DateValue, val moved: List<Instant>?)

@Serializable
private data class ScheduleVector(
    val ease: Long,
    val reps: Long,
    val lapses: Long,
    val interval: Long,
    @SerialName("next_on") val nextOn: LocalDate?,
)

@Serializable
private class SrsVector(val recalls: List<Recall>, val expected: ScheduleVector?)

@Serializable
private data class ExpectedCards(val data: Map<String, ItemData>, val made: List<String>)

@Serializable
private class CardsVector(
    @SerialName("artifact_id") val artifactId: String,
    @SerialName("course_id") val courseId: String?,
    val blocks: List<JsonObject>,
    val cards: List<JsonObject>,
    val expected: ExpectedCards,
) {
    fun outcome(): ExpectedCards {
        val data = blocks.mapNotNull { block -> NoteCards.dataOf(block, artifactId, courseId)?.let { block.getValue("id").jsonPrimitive.content to it } }
        return ExpectedCards(data.toMap(), NoteCards.madeOf(blocks, artifactId, cards).toList())
    }
}

private fun Srs.Schedule.toVector() = ScheduleVector(ease, reps, lapses, interval, nextOn)

private fun Agenda.Entry.toVector() = EntryVector(item.id, role.wire, days.first, days.last.takeIf { end != null })

/** A Material as the material vectors write it: its name, and the Blob it opens when it opens one. */
private fun Material.toVector(): JsonObject {
    val (name, blob) = when (this) {
        is Material.Original -> "original" to blob
        is Material.Rendition -> "rendition" to blob
        Material.NoRendition -> "no_rendition" to null
        Material.Unsupported -> "unsupported" to null
        Material.Identifying -> "identifying" to null
    }
    return JsonObject(listOfNotNull("material" to JsonPrimitive(name), blob?.let { "blob" to JsonPrimitive(it) }).toMap())
}

/** The words of the Hub's review page, which the locator_text vectors hold (#64 decision 6). */
val hubWords = LocatorWords(
    page = { "p.$it" },
    partOfPage = ", part of the page",
    slide = { "slide $it" },
    shape = { ", shape $it" },
    paragraph = { "¶$it" },
    line = { "L$it" },
    lines = { start, end -> "L$start–$end" },
    partOfImage = "part of the image",
    wholeFile = "the whole file",
    unknownKind = { "a place of kind $it this Hub cannot show" },
)

/** One check per vector file; a check gives null when the Kotlin function agrees with the vector. */
private fun vectorChecks(root: Path): List<() -> String?> =
    jsonFiles(root.resolve("policy").resolve("resolve")).map { path ->
        agrees(root, path, ResolveVector.serializer()) {
            CloudPolicy.resolve(it.explicit, it.courseDefault, it.globalDefault) to it.expected
        }
    } + jsonFiles(root.resolve("policy").resolve("min")).map { path ->
        agrees(root, path, MinVector.serializer()) { CloudPolicy.effective(it.policies) to it.expected }
    } + jsonFiles(root.resolve("text_hash")).map { path ->
        agrees(root, path, TextHashVector.serializer()) { textHash(it.text) to it.hash }
    } + jsonFiles(root.resolve("time_rule").resolve("expand")).map { path ->
        agrees(root, path, TimeRuleVector.serializer()) { it.rule.occurrences() to it.occurrences }
    } + jsonFiles(root.resolve("current").resolve("pick")).map { path ->
        agrees(root, path, CurrentVector.serializer()) {
            currentArtifact(it.artifacts, it.subjectRef, it.artifactType)?.getValue("id")?.jsonPrimitive?.content to it.expected
        }
    } + jsonFiles(root.resolve("timeline").resolve("segment_starts")).map { path ->
        agrees(root, path, SegmentStartsVector.serializer()) { it.timeline.segmentStarts(it.segments) to it.expected }
    } + jsonFiles(root.resolve("timeline").resolve("position")).map { path ->
        agrees(root, path, PositionVector.serializer()) { it.timeline.positionAt(it.monoNs) to it.expected }
    } + jsonFiles(root.resolve("timeline").resolve("capture_ms")).map { path ->
        agrees(root, path, CaptureMsVector.serializer()) { it.timeline.captureMs(it.segments, it.seq, it.localMs) to it.expected }
    } + jsonFiles(root.resolve("locator_text")).map { path ->
        agrees(root, path, LocatorTextVector.serializer()) { Locator.read(it.locator).text(hubWords) to it.text }
    } + jsonFiles(root.resolve("inbox")).map { path ->
        agrees(root, path, InboxVector.serializer()) { vector ->
            val inbox = Inbox.of(vector.rows)
            Pair(inbox.suggestions.map { it.id }, inbox.captures.map { it.id }) to Pair(vector.suggestions, vector.captures)
        }
    } + jsonFiles(root.resolve("material")).map { path ->
        agrees(root, path, MaterialVector.serializer()) {
            Material.of(it.attachment, it.artifacts, it.layers).toVector() to it.expected
        }
    } + jsonFiles(root.resolve("rendered_media_types")).map { path ->
        agrees(root, path, RenderedTypesVector.serializer()) { Material.RENDERED_MEDIA_TYPES to it.types.toSet() }
    } + jsonFiles(root.resolve("agenda").resolve("entries")).map { path ->
        agrees(root, path, EntriesVector.serializer()) { vector ->
            Agenda.entries(vector.items, DateRange(vector.window.first, vector.window.last)).map { it.toVector() } to vector.entries
        }
    } + jsonFiles(root.resolve("reminders").resolve("late")).map { path ->
        agrees(root, path, LateVector.serializer()) { Reminders.late(it.dueAt, it.reminders) to it.late }
    } + jsonFiles(root.resolve("reminders").resolve("moved")).map { path ->
        agrees(root, path, MovedVector.serializer()) { Reminders.moved(it.reminders, it.from, it.to) to it.moved }
    } + jsonFiles(root.resolve("done")).map { path ->
        agrees(root, path, DoneVector.serializer()) { Agenda.DONE to it.progress.toSet() }
    } + jsonFiles(root.resolve("srs").resolve("schedule")).map { path ->
        agrees(root, path, SrsVector.serializer()) { Srs.schedule(it.recalls)?.toVector() to it.expected }
    } + jsonFiles(root.resolve("cards")).map { path ->
        agrees(root, path, CardsVector.serializer()) { it.outcome() to it.expected }
    }

private fun <V> agrees(root: Path, path: Path, serializer: KSerializer<V>, compute: (V) -> Pair<Any?, Any?>): () -> String? = {
    val name = root.relativize(path).joinToString("/")
    runCatching { compute(wireJson.decodeFromString(serializer, path.readText())) }.fold(
        onSuccess = { (actual, expected) -> if (actual == expected) null else "$name: gives $actual, the vector expects $expected" },
        onFailure = { "$name: $it" },
    )
}
