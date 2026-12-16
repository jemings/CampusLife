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
    public static func of(_ summary: [String: JSONValue]?, hasNote: Bool) -> NoteStatus {
        let summary = summary ?? [:]
        func count(_ state: String) -> Int64 {
            if case .integer(let number)? = summary[state] { return number }
            return 0
        }
        if count("pending") + count("running") + count("retry_wait") > 0 { return .making }
        if hasNote { return .none }
        if count("blocked") > 0 {
            var reasons: [String] = []
            if case .object(let byCode)? = summary["blocked_reasons"] { reasons = byCode.keys.sorted() }
            return .blocked(reasons)
        }
        if count("failed") > 0 { return .failed }
        return .none
    }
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
        blocks = body.blocks.map { Block(id: $0.id, shape: Self.shape($0), refs: $0.refs) }
        warnings = body.warnings.map(NoteWords.warning)
    }

    static func shape(_ block: ArtifactBody.Block) -> Shape {
        let text = block.text ?? ""
        switch block.type {
        case "heading": return .heading(text)
        case "paragraph": return .paragraph(text)
        case "question": return .question(text)
        case "quiz":
            let payload = block.payload ?? [:]
            var choices: [String] = []
            if case .array(let values)? = payload["choices"] {
                choices = values.compactMap { value -> String? in
                    if case .string(let choice) = value { return choice }
                    return nil
                }
            }
            var answer: Int?
            if case .integer(let index)? = payload["answer"], 0 <= index, index < Int64(choices.count) {
                answer = Int(index)
            }
            var explanation: String?
            if case .string(let said)? = payload["explanation"] { explanation = said }
            return .quiz(question: text, choices: choices, answer: answer, explanation: explanation)
        default:
            return .other(type: block.type, text: text)
        }
    }
}

/// The words of the lecture screens, in Korean.
public enum NoteWords {
    /// A warning of a note as a sentence of its count; a code this build does not know, or one without a count, by name.
    public static func warning(_ warning: ArtifactBody.Warning) -> String {
        guard let count = warning.count else { return unknownWarning(warning.code) }
        switch warning.code {
        case "inputs_excluded":
            return "\(count)개 제외: 클라우드 정책상 노트를 만드는 곳에 보낼 수 없는 녹음·사진 \(count)개가 이 노트에 들어가지 않았습니다."
        case "inputs_unprocessed":
            return "Hub가 읽지 못한 입력 \(count)개가 이 노트에 들어가지 않았습니다."
        case "citations_refused":
            return "Hub가 확인하지 못한 인용 \(count)개를 뺐습니다."
        case "blocks_refused":
            return "Hub가 읽지 못한 블록 \(count)개를 뺐습니다."
        default:
            return unknownWarning(warning.code)
        }
    }

    /// Why a note job is blocked; a code this build does not know by name.
    public static func blocked(_ code: String) -> String {
        switch code {
        case "needs_conversion": "녹음을 바꿀 도구가 Hub에 없습니다"
        case "policy_blocked": "비용이 예산을 넘습니다"
        case "budget_blocked": "입력의 클라우드 정책이 보내기를 막습니다"
        case "confirmation_required": "보내기 전에 확인을 기다립니다"
        case "not_set_up": "노트를 만들 곳이 Hub에 설정되지 않았습니다"
        default: code
        }
    }

    /// When a note was made, in the display zone (D11).
    public static func made(_ instant: Instant) -> String {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.timeZone = TimeZone(identifier: displayZone)
        formatter.dateFormat = "yyyy-MM-dd HH:mm"
        return formatter.string(from: Date(timeIntervalSince1970: Double(instant.millisecondsSinceEpoch) / 1000))
    }

    /// What the status says of a session without a note.
    public static func missing(_ status: NoteStatus) -> String {
        switch status {
        case .making: "Hub가 노트를 만드는 중입니다."
        case .blocked(let codes): "Hub가 노트를 만들지 못하고 멈췄습니다: " + (codes.isEmpty ? "이유 모름" : codes.map(blocked).joined(separator: ", "))
        case .failed: "Hub에서 노트를 만들지 못했습니다."
        case .none: "이 강의의 AI 노트가 아직 없습니다."
        }
    }

    /// What to do about a note, said once: the Hub's screen is on the laptop only.
    public static let whereToAct = "다시 만들기나 보내기 승인은 노트북의 Hub 화면에서 합니다."

    private static func unknownWarning(_ code: String) -> String {
        "이 기기가 말로 옮기지 못하는 경고가 있습니다: \(code)"
    }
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
        lines = body.blocks.map { block in
            let spans = block.refs.compactMap { ref -> ClosedRange<Int64>? in
                guard case .mediaTime(.blob(let blob), let start, let end) = ref, blob == segment, start <= end else { return nil }
                return start...end
            }
            return Line(id: block.id, text: block.text ?? "", spans: spans)
        }
    }

    /// The line heard at ms into the segment: the first whose span holds it, its end not counted unless the span is an
    /// instant; nil between lines.
    public func line(at ms: Int64) -> String? {
        lines.first { line in
            line.spans.contains { span in
                span.lowerBound == span.upperBound ? ms == span.lowerBound : (span.lowerBound <= ms && ms < span.upperBound)
            }
        }?.id
    }
}
