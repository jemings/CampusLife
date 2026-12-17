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

    /// Returns the Capture made, or nil when nothing came. Into a lecture, the day's session of its course is found or
    /// made in the transaction that writes the Capture, after every file is copied.
    public func keep(origin: Origin, text: String?, files: [Shared], into lecture: Lecture? = nil) throws -> String? {
        let words = text.flatMap { $0.allSatisfy(Self.isSpace) ? nil : $0 }
        let url = words.map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.flatMap { Self.isURL($0) ? $0 : nil }
        var incoming = files.map { CaptureOutbox.Incoming(read: $0.read, role: .file, filename: $0.filename, declaredMime: Self.mime($0.mime)) }
        if let words, url == nil {
            let bytes = Data(words.utf8)
            incoming.append(.bytes(bytes, role: .text, declaredMime: Self.textMime))
        }
        if incoming.isEmpty && url == nil { return nil }
        let campus = campus
        return try captures.capture(origin: origin, files: incoming, url: url) {
            guard let lecture else { return CaptureOutbox.Placement() }
            let course = try campus.course(lecture.courseID)
            let session = try campus.sessionFor(courseID: lecture.courseID, day: lecture.day)
            return CaptureOutbox.Placement(links: [CaptureLink(type: .about, to: "item:\(session)")], cloudPolicy: course.cloudPolicy)
        }
    }

    /// The policy of a file of the course whose fields are fields: its default_cloud_policy, else local only (D8).
    public static func cloudPolicy(of fields: [String: JSONValue]?) -> CloudPolicy {
        guard case .string(let named)? = fields?["default_cloud_policy"], let policy = CloudPolicy(rawValue: named) else {
            return .localOnly
        }
        return CloudPolicy.resolve(explicit: nil, courseDefault: policy, globalDefault: .localOnly)
    }

    private static let textMime = "text/plain"

    /// capture/commit_attachment's declared_mime, which has no parameters.
    static func mime(_ declared: String?) -> String? {
        let pattern = #/[a-z0-9][a-z0-9!#$&^_.+-]*/[a-z0-9][a-z0-9!#$&^_.+-]*/#
        guard let lowered = declared?.lowercased(), lowered.wholeMatch(of: pattern) != nil else { return nil }
        return lowered
    }

    /// capture/capture's url: http or https, and no whitespace or control character after it.
    static func isURL(_ text: String) -> Bool {
        let rest: Substring
        if text.hasPrefix("https://") {
            rest = text.dropFirst("https://".count)
        } else if text.hasPrefix("http://") {
            rest = text.dropFirst("http://".count)
        } else {
            return false
        }
        return !rest.isEmpty && !rest.unicodeScalars.contains { isSpace($0) || $0.properties.generalCategory == .control }
    }

    /// Whitespace as ECMAScript's \s, the contract's pattern language, counts it: U+FEFF too.
    private static func isSpace(_ character: Character) -> Bool {
        character.unicodeScalars.allSatisfy(isSpace)
    }

    private static func isSpace(_ scalar: Unicode.Scalar) -> Bool {
        scalar.properties.isWhitespace || scalar.value == 0xFEFF
    }
}
