import Foundation
import Wire

/// A recording a Capture holds: its timeline, and the Blobs of the audio segments the cache holds, by seq.
public struct Recording: Sendable, Hashable {
    public let timeline: Timeline?
    public let segments: [Int64: String]

    public init(timeline: Timeline?, segments: [Int64: String]) {
        self.timeline = timeline
        self.segments = segments
    }
}

/// Where evidence opens (#16 decision 12). The entry point the evidence cards of PR8 call.
public enum Jump: Sendable, Hashable {
    /// The PDF Blob a pdf_page or an annotation cites, itself, at page counted from 0 (#76 PR3 decision 3): an original PDF or a
    /// rendition alike, since the page is that Blob's.
    case page(blob: String, page: Int)
    /// A slide of the presentation blob: what that Attachment opens, at the slide's page only when slidePage says the
    /// rendition's pages are its slides.
    case slide(blob: String, slide: Int64)
    /// The audio segment blob at offsetMs into it.
    case media(blob: String, offsetMs: Int64)
    /// A photo, whole: an image_region's box is not drawn (#16 PR8d decision 5).
    case picture(blob: String)
    /// The whole of blob: no rule places this kind in what opens.
    case document(blob: String)

    /// The Blob that opens.
    public var blob: String {
        switch self {
        case .page(let blob, _), .slide(let blob, _), .media(let blob, _), .picture(let blob), .document(let blob): blob
        }
    }

    /// Where locator opens; recording gives a Capture's recording. Nil when it names nothing this device can open: a
    /// kind it does not know without a Blob, or a Capture whose recording it does not hold.
    public static func of(_ locator: Locator, recording: (String) -> Recording?) -> Jump? {
        switch locator {
        case .pdfPage(let blob, let page, _), .annotation(let blob, let page, _, _, _):
            return .page(blob: blob, page: page <= 1 ? 0 : Int(clamping: page - 1))
        case .slide(let blob, let slide, _):
            return .slide(blob: blob, slide: slide)
        case .mediaTime(.blob(let blob), let startMs, _):
            return .media(blob: blob, offsetMs: max(0, startMs))
        case .mediaTime(.capture(let capture), let startMs, _):
            guard let recording = recording(capture) else { return nil }
            return recording.place(startMs)
        case .imageRegion(let blob, _):
            return .picture(blob: blob)
        default:
            return locator.blob.map { .document(blob: $0) }
        }
    }

    /// The page, from 0, of slide in a rendition of pages pages, when the deck has slides slides and the rendition as
    /// many pages: the Hub exports hidden slides too, so then slide N is page N (#16 decision 12). Nil otherwise, and the
    /// rendition opens at its start.
    public static func slidePage(slide: Int64, slides: Int64?, pages: Int) -> Int? {
        guard let slides, slides == Int64(pages), 1 <= slide, slide <= slides else { return nil }
        return Int(slide - 1)
    }
}

extension Recording {
    /// The segment ms falls in on the recording, and where in it, as the Hub's evidence._on_segment places it (#8
    /// decision 22, #16 PR8d decision 4): the recording has max(seq) + 1 segments of those held, the timeline gives their
    /// starts, and ms is in the last that starts at or before it, so a start is in the segment it starts. Nil, "녹음에서
    /// 이 자리를 찾지 못함", without a timeline, without a segment held, when the timeline gives no start for each, before
    /// the recording, or when the segment it falls in is not held (purged).
    public func place(_ ms: Int64) -> Jump? {
        guard let timeline, let last = segments.keys.max(), ms >= 0,
              let starts = timeline.segmentStarts(segments: last + 1)
        else { return nil }
        let seq = Self.bisectRight(starts, ms) - 1
        guard seq >= 0, let blob = segments[Int64(seq)] else { return nil }
        return .media(blob: blob, offsetMs: ms - starts[seq])
    }

    /// Python's bisect_right: the index past the last start at or before ms.
    private static func bisectRight(_ starts: [Int64], _ ms: Int64) -> Int {
        var low = 0
        var high = starts.count
        while low < high {
            let middle = (low + high) / 2
            if ms < starts[middle] { high = middle } else { low = middle + 1 }
        }
        return low
    }
}
