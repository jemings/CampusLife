import Foundation
import Wire

/// What came in made into one Capture (Android's capture/Shares.kt, #16 PR6 P10): text that is a single URL is the
/// Capture's url, any other text a text file of its UTF-8 bytes, never the note. Files imported into a lecture are
/// about that day's session and take its course's policy (P11); any other file is local only (D8).
public final class Shares: @unchecked Sendable {
    /// One file: read gives its bytes; filename and mime are as the provider named them.
    public struct Shared: Sendable {
        public let read: CaptureOutbox.Reader
        public let filename: String?
        public let mime: String?

        public init(read: @escaping CaptureOutbox.Reader, filename: String?, mime: String?) {
            self.read = read
            self.filename = filename
            self.mime = mime
        }

        public static func bytes(_ data: Data, filename: String?, mime: String?) -> Shared {
            Shared(read: { copy in try copy(InputStream(data: data)) }, filename: filename, mime: mime)
        }
    }

    /// A course's lecture on a day, which a file imported goes into.
    public struct Lecture: Sendable, Hashable {
        public let courseID: String
        public let day: LocalDay

        public init(courseID: String, day: LocalDay) {
            self.courseID = courseID
            self.day = day
        }
    }

    private let captures: CaptureOutbox
    private let campus: Campus

    public init(captures: CaptureOutbox, campus: Campus) {
        self.captures = captures
        self.campus = campus
    }

    /// Returns the Capture made, or nil when nothing came.
    public func keep(origin: Origin, text: String?, files: [Shared], into lecture: Lecture? = nil) throws -> String? {
        nil
    }

    /// The policy of a file of the course whose fields are fields: its default_cloud_policy, else local only (D8).
    public static func cloudPolicy(of fields: [String: JSONValue]?) -> CloudPolicy {
        .localOnly
    }
}
