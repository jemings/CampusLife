import Foundation
import Wire

/// Why a Mutation was set aside, as the rejected list and a refused resolution say it. The result is read as the JSON
/// it is, so a reason a later Hub adds shows as the Hub wrote it.
public enum Rejection: Sendable, Hashable {
    case reason(RejectReason)
    /// A reason this build does not know, as the Hub wrote it.
    case other(String)
    /// A capture.commit whose Blobs the Hub kept asking for (retry): a copy was gone, or it asked too often in a row.
    case blobs
    /// No answer of the Hub's: it refused every batch the Mutation was in, or a Blob it needs is lost from this device.
    case unanswered
    /// Handwriting that was not stored yet as the user moved to another Hub: none was asked.
    case ofHubLeft

    /// The refusal a mutation/result tells, a duplicate's by its original; unanswered without one.
    static func of(result: String?) -> Rejection {
        guard let decided = decidedResult(result), case .string(let outcome)? = decided["result"] else { return .unanswered }
        switch outcome {
        case MutationOutcome.rejected.rawValue where decided[hubLeft] == .bool(true):
            return .ofHubLeft
        case MutationOutcome.retry.rawValue:
            return .blobs
        case MutationOutcome.rejected.rawValue:
            guard case .string(let reason)? = decided["reason"] else { return .other("") }
            return RejectReason(rawValue: reason).map(Rejection.reason) ?? .other(reason)
        default:
            return .other(outcome)
        }
    }

    /// The member the device adds to the result it keeps itself of what it sets aside at a move.
    private static let hubLeft = "hub_left"

    /// The result that of(result:) reads as ofHubLeft.
    static func keptAtMove(mutationID: String) throws -> String {
        try jsonText(JSONValue.object([
            "mutation_id": .string(mutationID), "result": .string(MutationOutcome.rejected.rawValue), hubLeft: .bool(true),
        ]))
    }

    public var text: String {
        switch self {
        case .reason(.owner): "Hub만 쓰는 값이라 이 기기가 바꿀 수 없습니다."
        case .reason(.schema): "Hub의 형식 검사를 통과하지 못했습니다."
        case .reason(.deleted): "대상이 지워졌거나 휴지통에 있습니다."
        case .reason(.idReuse): "같은 ID로 다른 내용을 보냈습니다."
        case .reason(.notCanonical): "글자 정규화(NFC) 또는 줄바꿈(LF)이 Hub 규칙과 맞지 않습니다."
        case .reason(.linkTargetMissing): "이어 줄 대상이 Hub에 없습니다."
        case .reason(.unsupportedEntity): "Hub가 이 종류의 변경을 받지 않습니다."
        case .other(let reason): "Hub가 받지 않았습니다: \(reason)"
        case .blobs: "Hub가 이 기록의 파일을 받지 못했습니다."
        case .ofHubLeft: "Hub를 옮기기 전에 저장되지 않아 어느 Hub에도 보내지 않았습니다."
        case .unanswered: "Hub가 이 변경이 든 묶음을 받지 않았거나, 올릴 파일이 이 기기에서 사라졌습니다."
        }
    }

    /// text, as a refused recall says it: a client's is refused as schema only for its time (D41), and its target is the card.
    public var textOfRecall: String {
        switch self {
        case .reason(.schema): "이 iPad의 시계가 Hub보다 하루 넘게 빨랐습니다. 날짜와 시간을 맞추고 다시 복습하세요."
        case .reason(.linkTargetMissing): "그 카드가 Hub에서 지워졌습니다."
        default: text
        }
    }
}

extension Rejection {
    /// What a refused row says in place of text while it goes again by itself (#253 decision 5).
    public static let waiting = "이어 줄 대상이 아직 Hub에 없습니다. 돌아오면 저절로 다시 보냅니다."
    /// What the question whether to drop such a row says of it: once dropped, nothing goes again.
    public static let unlessDropped = "버리지 않으면, 이어 줄 대상이 Hub에 돌아올 때 저절로 다시 보냅니다."
}

/// The members of the result that decided a Mutation: a duplicate's original, else the result itself; nil when there
/// is none or it is not a JSON object.
func decidedResult(_ result: String?) -> [String: JSONValue]? {
    guard let result, case .object(let members)? = try? jsonValue(JSONValue.self, from: result) else { return nil }
    if members["result"] == .string(MutationOutcome.duplicate.rawValue), case .object(let original)? = members["original"] {
        return original
    }
    return members
}
