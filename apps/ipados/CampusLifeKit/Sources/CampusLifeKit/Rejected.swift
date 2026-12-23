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

        /// A capture.commit is not dropped here: it goes with its Capture and the originals no other Capture holds,
        /// from its row in "수집" (CaptureOutbox.discardRejected, #16 PR6 P12).
        public var discardable: Bool { op != captureCommit }
    }

    private let db: StoreDatabase

    public init(db: StoreDatabase) {
        self.db = db
    }

    /// The rejected rows, the latest answer first; one never answered, set aside by this device, after every answered one.
    /// Of refused handwriting made one from another only the last is told of (Handwriting.refused).
    public func shown() throws -> [Entry] {
        let superseded = try db.supersededInk()
        return try db.outboxRows(in: [.rejected]).filter { !superseded.contains($0.seq) }
            .sorted { ($0.answeredAtMs ?? Int64.min, $0.seq) > ($1.answeredAtMs ?? Int64.min, $1.seq) }
            .map { row in
                Entry(
                    seq: row.seq, mutationID: row.mutationID, op: row.op, entity: row.entity, entityID: row.entityID,
                    refusal: Rejection.of(result: row.result), answeredAtMs: row.answeredAtMs, body: row.body
                )
            }
    }

    /// Drops the rejected row seq from the Outbox, a conflict.resolve with the restore queued with it, a layer.save with the
    /// refused ones it was made from; false when it is no
    /// longer rejected, or is a capture.commit.
    @discardableResult
    public func discard(_ seq: Int64) throws -> Bool {
        try db.inTransaction {
            guard let row = try db.outbox(seq: seq), row.state == TransferState.rejected.column, row.op != captureCommit else {
                return false
            }
            if row.op == conflictResolve, let restore = try db.restore(queuedWith: row) {
                try db.removeOutbox(seq: restore.seq)
            }
            if let save = row.savedLayer {
                try db.removeRefusedSave(row, save)
            } else {
                try db.removeOutbox(seq: seq)
            }
            return true
        }
    }
}

private let captureCommit = "capture.commit"
private let conflictResolve = "conflict.resolve"
