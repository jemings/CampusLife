import Wire

/// One row a patch or delete names.
public struct EntityRef: Sendable, Hashable {
    public var entity: MutableEntity
    public var id: String

    public init(entity: MutableEntity, id: String) {
        self.entity = entity
        self.id = id
    }
}

/// The write seam for user data: ids, mutation_ids and every set entry's from are made in here (Android's
/// data/UserData.kt). What it shows is the Hub's last state with this device's unfinished Mutations laid over it, a
/// queued conflict.resolve's values too (#16 PR8 decision 4). wrote runs after each call that queued a Mutation.
public final class UserData: @unchecked Sendable {
    /// An Item as shown; pending while a Mutation of it has not been answered.
    public struct ItemView: Sendable, Hashable {
        public let id: String
        public let kind: ItemKind
        public let row: [String: JSONValue]
        public let pending: Bool

        public var title: String? {
            if case .string(let title)? = row["title"] { return title }
            return nil
        }

        public var fields: [String: JSONValue] {
            if case .object(let fields)? = row["fields"] { return fields }
            return [:]
        }
    }

    private let db: StoreDatabase
    private let wrote: () -> Void

    public init(db: StoreDatabase, wrote: @escaping () -> Void = {}) {
        self.db = db
        self.wrote = wrote
    }

    /// Creates an Item and returns its id.
    public func create(_ data: ItemData) throws -> String {
        try create(data, id: newID(), mutationID: newID())
    }

    /// Makes the Item id by the Mutation mutationID; once that Mutation is queued, making it again queues nothing.
    func create(_ data: ItemData, id: String, mutationID: String) throws -> String {
        let queued = try db.inTransaction { try queueCreate(data, id: id, mutationID: mutationID) }
        if queued { wrote() }
        return id
    }

    /// Creates the Items of list in one transaction, all or none, and tells of it once: a repeat's are queued together, and
    /// the alarms planned once (#117 decision 7). Each has its id from seed and its place, so made again however much later it
    /// is the same Item. Where seed made some already, the same list queues nothing and another is refused whole: the Hub
    /// would refuse the Items it has one by one (id_reuse), and make the others. The Mutation's id is from what it says as
    /// well, which tells one list from another here, and the Hub answers one that it knows without a look at the rest.
    func createAll(_ list: [ItemData], from seed: String) throws {
        let queued = try db.inTransaction {
            if let isSame = try hasMade(list, from: seed) {
                guard isSame else { throw ItemCreate.Refusal.made }
                return false
            }
            for (index, data) in list.enumerated() {
                _ = try queueCreate(data, id: Self.itemID(seed, index), mutationID: try Self.mutationID(seed, index, data))
            }
            return !list.isEmpty
        }
        if queued { wrote() }
    }

    /// Whether seed made its Items, in the Outbox whatever the Hub answered, or here, from list; false too once the Outbox
    /// forgot from what, and nil while it made none. Any of them may be gone, as one deleted for good.
    func hasMade(_ list: [ItemData], from seed: String) throws -> Bool? {
        try db.inTransaction {
            let item = EntityName.item.rawValue
            let last = try (0..<ItemCreate.repeatLimit).last { index in
                let id = Self.itemID(seed, index)
                return try db.lastOutbox(entity: item, entityID: id) != nil || db.cached(entity: item, id: id) != nil
            }
            guard let last else { return nil }
            return try last < list.count && list.enumerated().allSatisfy { index, data in
                try db.outbox(mutationID: Self.mutationID(seed, index, data)) != nil
            }
        }
    }

    private static func mutationID(_ seed: String, _ index: Int, _ data: ItemData) throws -> String {
        derivedID(seed, "mutation/\(textHash(try jsonText(data)))", index)
    }

    private static func itemID(_ seed: String, _ index: Int) -> String { derivedID(seed, "item", index) }

    /// The id of an Item shown that is same as the one data describes, or of one created from data when none is, in
    /// one transaction: two calls at once find one Item (D10's LectureSession find-or-create).
    public func findOrCreate(_ data: ItemData, same: (ItemView) -> Bool) throws -> String {
        var created = false
        let id = try db.inTransaction { () throws -> String in
            if let found = try items().first(where: same) { return found.id }
            let id = newID()
            created = try queueCreate(data, id: id, mutationID: newID())
            return id
        }
        if created { wrote() }
        return id
    }

    /// Holding the transaction; false when the Mutation mutationID is queued already.
    private func queueCreate(_ data: ItemData, id: String, mutationID: String) throws -> Bool {
        guard !data.title.isEmpty else { throw StoreError.refused("an Item has a title") }
        var canonical = data
        canonical.title = nfc(data.title)
        canonical.body = data.body.map(nfc)
        canonical.fields = try data.fields.mapValues { try $0.canonical() }
        if try db.outbox(mutationID: mutationID) != nil { return false }
        try db.enqueue(.createItem(CreateItem(mutationID: mutationID, id: id, data: canonical)), state: .pending)
        return true
    }

    /// Sets each key (a column or fields.<key>) to its value; null removes it. A key in seen goes out with the value
    /// the user saw there, null for absent, as its from (D18), so a value another device wrote since is a conflict at
    /// the Hub, also when it is the value set; any other key goes out over what is shown now, and is left out when that is
    /// its value already. Gives the id of the Mutation queued, nil when nothing was left to queue. Throws StoreError.gone
    /// when ref is not shown.
    @discardableResult
    public func patch(_ ref: EntityRef, _ changes: [String: JSONValue], seen: [String: JSONValue] = [:]) throws -> String? {
        for key in changes.keys where key.wholeMatch(of: #/[a-z][a-z_]*|fields\.[a-z][a-z_]*/#) == nil || key == fieldsKey {
            throw StoreError.refused("\(key) is not a set key")
        }
        guard Set(changes.keys).isSuperset(of: seen.keys) else {
            throw StoreError.refused("a seen value for a key not set")
        }
        let queued = try db.inTransaction { () throws -> String? in
            let shown = try requireShown(ref).row
            let hashed = textColumns[ref.entity] ?? []
            var set: [String: SetEntry] = [:]
            for (key, change) in changes {
                let to = try change.canonical()
                let from = try seen[key]?.canonical() ?? Self.value(at: key, in: shown)
                if seen[key] == nil, from == to { continue }
                let check: SetEntry.Seen
                if hashed.contains(key) {
                    if case .string(let text) = from { check = .textHash(textHash(text)) } else { check = .textHash(nil) }
                } else {
                    check = .value(from)
                }
                set[key] = SetEntry(seen: check, to: to)
            }
            if set.isEmpty { return nil }
            let mutationID = newID()
            try db.enqueue(.patch(Patch(mutationID: mutationID, entity: ref.entity, id: ref.id, set: set)), state: .pending)
            return mutationID
        }
        if queued != nil { wrote() }
        return queued
    }

    /// What the Hub made of a Mutation.
    enum Answer {
        /// None yet, or none any more: it goes out again, as after an epoch change.
        case waits
        /// The Hub never had its values: it refused the Mutation, or any batch with it, which leaves no answer.
        case refused
        /// It took the keys applied, and kept another device's value of the others.
        case decided(FirstResult)
    }

    /// The answers to those of mutations the Outbox still holds, by id.
    func answers(to mutations: Set<String>) throws -> [String: Answer] {
        var answers: [String: Answer] = [:]
        for id in mutations {
            guard let row = try db.outbox(mutationID: id) else { continue }
            guard row.state != TransferState.rejected.column else {
                answers[id] = .refused
                continue
            }
            let result = try row.result.map { try jsonValue(MutationResult.self, from: $0).decided() }
            answers[id] = result.map { $0.result == .rejected ? .refused : .decided($0) } ?? .waits
        }
        return answers
    }

    public func delete(_ ref: EntityRef) throws {
        try db.inTransaction {
            _ = try requireShown(ref)
            try db.enqueue(.delete(Delete(mutationID: newID(), entity: ref.entity, id: ref.id)), state: .pending)
        }
        wrote()
    }

    /// Items as shown now, soft-deleted ones left out: the Hub's rows first, by id, then those made here, in order.
    public func items() throws -> [ItemView] {
        let entity = EntityName.item.rawValue
        let bases = try db.cachedRows(entity: entity)
        let layers = try db.overlays(entity: entity)
        var ids = bases.map(\.id)
        var seen = Set(ids)
        for layer in layers where seen.insert(layer.entityID).inserted {
            ids.append(layer.entityID)
        }
        let baseByID = Dictionary(bases.map { ($0.id, $0.data) }, uniquingKeysWith: { first, _ in first })
        let layersByID = Dictionary(grouping: layers, by: \.entityID)
        let resolves = try resolveLayers()
        return try ids.compactMap { id in
            let laid = inOrder((layersByID[id] ?? []) + (resolves[ref(entity, id)] ?? []))
            guard let shown = try fold(base: baseByID[id], layers: laid), !shown.deleted,
                case .string(let kind)? = shown.row["kind"]
            else { return nil }
            return ItemView(id: id, kind: ItemKind(rawValue: kind), row: shown.row, pending: shown.pending)
        }
    }

    /// A row as shown, the trash's too.
    struct Shown {
        var row: [String: JSONValue]
        var deleted: Bool
        var pending: Bool
    }

    private func requireShown(_ ref: EntityRef) throws -> Shown {
        guard let shown = try self.shown(ref), !shown.deleted else {
            throw StoreError.gone("\(ref.entity.rawValue) \(ref.id) is not shown")
        }
        return shown
    }

    /// The row of ref as shown, in the trash or not; nil when neither the cache nor this device's writes hold it.
    func shown(_ ref: EntityRef) throws -> Shown? {
        let entity = ref.entity.rawValue
        let base = try db.cached(entity: entity, id: ref.id)?.data
        let laid = try db.overlay(entity: entity, entityID: ref.id) + (try resolveLayers()[self.ref(entity, ref.id)] ?? [])
        return try fold(base: base, layers: inOrder(laid))
    }

    /// The queued conflict.resolve rows, each under the entity_ref its cached record names: the entity it writes.
    private func resolveLayers() throws -> [String: [OutboxRow]] {
        let records = EntityName.conflictRecord.rawValue
        var layers: [String: [OutboxRow]] = [:]
        for layer in try db.overlays(entity: records) {
            guard let record = try db.cached(entity: records, id: layer.entityID),
                  case .object(let members)? = try? jsonValue(JSONValue.self, from: record.data),
                  case .string(let target)? = members["entity_ref"]
            else { continue }
            layers[target, default: []].append(layer)
        }
        return layers
    }

    private func ref(_ entity: String, _ id: String) -> String {
        "\(entity):\(id)"
    }

    private func inOrder(_ layers: [OutboxRow]) -> [OutboxRow] {
        layers.sorted { $0.seq < $1.seq }
    }

    private func fold(base: String?, layers: [OutboxRow]) throws -> Shown? {
        var row = try base.map { try jsonValue([String: JSONValue].self, from: $0) }
        var deleted = row?[deletedAtKey].map { $0 != .null } ?? false
        var pending = false
        for layer in layers {
            switch try jsonValue(Mutation.self, from: layer.body) {
            case .createItem(let create):
                row = try created(create)
                deleted = false
            case .patch(let patch):
                let conflicted = try conflictedKeys(of: layer)
                row = row.map { Self.overlaid($0, patch.set.filter { !conflicted.contains($0.key) }) }
            case .resolveConflict(let resolve):
                if let set = resolve.set {
                    let conflicted = try conflictedKeys(of: layer)
                    row = row.map { Self.overlaid($0, set.filter { !conflicted.contains($0.key) }) }
                }
            case .delete:
                deleted = true
            case .restore:
                deleted = false
            default:
                break
            }
            if unsentStates.contains(where: { $0.column == layer.state }) {
                pending = true
            }
        }
        return row.map { Shown(row: $0, deleted: deleted, pending: pending) }
    }

    /// The keys of a partly applied patch the Hub kept its own value for: the cache shows those.
    private func conflictedKeys(of layer: OutboxRow) throws -> Set<String> {
        guard let result = layer.result else { return [] }
        return Set(try jsonValue(MutationResult.self, from: result).decided().conflictedFields ?? [])
    }

    private func created(_ create: CreateItem) throws -> [String: JSONValue] {
        var row = try JSONValue.members(of: create.data)
        row[idKey] = .string(create.id)
        return row
    }

    /// row with each set key at its to; a null to removes the key (A3).
    static func overlaid(_ row: [String: JSONValue], _ set: [String: SetEntry]) -> [String: JSONValue] {
        var shown = row
        for (key, entry) in set {
            if let field = fieldName(key) {
                var inner: [String: JSONValue] = [:]
                if case .object(let members)? = shown[fieldsKey] { inner = members }
                inner[field] = entry.to == .null ? nil : entry.to
                shown[fieldsKey] = .object(inner)
            } else {
                shown[key] = entry.to == .null ? nil : entry.to
            }
        }
        return shown
    }

    /// The value of a set key in row, null when absent.
    static func value(at key: String, in row: [String: JSONValue]) -> JSONValue {
        if let field = fieldName(key) {
            if case .object(let members)? = row[fieldsKey] { return members[field] ?? .null }
            return .null
        }
        return row[key] ?? .null
    }

    private static func fieldName(_ key: String) -> String? {
        key.hasPrefix(fieldsPrefix) ? String(key.dropFirst(fieldsPrefix.count)) : nil
    }
}

private let idKey = "id"
private let fieldsKey = "fields"
private let fieldsPrefix = "fields."
private let deletedAtKey = "deleted_at"
