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
/// mutation_id. One that went to another Hub keeps it, and may have no time of an answer at either.
struct RefusalID: Sendable, Hashable {
    let mutationID: String
    let answeredAtMs: Int64?
    let hubID: String?
    /// The refused saves that go with it, the latest first, as the list shows only the last of them.
    var behind: [RefusalID] = []
}

/// The rejected list, "확인 필요" on screen (#16 PR8 decision 5): Mutations the Hub refused without a ConflictRecord, or
/// that this device set aside, latest answer first. The user reads why and drops one. Nothing here sends it again, as a
/// fixed write goes from its own screen under a new mutation_id (MULTI-DEVICE §3.3), but refused handwriting: no screen
/// writes the same strokes again (#17).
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
        /// Of a layer.save, the handwriting refused, and the name of the PDF it is on; nil when the feed names it no more.
        public var ink: Handwriting.Refused? = nil
        public var document: String? = nil
        /// Of a recall, the front of its card; nil when the card is not here.
        public var card: String? = nil
        let refusalID: RefusalID?

        public var id: Int64 { seq }

        /// Why it is here, as its row says it.
        public var why: String {
            if let ink { return ink.text }
            if entity == EntityName.recall.rawValue { return refusal.textOfRecall }
            return waits ? Rejection.waiting : refusal.text
        }

        /// A capture.commit is not dropped here: it goes with its Capture and the originals no other Capture holds,
        /// from its row in "수집" (CaptureOutbox.discardRejected, #16 PR6 P12).
        public var discardable: Bool { op != captureCommit }
    }

    private let db: StoreDatabase
    private let ink: Handwriting

    public init(db: StoreDatabase, ink: Handwriting) {
        self.db = db
        self.ink = ink
    }

    /// The rejected rows, the latest answer first; one never answered, set aside by this device, after every answered one.
    /// Of refused handwriting made one from another only the last is told of (Handwriting.refused).
    public func shown() throws -> [Entry] {
        let refused = Dictionary(uniqueKeysWithValues: try ink.refused().map { ($0.seq, $0) })
        let named = try refused.isEmpty ? [] : ["attachment", "artifact"].flatMap { try db.cachedRows(entity: $0) }
        return try db.outboxRows(in: [.rejected]).filter { $0.savedLayer == nil || refused[$0.seq] != nil }
            .sorted { ($0.answeredAtMs ?? Int64.min, $0.seq) > ($1.answeredAtMs ?? Int64.min, $1.seq) }
            .map { row in
                Entry(
                    seq: row.seq, mutationID: row.mutationID, op: row.op, entity: row.entity, entityID: row.entityID,
                    refusal: Rejection.of(result: row.result), waits: try db.waitsForTargets(row), answeredAtMs: row.answeredAtMs,
                    body: row.body, ink: refused[row.seq],
                    document: refused[row.seq].flatMap { MaterialShelf.named($0.page.target, in: named).name },
                    card: try card(of: row),
                    refusalID: try db.refusalID(of: row)
                )
            }
    }

    private func card(of row: OutboxRow) throws -> String? {
        guard case .createRecall(let create)? = try? jsonValue(Mutation.self, from: row.body) else { return nil }
        guard let card = try UserData(db: db).shown(EntityRef(entity: .item, id: create.data.itemID)), case .string(let front)? = card.row["title"]
        else { return nil }
        return front
    }

    /// Drops the row asked about from the Outbox: a conflict.resolve with the restore queued with it, refused handwriting as
    /// its page does (Handwriting.discard). One that is not refused as it was then stays, as one sent again since its targets came
    /// back, and so does a capture.commit.
    public func discard(_ asked: Entry) throws -> Discarded {
        if let refused = asked.ink { return try ink.discard(refused) }
        return try db.inTransaction {
            guard let row = try db.outbox(seq: asked.seq) else { return .gone }
            guard try db.refusalID(of: row) == asked.refusalID, row.op != captureCommit else { return .changed }
            if row.op == conflictResolve, let restore = try db.restore(queuedWith: row) {
                try db.removeOutbox(seq: restore.seq)
            }
            try db.removeOutbox(seq: row.seq)
            return .dropped
        }
    }

    /// "다시 저장" of refused handwriting.
    public func saveAgain(_ asked: Entry) throws -> Handwriting.SavedAgain {
        try ink.saveAgain(asked.seq)
    }

    /// How many pieces of handwriting are here that cannot be read (Handwriting.unreadable).
    public func unreadableInk() throws -> Int {
        try ink.unreadable()
    }
}

extension StoreDatabase {
    /// How row is refused now; nil when it is not.
    func refusalID(of row: OutboxRow) throws -> RefusalID? {
        guard row.isIn([.rejected]) else { return nil }
        let hubID = try meta()?.hubID
        func id(_ row: OutboxRow) -> RefusalID { RefusalID(mutationID: row.mutationID, answeredAtMs: row.answeredAtMs, hubID: hubID) }
        var refusal = id(row)
        refusal.behind = try refusedInk(behind: row).map(id)
        return refusal
    }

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
        try linksMade(in: [.pending, .rejected], to: "capture:\(captureID)").filter { row in
            if row.isIn([.rejected]) { return try waitsForTargets(row) }
            return try lastOutbox(entity: row.entity, entityID: row.entityID)?.op != "delete"
        }
    }

    /// The Relations made here, in states, whose id names target.
    private func linksMade(in states: [TransferState], to target: String) throws -> [OutboxRow] {
        try outboxRows(
            """
            WHERE entity = 'relation' AND op = 'create' AND state IN (\(placeholders(states.count))) AND instr(entity_id, ?) > 0
            ORDER BY seq
            """,
            columns(states) + [.text(target)]
        )
    }

    /// The refused Relations to a Capture that neither this device nor the feed has, as one the user dropped. No Hub gets it
    /// from here.
    func refusedLinksToNoCapture() throws -> [OutboxRow] {
        try linksMade(in: [.rejected], to: "capture:").filter { row in
            guard let mutation = try? jsonValue(Mutation.self, from: row.body) else { return false }
            return try mutation.targets.contains { target in
                guard target.hasPrefix("capture:") else { return false }
                let id = String(target.dropFirst("capture:".count))
                return try capture(id: id) == nil && cached(entity: EntityName.capture.rawValue, id: id) == nil
            }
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
