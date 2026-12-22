package campuslife.wire

/** A recording a Capture holds: its timeline, and the Blobs of the audio segments the app holds, by seq. */
data class Recording(val timeline: Timeline?, val segments: Map<Long, String>) {
    /**
     * The segment [ms] falls in on the recording, and where in it, as the Hub's evidence._on_segment places it (#8
     * decision 22): the recording has max(seq) + 1 segments of those held, the timeline gives their starts, and ms is in
     * the last that starts at or before it, so a start is in the segment it starts. Null without a timeline, without a
     * segment held, when the timeline gives no start for each, before the recording, or when the segment it falls in is
     * not held (purged).
     */
    fun place(ms: Long): Jump.Media? {
        val last = segments.keys.maxOrNull() ?: return null
        val starts = timeline?.segmentStarts(last + 1) ?: return null
        if (ms < 0) return null
        val seq = bisectRight(starts, ms) - 1
        return segments[seq.toLong()]?.let { Jump.Media(it, ms - starts[seq]) }
    }

    companion object {
        /** The recording of [capture] in [attachments]: of two segments of one seq the one with the greatest id, as the Hub's. */
        fun of(capture: Capture, attachments: List<Attachment>): Recording {
            val segments = attachments
                .filter { it.captureId == capture.id && it.role == AttachmentRole.AUDIO_SEGMENT }
                .sortedByDescending { it.id }
                .mapNotNull { segment -> segment.seq?.let { it to segment.blobSha256 } }
            return Recording(capture.timeline, segments.toMap())
        }
    }
}

/** Python's bisect_right, whose answer on starts that go back is the Hub's: the index past the last start at or before [ms]. */
private fun bisectRight(starts: List<Long>, ms: Long): Int {
    var low = 0
    var high = starts.size
    while (low < high) {
        val middle = (low + high) / 2
        if (ms <= starts[middle]) high = middle else low = middle + 1
    }
    return low
}
