package campuslife.wire

/*
 * Places on a recording's timeline (D15, #8 decisions 2 and 14; HARNESS "timeline vector"). A Capture-anchored
 * media_time is a position on the recording the Capture's timeline describes, its audio_segment Attachments joined in
 * seq order. A mono_ns given to these functions must come from the timeline's boot: the clock restarts with each boot,
 * and they cannot tell. All three read the events in mono_ns order, events of the same mono_ns as listed.
 */

private const val NS_PER_MS = 1_000_000L

/** The events by mono_ns; sortedBy is stable, so events of the same mono_ns stay as listed. */
private fun Timeline.inClockOrder(): List<TimelineEvent> = events.sortedBy { it.monoNs }

/**
 * Where each of the recording's [segments] begins on it, in seq order; null when the timeline does not give one start
 * for each. The first begins at 0, whether or not a segment_open marks it; each later one at the media_pos_ms of a
 * segment_open past 0, in clock order, an open at the start the last one gave adding none.
 */
fun Timeline.segmentStarts(segments: Long): List<Long>? {
    val starts = mutableListOf(0L)
    for (event in inClockOrder()) {
        if (event.type == TimelineEventType.SEGMENT_OPEN && event.mediaPosMs > 0 && event.mediaPosMs != starts.last()) {
            starts += event.mediaPosMs
        }
    }
    return starts.takeIf { it.size.toLong() == segments }
}

/**
 * The position on the recording at the monotonic time [monoNs], in whole milliseconds; null before the first event or
 * after the last. Between two events in clock order the position runs with the clock from the earlier one's but never
 * past the later one's: it holds through a pause and keeps running through a call.
 */
fun Timeline.positionAt(monoNs: Long): Long? {
    val ordered = inClockOrder()
    if (ordered.isEmpty() || monoNs < ordered.first().monoNs || monoNs > ordered.last().monoNs) return null
    for ((here, after) in ordered.zipWithNext()) {
        if (monoNs in here.monoNs..after.monoNs) {
            val ran = (monoNs - here.monoNs) / NS_PER_MS
            return here.mediaPosMs + minOf(ran, after.mediaPosMs - here.mediaPosMs)
        }
    }
    return ordered.last().mediaPosMs
}

/**
 * The position on the recording of [localMs] into the segment of [seq]; null when [segmentStarts] gives it no start or
 * the position is past Long, as in every language.
 */
fun Timeline.captureMs(segments: Long, seq: Long, localMs: Long): Long? {
    val starts = segmentStarts(segments) ?: return null
    if (seq !in 0L until starts.size.toLong()) return null
    return try {
        Math.addExact(starts[seq.toInt()], localMs)
    } catch (_: ArithmeticException) {
        null
    }
}
