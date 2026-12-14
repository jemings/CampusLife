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

/// Where evidence opens (#16 decision 12).
public enum Jump: Sendable, Hashable {
    case page(blob: String, page: Int)
    case slide(blob: String, slide: Int64)
    case media(blob: String, offsetMs: Int64)
    case document(blob: String)

    public static func of(_ locator: Locator, recording: (String) -> Recording?) -> Jump? {
        nil
    }

    public static func slidePage(slide: Int64, slides: Int64?, pages: Int) -> Int? {
        nil
    }
}
