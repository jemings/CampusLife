/// relation/relation: a Relation row; id is from|type|to. Locators stay JSON, the app does not read them.
public struct Relation: Sendable, Hashable, Codable {
    public var id: String
    public var from: String
    public var type: RelationType
    public var to: String
    public var locators: [[String: JSONValue]]?
}

/// The data of a create relation Mutation.
public struct RelationData: Sendable, Hashable, Codable {
    public var from: String
    public var type: RelationType
    public var to: String

    public init(from: String, type: RelationType, to: String) {
        self.from = from
        self.type = type
        self.to = to
    }
}

/// tag/tag: a Tag row.
public struct Tag: Sendable, Hashable, Codable {
    public var id: String
    public var name: String
    public var color: String
}

/// The data of a create tag Mutation.
public struct TagData: Sendable, Hashable, Codable {
    public var name: String
    public var color: String
}
