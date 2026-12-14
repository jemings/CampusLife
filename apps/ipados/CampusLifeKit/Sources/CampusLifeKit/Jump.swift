import Foundation
import Wire

/// A recording a Capture holds: its timeline, and the Blobs of its audio segments in seq order.
public struct Recording: Sendable, Hashable {
    public let timeline: Timeline?
    public let segments: [String]

    public init(timeline: Timeline?, segments: [String]) {
        self.timeline = timeline
        self.segments = segments
    }
}

/// Where evidence opens (#16 decision 12). The entry point the evidence cards of PR8 call.
public enum Jump: Sendable, Hashable {
    /// The PDF Blob a pdf_page cites, itself, at page counted from 0 (#76 PR3 decision 3): an original PDF or a
    /// rendition alike, since the page is that Blob's.
    case page(blob: String, page: Int)
    /// A slide of the presentation blob: what that Attachment opens, at the slide's page only when slidePage says the
    /// rendition's pages are its slides.
    case slide(blob: String, slide: Int64)
    /// The audio segment blob at offsetMs into it.
    case media(blob: String, offsetMs: Int64)
    /// The whole of blob: no rule places this kind in what opens.
    case document(blob: String)

    /// Where locator opens; recording gives a Capture's recording. Nil when it names nothing this device can open: a
    /// kind it does not know without a Blob, or a Capture whose recording it does not hold.
    public static func of(_ locator: Locator, recording: (String) -> Recording?) -> Jump? {
        switch locator {
        case .pdfPage(let blob, let page, _):
            return .page(blob: blob, page: page <= 1 ? 0 : Int(clamping: page - 1))
        case .slide(let blob, let slide, _):
            return .slide(blob: blob, slide: slide)
        case .mediaTime(.blob(let blob), let startMs, _):
            return .media(blob: blob, offsetMs: max(0, startMs))
        case .mediaTime(.capture(let capture), let startMs, _):
            guard let recording = recording(capture) else { return nil }
            return recording.place(startMs)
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
    /// The segment ms falls in on the recording, and where in it: by the timeline's segment starts, or the one segment
    /// there is. A recording the timeline cannot place opens at its start.
    func place(_ ms: Int64) -> Jump? {
        guard let first = segments.first else { return nil }
        if segments.count == 1 {
            return .media(blob: first, offsetMs: max(0, ms))
        }
        guard ms >= 0, let starts = timeline?.segmentStarts(segments: Int64(segments.count)),
              let index = starts.lastIndex(where: { $0 <= ms })
        else {
            return .media(blob: first, offsetMs: 0)
        }
        return .media(blob: segments[index], offsetMs: ms - starts[index])
    }
}
