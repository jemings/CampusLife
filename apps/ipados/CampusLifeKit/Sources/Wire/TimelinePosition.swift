// Places on a recording's timeline (D15, #8 decisions 2 and 14; HARNESS "timeline vector"). A Capture-anchored
// media_time is a position on the recording the Capture's timeline describes, its audio_segment Attachments joined in
// seq order. A mono_ns given to these functions must come from the timeline's boot: the clock restarts with each boot,
// and they cannot tell.

private let nanosecondsPerMillisecond: Int64 = 1_000_000

extension Timeline {
    /// Where each of the recording's `segments` begins on it, in seq order; nil when the timeline does not give one
    /// start for each. The first begins at 0, whether or not a segment_open marks it; each later one at the
    /// media_pos_ms of a segment_open past 0, in the order the events are listed, an open at the start the last one
    /// gave adding none.
    public func segmentStarts(segments: Int64) -> [Int64]? {
        var starts: [Int64] = [0]
        for event in events where event.type == .segmentOpen && event.mediaPosMs > 0 && event.mediaPosMs != starts.last {
            starts.append(event.mediaPosMs)
        }
        return Int64(starts.count) == segments ? starts : nil
    }

    /// The position on the recording at the monotonic time `monoNs`, in whole milliseconds; nil before the first event
    /// or after the last. The events are taken in mono_ns order, events of the same mono_ns as listed. Between two of
    /// them the position runs with the clock from the earlier one's but never past the later one's: it holds through a
    /// pause and keeps running through a call.
    public func position(atMonoNs monoNs: Int64) -> Int64? {
        let ordered = events.enumerated()
            .sorted { ($0.element.monoNs, $0.offset) < ($1.element.monoNs, $1.offset) }
            .map(\.element)
        guard let first = ordered.first, let last = ordered.last, first.monoNs <= monoNs, monoNs <= last.monoNs else {
            return nil
        }
        for (here, after) in zip(ordered, ordered.dropFirst()) where here.monoNs <= monoNs && monoNs <= after.monoNs {
            let ran = (monoNs - here.monoNs) / nanosecondsPerMillisecond
            return here.mediaPosMs + min(ran, after.mediaPosMs - here.mediaPosMs)
        }
        return last.mediaPosMs
    }

    /// The position on the recording of `localMs` into the segment of `seq`; nil when segmentStarts gives it no start.
    public func captureMs(segments: Int64, seq: Int64, localMs: Int64) -> Int64? {
        guard let starts = segmentStarts(segments: segments), 0 <= seq, seq < Int64(starts.count) else { return nil }
        return starts[Int(seq)] + localMs
    }
}
