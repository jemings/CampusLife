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
/// data/UserData.kt). What it shows is the Hub's last state with this device's unfinished Mutations laid over it.
public final class UserData {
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

    public init(db: StoreDatabase) {
        self.db = db
    }

    /// Creates an Item and returns its id.
    public func create(_ data: ItemData) throws -> String {
        try unimplemented()
        guard !data.title.isEmpty else { throw StoreError.refused("an Item has a title") }
        var canonical = data
        canonical.title = nfc(data.title)
        canonical.body = data.body.map(nfc)
        canonical.fields = try data.fields.mapValues { try $0.canonical() }
        let id = newID()
        try db.inTransaction {
            try db.enqueue(.createItem(CreateItem(mutationID: newID(), id: id, data: canonical)), state: .pending)
        }
        return id
    }

    /// Sets each key (a column or fields.<key>) to its value; null removes it. A key in seen goes out with the value
    /// the user saw there, null for absent, as its from (D18), so a value another device wrote since is a conflict at
    /// the Hub; any other key goes out over what is shown now. A key already at its value is left out.
    public func patch(_ ref: EntityRef, _ changes: [String: JSONValue], seen: [String: JSONValue] = [:]) throws {
        try unimplemented()
        for key in changes.keys where key.wholeMatch(of: #/[a-z][a-z_]*|fields\.[a-z][a-z_]*/#) == nil || key == fieldsKey {
            throw StoreError.refused("\(key) is not a set key")
        }
        guard Set(changes.keys).isSuperset(of: seen.keys) else {
            throw StoreError.refused("a seen value for a key not set")
        }
        try db.inTransaction {
            let shown = try requireShown(ref).row
            let hashed = textColumns[ref.entity] ?? []
            var set: [String: SetEntry] = [:]
            for (key, change) in changes {
                let to = try change.canonical()
                let from = try seen[key]?.canonical() ?? value(at: key, in: shown)
                if from == to { continue }
                let check: SetEntry.Seen
                if hashed.contains(key) {
                    if case .string(let text) = from { check = .textHash(textHash(text)) } else { check = .textHash(nil) }
                } else {
                    check = .value(from)
                }
                set[key] = SetEntry(seen: check, to: to)
            }
            if set.isEmpty { return }
            try db.enqueue(.patch(Patch(mutationID: newID(), entity: ref.entity, id: ref.id, set: set)), state: .pending)
        }
    }

    public func delete(_ ref: EntityRef) throws {
        try unimplemented()
        try db.inTransaction {
            _ = try requireShown(ref)
            try db.enqueue(.delete(Delete(mutationID: newID(), entity: ref.entity, id: ref.id)), state: .pending)
        }
    }

    /// Items as shown now, soft-deleted ones left out: the Hub's rows first, by id, then those made here, in order.
    public func items() throws -> [ItemView] {
        try unimplemented()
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
        return try ids.compactMap { id in
            guard let shown = try fold(base: baseByID[id], layers: layersByID[id] ?? []), !shown.deleted,
                case .string(let kind)? = shown.row["kind"]
            else { return nil }
            return ItemView(id: id, kind: ItemKind(rawValue: kind), row: shown.row, pending: shown.pending)
        }
    }

    private struct Shown {
        var row: [String: JSONValue]
        var deleted: Bool
        var pending: Bool
    }

    private func requireShown(_ ref: EntityRef) throws -> Shown {
        let entity = ref.entity.rawValue
        let base = try db.cached(entity: entity, id: ref.id)?.data
        guard let shown = try fold(base: base, layers: try db.overlay(entity: entity, entityID: ref.id)), !shown.deleted
        else {
            throw StoreError.refused("\(entity) \(ref.id) is not shown")
        }
        return shown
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
                row = row.map { overlay($0, patch.set.filter { !conflicted.contains($0.key) }) }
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

    private func overlay(_ row: [String: JSONValue], _ set: [String: SetEntry]) -> [String: JSONValue] {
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

    private func value(at key: String, in row: [String: JSONValue]) -> JSONValue {
        if let field = fieldName(key) {
            if case .object(let members)? = row[fieldsKey] { return members[field] ?? .null }
            return .null
        }
        return row[key] ?? .null
    }

    private func fieldName(_ key: String) -> String? {
        key.hasPrefix(fieldsPrefix) ? String(key.dropFirst(fieldsPrefix.count)) : nil
    }
}

private let idKey = "id"
private let fieldsKey = "fields"
private let fieldsPrefix = "fields."
private let deletedAtKey = "deleted_at"
