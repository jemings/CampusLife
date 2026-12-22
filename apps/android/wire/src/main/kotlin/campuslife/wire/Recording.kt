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
    fun place(ms: Long): Jump.Media? = null

    companion object {
        /** The recording of [capture] in [attachments]: of two segments of one seq the one with the greatest id, as the Hub's. */
        fun of(capture: Capture, attachments: List<Attachment>): Recording = Recording(null, emptyMap())
    }
}
