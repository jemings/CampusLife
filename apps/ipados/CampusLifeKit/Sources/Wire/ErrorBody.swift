/// common/error: the body of every error response. details is defined per code (incomplete: missing_chunks,
/// epoch_changed: epoch).
public struct ErrorBody: Sendable, Hashable, Codable {
    public var code: ErrorCode
    public var message: String
    public var details: [String: JSONValue]?
}
