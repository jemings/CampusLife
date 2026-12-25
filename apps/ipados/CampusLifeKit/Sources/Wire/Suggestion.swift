/// suggestion/suggestion: a proposal the Hub made from an Artifact (D10), decided by suggestion.accept or
/// suggestion.dismiss, as Android's wire/Suggestion.kt reads it. The app keeps the row as the JSON the Hub sent (#16
/// decision 5): proposed and evidence stay as they came, and proposal() and locators() read them.
public struct Suggestion: Sendable, Hashable {
    public var id: String
    public var sourceArtifactID: String
    public var action: String
    public var proposed: [String: JSONValue]
    public var evidence: [[String: JSONValue]]
    public var fingerprint: String
    public var state: SuggestionState
    /// Other open Suggestions that contradict this one; the user decides each (#64 decision 4).
    public var conflictsWith: [String]
    /// The Item accepting a create_item made (#9).
    public var createdItemID: String?

    /// Reads a cached suggestion row; a member the contract requires that is missing or of another type is refused.
    public static func read(_ row: [String: JSONValue]) throws -> Suggestion {
        func text(_ key: String) throws -> String {
            guard case .string(let value)? = row[key] else { throw WireFormatError("suggestion \(key) is not a string") }
            return value
        }
        guard case .object(let proposed)? = row["proposed"] else { throw WireFormatError("suggestion proposed is not an object") }
        guard case .array(let evidence)? = row["evidence"] else { throw WireFormatError("suggestion evidence is not an array") }
        var locators: [[String: JSONValue]] = []
        for case .object(let locator) in evidence {
            locators.append(locator)
        }
        guard locators.count == evidence.count else { throw WireFormatError("suggestion evidence holds a non-object") }
        var pairs: [String] = []
        switch row["conflicts_with"] {
        case nil, .null?: break
        case .array(let ids)?:
            for case .string(let id) in ids {
                pairs.append(id)
            }
        default: throw WireFormatError("suggestion conflicts_with is not an array")
        }
        var made: String?
        if case .string(let id)? = row["created_item_id"] { made = id }
        return Suggestion(
            id: try text("id"), sourceArtifactID: try text("source_artifact_id"), action: try text("action"),
            proposed: proposed, evidence: locators, fingerprint: try text("fingerprint"),
            state: SuggestionState(rawValue: try text("state")), conflictsWith: pairs, createdItemID: made
        )
    }

    public func proposal() -> Proposal {
        Proposal.read(action: action, proposed: proposed)
    }

    /// The evidence; a Locator whose known kind does not read is one this build cannot show.
    public func locators() -> [Locator] {
        evidence.map { json in
            if let locator = try? Locator.read(json) { return locator }
            var kind = ""
            if case .string(let named)? = json["kind"] { kind = named }
            return .unknown(kind: kind, members: json)
        }
    }

    /// Whether this build can accept it: of a known action, with evidence it can show. Otherwise it is only dismissed.
    public var acceptable: Bool {
        if case .unknown = proposal() { return false }
        return !locators().contains { if case .unknown = $0 { true } else { false } }
    }
}

/// The user's decision as the Hub recorded it; a state this build does not know is kept as the Hub wrote it.
public struct SuggestionState: RawRepresentable, Sendable, Hashable {
    public let rawValue: String

    public init(rawValue: String) {
        self.rawValue = rawValue
    }

    public static let open = SuggestionState(rawValue: "open")
    public static let accepted = SuggestionState(rawValue: "accepted")
    public static let dismissed = SuggestionState(rawValue: "dismissed")
    public static let superseded = SuggestionState(rawValue: "superseded")
}

/// What accepting a Suggestion does, read for its action. An action this build does not know, or a known one whose
/// proposal does not read, is unknown: shown, and decided only by dismissing it.
public enum Proposal: Sendable, Hashable {
    /// create_item: the Item accepting creates. The Hub picks its id and writes it to created_item_id.
    case newItem(ItemData)
    /// patch_item: a compare-and-set patch of an existing Item (D18); its set keys are the contract's columns.
    case itemPatch(id: String, set: [String: SetEntry])
    /// add_relation: the Relation accepting creates.
    case newRelation(Relation)
    /// carry_ink: the Hub copies the handwriting drawn on the PDF Blob from to the same pages of the PDF Blob to (#17).
    case inkCarry(from: String, to: String)
    case unknown(action: String, json: [String: JSONValue])

    public static func read(action: String, proposed: [String: JSONValue]) -> Proposal {
        let json = JSONValue.object(proposed)
        switch action {
        case "create_item":
            if let item = try? json.decoded(as: ItemData.self) { return .newItem(item) }
        case "patch_item":
            if case .string(let id)? = proposed["id"], let set = try? proposed["set"]?.decoded(as: [String: SetEntry].self) {
                return .itemPatch(id: id, set: set)
            }
        case "add_relation":
            if let relation = try? json.decoded(as: Relation.self) { return .newRelation(relation) }
        case "carry_ink":
            if case .string(let from)? = proposed["from"], case .string(let to)? = proposed["to"] { return .inkCarry(from: from, to: to) }
        default:
            break
        }
        return .unknown(action: action, json: proposed)
    }
}

/// What a web_snapshot Artifact says of its fetch (artifact/artifact.json fetched and created_at), as a card shows it.
public struct Snapshot: Sendable, Hashable {
    public var finalURL: String
    public var mediaType: String
    public var fetchedAt: Instant

    public init(finalURL: String, mediaType: String, fetchedAt: Instant) {
        self.finalURL = finalURL
        self.mediaType = mediaType
        self.fetchedAt = fetchedAt
    }

    /// Of the web_snapshot Artifacts among artifacts, kept as the JSON the Hub sent, what each content Blob was fetched
    /// as, by sha256: the Blob a web_snapshot Locator anchors (D13). Of two Artifacts of one Blob, the one whose
    /// (created_at, id) is greatest tells, as currentArtifact picks (Android's snapshotsOf).
    public static func of(_ artifacts: [[String: JSONValue]]) -> [String: Snapshot] {
        var current: [String: [String: JSONValue]] = [:]
        for artifact in artifacts where text(artifact["artifact_type"]) == "web_snapshot" {
            guard let blob = text(artifact["content_blob"]) else { continue }
            if let kept = current[blob], order(kept) >= order(artifact) { continue }
            current[blob] = artifact
        }
        return current.compactMapValues { artifact in
            guard case .object(let fetched)? = artifact["fetched"], let finalURL = text(fetched["final_url"]),
                  let mediaType = text(fetched["media_type"]), let created = text(artifact["created_at"]),
                  let at = try? Instant(parsing: created)
            else { return nil }
            return Snapshot(finalURL: finalURL, mediaType: mediaType, fetchedAt: at)
        }
    }

    private static func order(_ artifact: [String: JSONValue]) -> (String, String) {
        (text(artifact["created_at"]) ?? "", text(artifact["id"]) ?? "")
    }

    private static func text(_ value: JSONValue?) -> String? {
        if case .string(let text)? = value { return text }
        return nil
    }
}
