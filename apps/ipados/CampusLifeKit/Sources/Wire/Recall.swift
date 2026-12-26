/// recall/recall: one review of a flashcard (#66). A client only creates them; Srs.schedule reads a card's.
public struct Recall: Sendable, Hashable, Codable {
    public var id: String
    public var itemID: String
    public var rating: Rating
    public var at: Instant

    enum CodingKeys: String, CodingKey {
        case id, rating, at
        case itemID = "item_id"
    }

    public init(id: String, itemID: String, rating: Rating, at: Instant) {
        self.id = id
        self.itemID = itemID
        self.rating = rating
        self.at = at
    }
}

/// The data of a create recall Mutation.
public struct RecallData: Sendable, Hashable, Codable {
    public var itemID: String
    public var rating: Rating
    public var at: Instant

    enum CodingKeys: String, CodingKey {
        case rating, at
        case itemID = "item_id"
    }

    public init(itemID: String, rating: Rating, at: Instant) {
        self.itemID = itemID
        self.rating = rating
        self.at = at
    }
}

/// How well the user recalled a card: again is not at all, and each of the others is a pass.
public enum Rating: String, Sendable, Hashable, Codable, CaseIterable {
    case again, hard, good, easy
}
