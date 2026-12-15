import Foundation
import Wire

/// The open ConflictRecords and their resolution (#16 PR8 decision 2), as the Hub's /conflicts page shows and resolves
/// them (conflicts_admin.py). A screen picks a choice per unit; the mutation_ids, each from and from_hash, whether a
/// restore goes first and the check before it are all made here. wrote runs after each resolve that queued something.
public final class Conflicts: @unchecked Sendable {
    /// Keys an Item holds only together (user_data.py BOUND_KEYS): a record shows and takes each group whole.
    public static let boundKeys: [Set<String>] = [["all_day", "starts_at", "due_at", "ends_at"]]

    /// Keys shown and taken together.
    public struct Unit: Sendable, Hashable {
        public let keys: [String]

        public init(_ keys: [String]) {
            self.keys = keys
        }
    }

    /// What a resolve takes for a unit: the Hub's values, the ones the record keeps, or a text written anew.
    public enum Choice: Sendable, Hashable {
        case hub
        case submitted
        /// One x-text column only; the text goes out with LF line ends in NFC (E7).
        case written(String)
    }

    /// Where a record stands, read from its last conflict.resolve in the Outbox.
    public enum State: Sendable, Hashable {
        case open
        /// A resolve is queued, or sent and its answer not yet read back by a pull.
        case sending
        /// The Hub refused the last resolve; restored says the restore sent with it was written all the same, so the
        /// Item left the trash without the values.
        case refused(Rejection, restored: Bool)
    }

    public enum Target: Sendable, Hashable {
        /// The entity the record was sent to, its name as a screen shows it, and whether it is in the trash.
        case shown(name: String?, inTrash: Bool)
        /// Gone: the values have nothing to go to, so resolving only closes the record.
        case gone
    }

    public struct UnitView: Sendable, Hashable {
        public let unit: Unit
        /// Each key as the Hub holds it, with this device's unfinished writes laid over; null when absent.
        public let hub: [String: JSONValue]
        /// Each key as the record keeps it: the to its Mutation submitted.
        public let submitted: [String: JSONValue]
        /// Whether the unit may be written anew: it is one x-text column.
        public let writable: Bool
    }

    public struct Record: Sendable, Hashable, Identifiable {
        public let id: String
        public let entity: MutableEntity
        public let entityID: String
        public let target: Target
        public let units: [UnitView]
        public let state: State

        /// Every Hub value shown, key by key: what a resolve of this record takes as seen.
        public var seen: [String: JSONValue] {
            units.reduce(into: [:]) { seen, unit in seen.merge(unit.hub) { _, shown in shown } }
        }
    }

    public enum Resolved: Sendable, Hashable {
        case queued
        /// The values taken would leave the Item in the trash breaking these rules; nothing was queued.
        case wouldBreak([ItemRule])
        /// The record is not open, or a resolve of it is on its way; nothing was queued.
        case notOpen
        /// Values were taken for a target that is gone; nothing was queued, and the record can only be closed.
        case gone
    }

    private let db: StoreDatabase
    private let data: UserData
    private let wrote: () -> Void

    public init(db: StoreDatabase, wrote: @escaping () -> Void = {}) {
        self.db = db
        data = UserData(db: db)
        self.wrote = wrote
    }

    /// keys as the Hub writes or holds them back (user_data.py units): each BOUND_KEYS group among them, then every
    /// other key alone, in the order given.
    public static func units(_ keys: [String]) -> [Unit] {
        let grouped = boundKeys.map { group in Unit(keys.filter(group.contains)) }.filter { !$0.keys.isEmpty }
        let alone = keys.filter { key in !boundKeys.contains { $0.contains(key) } }.map { Unit([$0]) }
        return grouped + alone
    }

    /// The open records, the one the Hub changed last first. A record in the trash is shown; a record this build cannot
    /// read is left out.
    public func shown() throws -> [Record] {
        try db.inTransaction {
            let rows = try db.cachedRows(entity: EntityName.conflictRecord.rawValue)
            let open = rows.compactMap { row in OpenRecord(row).map { (rev: row.rev, record: $0) } }
            return try open.sorted { ($0.rev, $0.record.id) > ($1.rev, $1.record.id) }.map { try record($0.record) }
        }
    }

    /// Queues the resolve of record id that choices make, a unit not chosen keeping the Hub's values. seen holds the
    /// Hub values the user saw, which each value taken carries as its from, x-text as its from_hash (D18). With every
    /// value kept the resolve has no set. Taking a value for an Item in the trash restores it first, in the same
    /// transaction, once the Item with the values taken keeps ItemRules. A target that is gone takes no value: the
    /// record only closes, and a value taken for it queues nothing.
    public func resolve(_ id: String, choices: [Unit: Choice], seen: [String: JSONValue]) throws -> Resolved {
        let resolved = try db.inTransaction { () throws -> Resolved in
            guard let row = try db.cached(entity: EntityName.conflictRecord.rawValue, id: id), let open = OpenRecord(row) else {
                return .notOpen
            }
            switch try state(of: id) {
            case .open, .refused: break
            case .sending: return .notOpen
            }
            let ref = EntityRef(entity: open.entity, id: open.entityID)
            let set = try taken(open, choices: choices, seen: seen)
            guard let target = try data.shown(ref) else {
                if !set.isEmpty { return .gone }
                try enqueue(open, set: [:])
                return .queued
            }
            if target.deleted, !set.isEmpty {
                if open.entity == .item {
                    let broken = ItemRules.violations(UserData.overlaid(target.row, set))
                    if !broken.isEmpty { return .wouldBreak(broken) }
                }
                try db.enqueue(.restore(Restore(mutationID: newID(), entity: open.entity, id: open.entityID)), state: .pending)
            }
            try enqueue(open, set: set)
            return .queued
        }
        if resolved == .queued { wrote() }
        return resolved
    }

    /// How a value shows beside the others: an instant in the display zone (D11), a local date as its day, text as it
    /// is, any other value as its JSON; nothing as "(없음)".
    public static func shownValue(_ value: JSONValue) -> String {
        switch value {
        case .null:
            return "(없음)"
        case .string(let text):
            guard let instant = try? Instant(parsing: text) else { return text }
            return displayed(instant)
        case .object(let members):
            if case .string(let date)? = members["date"], case .string? = members["tz"], members.count == 2 { return date }
            return (try? jsonText(value)) ?? "\(value)"
        case .array(let values):
            return values.map(shownValue).joined(separator: ", ")
        default:
            return (try? jsonText(value)) ?? "\(value)"
        }
    }

    private static func displayed(_ instant: Instant) -> String {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.timeZone = TimeZone(identifier: displayZone)
        formatter.dateFormat = "yyyy-MM-dd HH:mm"
        return formatter.string(from: Date(timeIntervalSince1970: Double(instant.millisecondsSinceEpoch) / 1000))
    }

    private func record(_ open: OpenRecord) throws -> Record {
        let shown = try data.shown(EntityRef(entity: open.entity, id: open.entityID))
        let target = shown.map { Target.shown(name: name(of: $0.row, open.entity), inTrash: $0.deleted) } ?? Target.gone
        let texts = textColumns[open.entity] ?? []
        let units = Self.units(open.set.keys.sorted()).map { unit in
            UnitView(
                unit: unit,
                hub: Dictionary(uniqueKeysWithValues: unit.keys.map { key in
                    (key, shown.map { UserData.value(at: key, in: $0.row) } ?? JSONValue.null)
                }),
                submitted: Dictionary(uniqueKeysWithValues: unit.keys.map { key in (key, open.set[key] ?? .null) }),
                writable: unit.keys.count == 1 && texts.contains(unit.keys[0])
            )
        }
        return Record(id: open.id, entity: open.entity, entityID: open.entityID, target: target, units: units, state: try state(of: open.id))
    }

    /// The record's state by its last conflict.resolve: open without one; sending while it waits to go or for the pull
    /// after its answer, a conflict's too, as the Hub resolved the record then; refused when rejected.
    private func state(of recordID: String) throws -> State {
        guard let last = try db.lastOutbox(entity: EntityName.conflictRecord.rawValue, entityID: recordID) else { return .open }
        let state = try TransferState.of(last.state)
        if overlaidStates.contains(state) { return .sending }
        if state == .rejected { return .refused(Rejection.of(result: last.result), restored: try restored(last)) }
        if decidedResult(last.result)?["result"] == .string(MutationOutcome.conflict.rawValue) { return .sending }
        return .open
    }

    /// Whether the restore queued with resolve was applied.
    private func restored(_ resolve: OutboxRow) throws -> Bool {
        guard let restore = try db.restore(queuedWith: resolve) else { return false }
        return decidedResult(restore.result)?["result"] == .string(MutationOutcome.applied.rawValue)
    }

    /// The set choices take: each key of a unit taken, with what the user saw as its from.
    private func taken(_ open: OpenRecord, choices: [Unit: Choice], seen: [String: JSONValue]) throws -> [String: SetEntry] {
        let texts = textColumns[open.entity] ?? []
        var set: [String: SetEntry] = [:]
        for unit in Self.units(open.set.keys.sorted()) {
            var to: [String: JSONValue] = [:]
            switch choices[unit] ?? .hub {
            case .hub:
                continue
            case .submitted:
                for key in unit.keys { to[key] = try (open.set[key] ?? .null).canonical() }
            case .written(let text):
                guard unit.keys.count == 1, texts.contains(unit.keys[0]) else {
                    throw StoreError.refused("\(unit.keys.joined(separator: ", ")) cannot be written anew")
                }
                to[unit.keys[0]] = .string(nfc(text.replacingOccurrences(of: "\r\n", with: "\n").replacingOccurrences(of: "\r", with: "\n")))
            }
            for key in unit.keys {
                guard let saw = seen[key] else { throw StoreError.refused("no value seen for \(key)") }
                let from = try saw.canonical()
                let check: SetEntry.Seen
                if texts.contains(key) {
                    if case .string(let text) = from { check = .textHash(textHash(text)) } else { check = .textHash(nil) }
                } else {
                    check = .value(from)
                }
                set[key] = SetEntry(seen: check, to: to[key] ?? .null)
            }
        }
        return set
    }

    private func enqueue(_ open: OpenRecord, set: [String: SetEntry]) throws {
        let resolve = ResolveConflict(mutationID: newID(), conflictRecordID: open.id, entity: open.entity, set: set.isEmpty ? nil : set)
        try db.enqueue(.resolveConflict(resolve), state: .pending)
    }

    private func name(of row: [String: JSONValue], _ entity: MutableEntity) -> String? {
        let key: String
        switch entity {
        case .item: key = "title"
        case .tag: key = "name"
        case .attachment: key = "original_filename"
        case .relation: return nil
        }
        if case .string(let name)? = row[key] { return name }
        return nil
    }
}

/// An open ConflictRecord as the cache holds it (conflict_record.json): set present, entity_ref naming an entity a
/// resolve can name. nil for any other row, a resolved one among them.
extension StoreDatabase {
    /// The restore of its target that conflict.resolve row resolve was queued with. The Outbox keeps no mark of the rows
    /// one transaction queued, so that restore is the target's last one before resolve with no conflict.resolve and no
    /// other row of the target between them: resolve queues it right before itself, and an epoch change that sends the
    /// restore again in place while it queues the unsent resolve anew puts only rows queued before both between them.
    /// Dropping a refused resolve drops this restore with it. A restore forgotten 60 days after its answer, or a record
    /// no longer cached, is taken as none.
    func restore(queuedWith resolve: OutboxRow) throws -> OutboxRow? {
        guard let row = try cached(entity: EntityName.conflictRecord.rawValue, id: resolve.entityID),
              case .object(let members)? = try? jsonValue(JSONValue.self, from: row.data),
              case .string(let target)? = members["entity_ref"], let colon = target.firstIndex(of: ":")
        else { return nil }
        let entity = String(target[..<colon])
        let entityID = String(target[target.index(after: colon)...])
        guard let restore = try lastOutbox(op: "restore", entity: entity, entityID: entityID, before: resolve.seq),
              try !outboxBetween(restore.seq, resolve.seq, op: "conflict.resolve", orEntity: entity, entityID: entityID)
        else { return nil }
        return restore
    }
}

private struct OpenRecord {
    let id: String
    let entity: MutableEntity
    let entityID: String
    /// Each key's submitted to.
    let set: [String: JSONValue]

    init?(_ row: CachedRow) {
        guard case .object(let members)? = try? jsonValue(JSONValue.self, from: row.data),
              case .string(let id)? = members["id"],
              case .string(let target)? = members["entity_ref"], let colon = target.firstIndex(of: ":"),
              let entity = MutableEntity(rawValue: String(target[..<colon])),
              case .object(let changes)? = members["set"], !changes.isEmpty
        else { return nil }
        var set: [String: JSONValue] = [:]
        for (key, change) in changes {
            guard case .object(let entry) = change, let to = entry["to"] else { return nil }
            set[key] = to
        }
        self.id = id
        self.entity = entity
        entityID = String(target[target.index(after: colon)...])
        self.set = set
    }
}
