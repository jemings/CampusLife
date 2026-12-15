import Foundation
import Wire

/// How the Hub's note jobs about a session stand, read only from the processing_summary the Hub computed for its Item
/// (#16 PR8d decision 9, D1): the client keeps this table and no state of its own.
public enum NoteStatus: Sendable, Hashable {
    /// A job is pending, running or waiting to retry: "Hub가 만드는 중", or with a note shown "새 노트를 만드는 중".
    case making
    /// Jobs are blocked, by these outcome codes in name order.
    case blocked([String])
    case failed
    /// Nothing to say: "아직 없음" without a note, nothing with one.
    case none

    /// The status of summary for a session with a note shown or without one. With a note only making is said: the
    /// summary counts the old jobs too, so a blocked one may be of a note already superseded.
    public static func of(_ summary: [String: JSONValue]?, hasNote: Bool) -> NoteStatus { .none }
}

/// A lecture_note as "강의 상세" shows it, by the Hub's display rules (lecture_admin, #16 PR8d decision 3): the text of
/// each block as the model wrote it, never read as Markdown, a question as "Q.", a quiz with its choices and its answer
/// only when the payload gives one among them, a block type this build does not know by its name and text, and the
/// warnings as sentences.
public struct NoteShown: Sendable, Hashable {
    public enum Shape: Sendable, Hashable {
        case heading(String)
        case paragraph(String)
        case question(String)
        /// answer is the index of the right choice, nil when the payload gives none among choices.
        case quiz(question: String, choices: [String], answer: Int?, explanation: String?)
        /// A block_type this build does not show otherwise: its name and its text.
        case other(type: String, text: String)
    }

    public struct Block: Sendable, Hashable, Identifiable {
        public let id: String
        public let shape: Shape
        /// The evidence; none is shown as "근거 없음".
        public let refs: [Locator]
    }

    public let artifactID: String
    public let createdAt: Instant?
    /// A note before the current one ("이전 노트").
    public let previous: Bool
    public let blocks: [Block]
    public let warnings: [String]

    public init(_ body: ArtifactBody, artifactID: String, createdAt: Instant?, previous: Bool) {
        self.artifactID = artifactID
        self.createdAt = createdAt
        self.previous = previous
        blocks = []
        warnings = []
    }
}

/// The words of the lecture screens, in Korean.
public enum NoteWords {
    /// A warning of a note as a sentence of its count; a code this build does not know, or one without a count, by name.
    public static func warning(_ warning: ArtifactBody.Warning) -> String { warning.code }

    public static func blocked(_ code: String) -> String { code }

    public static func missing(_ status: NoteStatus) -> String { "" }

    public static let whereToAct = ""
}

/// The current transcript of one audio segment, as the recording's screen lists it (#16 PR8d decision 7): each block
/// with the spans of the segment it was heard in.
public struct Transcript: Sendable, Hashable {
    public struct Line: Sendable, Hashable, Identifiable {
        public let id: String
        public let text: String
        /// The spans of the segment, [startMs, endMs], each block's media_time refs on it.
        public let spans: [ClosedRange<Int64>]

        /// Where a tap on the line seeks: the start of its first span.
        public var startMs: Int64? { spans.first?.lowerBound }
    }

    public let lines: [Line]

    /// The transcript body of segment: a ref on another Blob or of another kind has no place in it.
    public init(_ body: ArtifactBody, segment: String) {
        lines = []
    }

    /// The line heard at ms into the segment: the first whose span holds it, its end not counted unless the span is an
    /// instant; nil between lines.
    public func line(at ms: Int64) -> String? { nil }
}
