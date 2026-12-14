import Foundation
import Wire

/// The rejected list, "확인 필요" on screen (#16 PR8 decision 5): Mutations the Hub refused without a ConflictRecord, or
/// that this device set aside, latest answer first. The user reads why and drops one; nothing here sends it again, as a
/// fixed write goes from its own screen under a new mutation_id (MULTI-DEVICE §3.3).
public final class Rejected: @unchecked Sendable {
    public struct Entry: Sendable, Hashable, Identifiable {
        public let seq: Int64
        public let mutationID: String
        public let op: String
        /// The row the Mutation writes, as the Outbox names it: capture, suggestion, conflict_record or the entity itself.
        public let entity: String
        public let entityID: String
        public let refusal: Rejection
        public let answeredAtMs: Int64?
        /// The Mutation as it was sent.
        public let body: String

        public var id: Int64 { seq }

        /// A capture.commit is not dropped here: it goes with its originals, which the Capture list cleans up (PR6).
        public var discardable: Bool { op != captureCommit }
    }

    public init(db: StoreDatabase) {}

    public func shown() throws -> [Entry] {
        throw StoreError.refused("not built")
    }

    @discardableResult
    public func discard(_ seq: Int64) throws -> Bool {
        throw StoreError.refused("not built")
    }
}

private let captureCommit = "capture.commit"
