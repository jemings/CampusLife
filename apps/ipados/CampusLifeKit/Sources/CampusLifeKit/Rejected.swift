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

/// The one refusal that the user is asked about, of a Capture as of any other row. A row sent again has another
/// mutation_id; one that went to another Hub keeps it, and is answered at another time.
struct RefusalID: Sendable, Hashable {
    let mutationID: String
    let answeredAtMs: Int64?
}

extension OutboxRow {
    /// How it is refused now; nil when it is not.
    var refusalID: RefusalID? {
        state == TransferState.rejected.column ? RefusalID(mutationID: mutationID, answeredAtMs: answeredAtMs) : nil
    }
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
    private let files: BlobFiles
    }

    private let db: StoreDatabase
        self.files = files

    public init(db: StoreDatabase, files: BlobFiles) {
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
                    refusal: Rejection.of(result: row.result), waits: try db.waitsForTargets(row), answeredAtMs: row.answeredAtMs, body: row.body
                )
            }
    }

    /// Drops the row asked about from the Outbox, a conflict.resolve with the restore queued with it, a layer.save with the
    /// refused ones it was made from. One sent again since, as its targets came back, stays, refused anew or not, and so does a capture.commit.
    public func discard(_ asked: Entry) throws -> Discarded {
        try db.inTransaction {
            guard let row = try db.outbox(seq: asked.seq) else { return .gone }
            guard row.refusalID == RefusalID(mutationID: asked.mutationID, answeredAtMs: asked.answeredAtMs), row.op != captureCommit
            else { return .changed }
            if row.op == conflictResolve, let restore = try db.restore(queuedWith: row) {
                try db.removeOutbox(seq: restore.seq)
            }
            if let save = row.savedLayer {
                try db.removeRefusedSave(row, save)
            } else {

    /// How many pieces of handwriting wait here that cannot be read whole, as on a damaged disk. They cannot be shown, sent or
    /// dropped, and nothing deletes them: the user is told that they are there.
    public func unreadableInk() throws -> Int {
        try files.written.unreadable()
    }
                try db.removeOutbox(seq: row.seq)
            }
            return .dropped
        }
    }
}

extension StoreDatabase {
    /// Whether the refused row goes again by itself once its targets are back: a capture.commit or a Relation that the Hub
    /// refused with link_target_missing, unless the user deleted its row since (SyncStore.sendAgainWhatFoundItsTargets) or
    /// dropped the Capture it names.
    func waitsForTargets(_ row: OutboxRow) throws -> Bool {
        guard Rejection.of(result: row.result) == .reason(.linkTargetMissing), !row.lostItsTarget,
              let mutation = try? jsonValue(Mutation.self, from: row.body), !mutation.targets.isEmpty
        else { return false }
        return try lastOutbox(entity: row.entity, entityID: row.entityID)?.op != "delete"
    }

    /// The Relations here to the Capture captureID that the Hub does not have and that would still go to it.
    func linksToGo(to captureID: String) throws -> [OutboxRow] {
        try outboxRows(in: [.pending, .rejected]).filter { row in
            guard row.op == "create", row.entity == EntityName.relation.rawValue, row.entityID.contains("capture:\(captureID)")
            else { return false }
            if row.refusalID != nil { return try waitsForTargets(row) }
            return try lastOutbox(entity: row.entity, entityID: row.entityID)?.op != "delete"
        }
    }

    /// Sets a Relation aside whose Capture was dropped here before any Hub had it: it stays for the user, refused as the Hub
    /// refuses it, and does not say that it goes again.
    func loseTarget(_ link: OutboxRow) throws {
        let result: [String: JSONValue] = [
            "mutation_id": .string(link.mutationID), "result": .string(MutationOutcome.rejected.rawValue),
            "reason": .string(RejectReason.linkTargetMissing.rawValue), targetDropped: .bool(true),
        ]
        try end(seq: link.seq, to: TransferState.of(link.state).after(.unsendable), result: try jsonText(JSONValue.object(result)))
    }
}

/// The member the device adds to the refusal it keeps of a Relation to a Capture that the user dropped.
private let targetDropped = "target_dropped"

extension OutboxRow {
    fileprivate var lostItsTarget: Bool { decidedResult(result)?[targetDropped] == .bool(true) }
}

let captureCommit = "capture.commit"
private let conflictResolve = "conflict.resolve"
