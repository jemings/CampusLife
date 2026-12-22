package campuslife.android.lectures

import campuslife.wire.ArtifactBody
import campuslife.wire.Locator
import campuslife.wire.MediaAnchor

/** A block of a transcript, with the [spans] of its file it was heard in, in ms; empty when it names none there. */
data class TranscriptLine(val text: String, val spans: List<LongRange>) {
    /** Where a press on the line goes: the start of its first span. */
    val startMs: Long? get() = spans.firstOrNull()?.first
}

/** The lines of the transcript of the Blob [of]: a ref to another Blob or of another kind has no place in it (D37). */
fun ArtifactBody.transcript(of: String): List<TranscriptLine> = emptyList()

/** The line heard at [ms]: the first with a span over it, whose end is not of it unless the span is an instant. Null between lines. */
fun List<TranscriptLine>.at(ms: Long): Int? = null

/** The line to show for [ms]: the one heard, or the last that began before it. */
fun List<TranscriptLine>.nearest(ms: Long): Int = at(ms) ?: indexOfLast { line -> line.startMs?.let { it <= ms } == true }.coerceAtLeast(0)
