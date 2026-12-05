/// One entity_cache row: the data of the last changes row of (entity, id), and that row's rev.
public struct CachedEntity: Sendable, Hashable, Codable {
    public var entity: EntityName
    public var id: String
    public var rev: Int64
    public var data: [String: JSONValue]

    public init(entity: EntityName, id: String, rev: Int64, data: [String: JSONValue]) {
        self.entity = entity
        self.id = id
        self.rev = rev
        self.data = data
    }
}

/// The Inbox (#9 decision 1, DOMAIN-MODEL §4), computed from cached rows and never stored: the open Suggestions and the
/// unclassified Captures, each the last written first. A Capture is unclassified while no Relation has, at either end,
/// the Capture, one of its Attachments or one of their Blobs, whatever the Relation's type; a Relation that reaches a
/// Blob another Capture shares classifies both (D2). The contract's inbox vectors hold the rule the Hub keeps too. The
/// app keeps Suggestions as the JSON the Hub sent (#16 decision 5), so they stay rows here.
public struct Inbox: Sendable, Hashable {
    /// Of each part, the most a screen draws, as the Hub's review page does.
    public static let shownRows = 200

    public var suggestions: [[String: JSONValue]]
    public var captures: [Capture]

    public init(rows: [CachedEntity]) throws {
        var related = Set<String>()
        var attachments: [String: [Attachment]] = [:]
        var suggestions: [[String: JSONValue]] = []
        var captures: [Capture] = []
        for row in rows.sorted(by: { $0.rev > $1.rev }) {
            switch row.entity {
            case EntityName.relation:
                let relation = try JSONValue.object(row.data).decoded(as: Relation.self)
                related.insert(relation.from)
                related.insert(relation.to)
            case EntityName.attachment:
                let attachment = try JSONValue.object(row.data).decoded(as: Attachment.self)
                attachments[attachment.captureID, default: []].append(attachment)
            case EntityName.capture:
                captures.append(try JSONValue.object(row.data).decoded(as: Capture.self))
            case EntityName.suggestion where row.data["state"] == .string("open"):
                suggestions.append(row.data)
            default:
                continue
            }
        }
        self.suggestions = suggestions
        self.captures = captures.filter { capture in
            Self.anchors(of: capture, attachments: attachments[capture.id] ?? []).isDisjoint(with: related)
        }
    }

    private static func anchors(of capture: Capture, attachments: [Attachment]) -> Set<String> {
        Set(["capture:\(capture.id)"] + attachments.flatMap { ["attachment:\($0.id)", "blob:\($0.blobSHA256)"] })
    }
}
