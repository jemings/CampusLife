/// sync/hub: GET /v1/hub (E18).
public struct HubInfo: Sendable, Hashable, Codable {
    public var hubID: String
    public var epoch: String
    public var contractVersion: Int64
    public var minContractVersion: Int64
    public var appliedOps: [String]?

    enum CodingKeys: String, CodingKey {
        case epoch
        case hubID = "hub_id"
        case contractVersion = "contract_version"
        case minContractVersion = "min_contract_version"
        case appliedOps = "applied_ops"
    }
}

/// sync/changes_query: the query of GET /v1/changes, as the strings the URL carries.
public struct ChangesQuery: Sendable, Hashable, Codable {
    public var since: String
    public var limit: String?
}

/// sync/changes_page: one page of the changes feed (D3).
public struct ChangesPage: Sendable, Hashable, Codable {
    public var hubID: String
    public var epoch: String
    public var changes: [Change]
    public var nextSince: Int64
    public var hasMore: Bool

    public init(hubID: String, epoch: String, changes: [Change], nextSince: Int64, hasMore: Bool) {
        self.hubID = hubID
        self.epoch = epoch
        self.changes = changes
        self.nextSince = nextSince
        self.hasMore = hasMore
    }

    enum CodingKeys: String, CodingKey {
        case epoch, changes
        case hubID = "hub_id"
        case nextSince = "next_since"
        case hasMore = "has_more"
    }
}

/// One changes row. data stays JSON as the Hub sent it, so a cache keeps members a newer Hub adds; row() reads it as
/// the app's model. A tombstone (deleted true) has no data.
public struct Change: Sendable, Hashable, Codable {
    public var entity: EntityName
    public var id: String
    public var rev: Int64
    public var deleted: Bool
    public var data: [String: JSONValue]?

    public init(entity: EntityName, id: String, rev: Int64, deleted: Bool, data: [String: JSONValue]? = nil) {
        self.entity = entity
        self.id = id
        self.rev = rev
        self.deleted = deleted
        self.data = data
    }

    public func row() throws -> FeedRow? {
        try data.map { try FeedRow.read(entity: entity, data: $0) }
    }
}

/// A changes row read for the app: the entities it interprets are typed, the rest are kept as JSON.
public enum FeedRow: Sendable, Hashable {
    case item(Item)
    case capture(Capture)
    case attachment(Attachment)
    case kept(EntityName, [String: JSONValue])

    public static func read(entity: EntityName, data: [String: JSONValue]) throws -> FeedRow {
        let json = JSONValue.object(data)
        switch entity {
        case EntityName.item: return .item(try json.decoded(as: Item.self))
        case EntityName.capture: return .capture(try json.decoded(as: Capture.self))
        case EntityName.attachment: return .attachment(try json.decoded(as: Attachment.self))
        default: return .kept(entity, data)
        }
    }
}
