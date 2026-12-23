import Foundation
import Wire

/// What "버리기" came to once the user had said yes.
public enum Discarded: Sendable, Hashable {
    case dropped
    /// Nothing went: it is not refused any more, or not as the user was asked.
    case changed
    /// It had gone before, as when another window dropped it.
    case gone
}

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
        /// It goes again by itself once its targets are back.
        public let waits: Bool
        public let answeredAtMs: Int64?
        /// The Mutation as it was sent.
        public let body: String

        public var id: Int64 { seq }

        /// Why it is here, as its row says it.
        public var why: String { waits ? Rejection.waiting : refusal.text }

        /// A capture.commit is not dropped here: it goes with its Capture and the originals no other Capture holds,
        /// from its row in "수집" (CaptureOutbox.discardRejected, #16 PR6 P12).
        public var discardable: Bool { op != captureCommit }
    }

    private let db: StoreDatabase

    public init(db: StoreDatabase) {
        self.db = db
    }

    /// The rejected rows, the latest answer first; one never answered, set aside by this device, after every answered one.
    public func shown() throws -> [Entry] {
        try db.outboxRows(in: [.rejected])
            .sorted { ($0.answeredAtMs ?? Int64.min, $0.seq) > ($1.answeredAtMs ?? Int64.min, $1.seq) }
            .map { row in
                Entry(
                    seq: row.seq, mutationID: row.mutationID, op: row.op, entity: row.entity, entityID: row.entityID,
                    refusal: Rejection.of(result: row.result), waits: try db.waitsForTargets(row), answeredAtMs: row.answeredAtMs, body: row.body
                )
            }
    }

    /// Drops the rejected row seq from the Outbox, a conflict.resolve with the restore queued with it. One sent again since,
    /// as its targets came back, stays, and so does a capture.commit.
    public func discard(_ seq: Int64) throws -> Discarded {
        try db.inTransaction {
            guard let row = try db.outbox(seq: seq) else { return .gone }
            guard row.state == TransferState.rejected.column, row.op != captureCommit else { return .changed }
            if row.op == conflictResolve, let restore = try db.restore(queuedWith: row) {
                try db.removeOutbox(seq: restore.seq)
            }
            try db.removeOutbox(seq: seq)
            return .dropped
        }
    }
}

extension StoreDatabase {
    /// Whether the refused row goes again by itself once its targets are back: a capture.commit or a Relation that the Hub
    /// refused with link_target_missing, unless the user deleted its row since (SyncStore.sendAgainWhatFoundItsTargets).
    func waitsForTargets(_ row: OutboxRow) throws -> Bool {
        guard Rejection.of(result: row.result) == .reason(.linkTargetMissing),
              let mutation = try? jsonValue(Mutation.self, from: row.body), !mutation.targets.isEmpty
        else { return false }
        return try lastOutbox(entity: row.entity, entityID: row.entityID)?.op != "delete"
    }
}

let captureCommit = "capture.commit"
private let conflictResolve = "conflict.resolve"
