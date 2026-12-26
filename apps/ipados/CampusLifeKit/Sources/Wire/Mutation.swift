/// mutation/mutation: one write a client sends (D18). mutation_id is made once and reused on every resend (D4).
public enum Mutation: Sendable, Hashable, Codable {
    case commitCapture(CommitCapture)
    case createItem(CreateItem)
    case createRelation(CreateRelation)
    case createTag(CreateTag)
    case createRecall(CreateRecall)
    case patch(Patch)
    case delete(Delete)
    case restore(Restore)
    case acceptSuggestion(AcceptSuggestion)
    case dismissSuggestion(DismissSuggestion)
    case resolveConflict(ResolveConflict)
    case saveLayer(SaveLayer)
    case adoptLayer(AdoptLayer)
    case resolveLayer(ResolveLayer)

    private enum Tags: String, CodingKey {
        case op, entity
    }

    public var mutationID: String {
        switch self {
        case .commitCapture(let mutation): return mutation.mutationID
        case .createItem(let mutation): return mutation.mutationID
        case .createRelation(let mutation): return mutation.mutationID
        case .createTag(let mutation): return mutation.mutationID
        case .createRecall(let mutation): return mutation.mutationID
        case .patch(let mutation): return mutation.mutationID
        case .delete(let mutation): return mutation.mutationID
        case .restore(let mutation): return mutation.mutationID
        case .acceptSuggestion(let mutation): return mutation.mutationID
        case .dismissSuggestion(let mutation): return mutation.mutationID
        case .resolveConflict(let mutation): return mutation.mutationID
        case .saveLayer(let mutation): return mutation.mutationID
        case .adoptLayer(let mutation): return mutation.mutationID
        case .resolveLayer(let mutation): return mutation.mutationID
        }
    }

    /// op picks the branch, and entity too for a create; the branch reads its own members.
    public init(from decoder: any Decoder) throws {
        let tags = try decoder.container(keyedBy: Tags.self)
        let op = try tags.decode(String.self, forKey: .op)
        let entity = try tags.decodeIfPresent(String.self, forKey: .entity)
        switch (op, entity) {
        case ("capture.commit", _): self = .commitCapture(try CommitCapture(from: decoder))
        case ("create", "item"?): self = .createItem(try CreateItem(from: decoder))
        case ("create", "relation"?): self = .createRelation(try CreateRelation(from: decoder))
        case ("create", "tag"?): self = .createTag(try CreateTag(from: decoder))
        case ("create", "recall"?): self = .createRecall(try CreateRecall(from: decoder))
        case ("patch", _): self = .patch(try Patch(from: decoder))
        case ("delete", _): self = .delete(try Delete(from: decoder))
        case ("restore", _): self = .restore(try Restore(from: decoder))
        case ("suggestion.accept", _): self = .acceptSuggestion(try AcceptSuggestion(from: decoder))
        case ("suggestion.dismiss", _): self = .dismissSuggestion(try DismissSuggestion(from: decoder))
        case ("conflict.resolve", _): self = .resolveConflict(try ResolveConflict(from: decoder))
        case ("layer.save", _): self = .saveLayer(try SaveLayer(from: decoder))
        case ("layer.adopt", _): self = .adoptLayer(try AdoptLayer(from: decoder))
        case ("layer.resolve", _): self = .resolveLayer(try ResolveLayer(from: decoder))
        default:
            throw DecodingError.dataCorruptedError(
                forKey: .op, in: tags, debugDescription: "no Mutation has op \(op) and entity \(entity ?? "absent")")
        }
    }

    /// Writes op, and entity for a create, beside the branch's own members.
    public func encode(to encoder: any Encoder) throws {
        let members: [String: JSONValue]
        switch self {
        case .commitCapture(let mutation): members = try Self.tagged(mutation, op: "capture.commit")
        case .createItem(let mutation): members = try Self.tagged(mutation, op: "create", entity: "item")
        case .createRelation(let mutation): members = try Self.tagged(mutation, op: "create", entity: "relation")
        case .createTag(let mutation): members = try Self.tagged(mutation, op: "create", entity: "tag")
        case .createRecall(let mutation): members = try Self.tagged(mutation, op: "create", entity: "recall")
        case .patch(let mutation): members = try Self.tagged(mutation, op: "patch")
        case .delete(let mutation): members = try Self.tagged(mutation, op: "delete")
        case .restore(let mutation): members = try Self.tagged(mutation, op: "restore")
        case .acceptSuggestion(let mutation): members = try Self.tagged(mutation, op: "suggestion.accept")
        case .dismissSuggestion(let mutation): members = try Self.tagged(mutation, op: "suggestion.dismiss")
        case .resolveConflict(let mutation): members = try Self.tagged(mutation, op: "conflict.resolve")
        case .saveLayer(let mutation): members = try Self.tagged(mutation, op: "layer.save")
        case .adoptLayer(let mutation): members = try Self.tagged(mutation, op: "layer.adopt")
        case .resolveLayer(let mutation): members = try Self.tagged(mutation, op: "layer.resolve")
        }
        try JSONValue.object(members).encode(to: encoder)
    }

    private static func tagged(_ branch: some Encodable, op: String, entity: String? = nil) throws -> [String: JSONValue] {
        var members = try JSONValue.members(of: branch)
        members["op"] = .string(op)
        if let entity {
            members["entity"] = .string(entity)
        }
        return members
    }
}

public struct CommitCapture: Sendable, Hashable, Codable {
    public var mutationID: String
    public var capture: CaptureCommit

    public init(mutationID: String, capture: CaptureCommit) {
        self.mutationID = mutationID
        self.capture = capture
    }

    enum CodingKeys: String, CodingKey {
        case capture
        case mutationID = "mutation_id"
    }
}

public struct CreateItem: Sendable, Hashable, Codable {
    public var mutationID: String
    public var id: String
    public var data: ItemData

    public init(mutationID: String, id: String, data: ItemData) {
        self.mutationID = mutationID
        self.id = id
        self.data = data
    }

    enum CodingKeys: String, CodingKey {
        case id, data
        case mutationID = "mutation_id"
    }
}

public struct CreateRelation: Sendable, Hashable, Codable {
    public var mutationID: String
    public var id: String
    public var data: RelationData

    public init(mutationID: String, id: String, data: RelationData) {
        self.mutationID = mutationID
        self.id = id
        self.data = data
    }

    enum CodingKeys: String, CodingKey {
        case id, data
        case mutationID = "mutation_id"
    }
}

public struct CreateTag: Sendable, Hashable, Codable {
    public var mutationID: String
    public var id: String
    public var data: TagData

    enum CodingKeys: String, CodingKey {
        case id, data
        case mutationID = "mutation_id"
    }
}

public struct CreateRecall: Sendable, Hashable, Codable {
    public var mutationID: String
    public var id: String
    public var data: RecallData

    enum CodingKeys: String, CodingKey {
        case id, data
        case mutationID = "mutation_id"
    }

    public init(mutationID: String, id: String, data: RecallData) {
        self.mutationID = mutationID
        self.id = id
        self.data = data
    }
}

/// Per-field compare-and-set: each set key is a column or fields.<key> (A3).
public struct Patch: Sendable, Hashable, Codable {
    public var mutationID: String
    public var entity: MutableEntity
    public var id: String
    public var set: [String: SetEntry]

    public init(mutationID: String, entity: MutableEntity, id: String, set: [String: SetEntry]) {
        self.mutationID = mutationID
        self.entity = entity
        self.id = id
        self.set = set
    }

    enum CodingKeys: String, CodingKey {
        case entity, id, set
        case mutationID = "mutation_id"
    }
}

public struct Delete: Sendable, Hashable, Codable {
    public var mutationID: String
    public var entity: MutableEntity
    public var id: String

    public init(mutationID: String, entity: MutableEntity, id: String) {
        self.mutationID = mutationID
        self.entity = entity
        self.id = id
    }

    enum CodingKeys: String, CodingKey {
        case entity, id
        case mutationID = "mutation_id"
    }
}

public struct Restore: Sendable, Hashable, Codable {
    public var mutationID: String
    public var entity: MutableEntity
    public var id: String

    public init(mutationID: String, entity: MutableEntity, id: String) {
        self.mutationID = mutationID
        self.entity = entity
        self.id = id
    }

    enum CodingKeys: String, CodingKey {
        case entity, id
        case mutationID = "mutation_id"
    }
}

/// Accepts a Suggestion. edits maps a set key to the value written instead of the proposed one; a null value leaves
/// an optional column out, and a key not in edits keeps the proposal.
public struct AcceptSuggestion: Sendable, Hashable, Codable {
    public var mutationID: String
    public var suggestionID: String
    public var edits: [String: JSONValue]?

    public init(mutationID: String, suggestionID: String, edits: [String: JSONValue]? = nil) {
        self.mutationID = mutationID
        self.suggestionID = suggestionID
        self.edits = edits
    }

    enum CodingKeys: String, CodingKey {
        case edits
        case mutationID = "mutation_id"
        case suggestionID = "suggestion_id"
    }
}

public struct DismissSuggestion: Sendable, Hashable, Codable {
    public var mutationID: String
    public var suggestionID: String

    public init(mutationID: String, suggestionID: String) {
        self.mutationID = mutationID
        self.suggestionID = suggestionID
    }

    enum CodingKeys: String, CodingKey {
        case mutationID = "mutation_id"
        case suggestionID = "suggestion_id"
    }
}

/// Resolves a ConflictRecord (D24 decision 3). Without set it keeps the Hub's values; with set it is a patch of the
/// record's entity, which entity names.
public struct ResolveConflict: Sendable, Hashable, Codable {
    public var mutationID: String
    public var conflictRecordID: String
    public var entity: MutableEntity
    public var set: [String: SetEntry]?

    public init(mutationID: String, conflictRecordID: String, entity: MutableEntity, set: [String: SetEntry]? = nil) {
        self.mutationID = mutationID
        self.conflictRecordID = conflictRecordID
        self.entity = entity
        self.set = set
    }

    enum CodingKeys: String, CodingKey {
        case entity, set
        case mutationID = "mutation_id"
        case conflictRecordID = "conflict_record_id"
    }
}

/// Saves one revision of a layer. When the Hub cannot write it over the layer, the revision becomes a sibling layer whose
/// id is mutationID, and the result is applied either way (D42).
public struct SaveLayer: Sendable, Hashable, Codable {
    public var mutationID: String
    public var layer: LayerRevision
    /// The strokes_blob the drawing was made from; nil for the layer's first save, and then written as null.
    public var baseStrokes: String?

    public init(mutationID: String, layer: LayerRevision, baseStrokes: String?) {
        self.mutationID = mutationID
        self.layer = layer
        self.baseStrokes = baseStrokes
    }

    enum CodingKeys: String, CodingKey {
        case layer
        case mutationID = "mutation_id"
        case baseStrokes = "base_strokes"
    }

    /// base_strokes has to be there: a save that does not say what it was made from is not a first save.
    public init(from decoder: any Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        mutationID = try container.decode(String.self, forKey: .mutationID)
        layer = try container.decode(LayerRevision.self, forKey: .layer)
        baseStrokes = try container.decode(String?.self, forKey: .baseStrokes)
    }

    public func encode(to encoder: any Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encode(mutationID, forKey: .mutationID)
        try container.encode(layer, forKey: .layer)
        try container.encode(baseStrokes, forKey: .baseStrokes)
    }
}

/// Copies another Device's layer sourceID to a new layer id of this Device's, to go on writing it.
public struct AdoptLayer: Sendable, Hashable, Codable {
    public var mutationID: String
    public var sourceID: String
    public var id: String

    public init(mutationID: String, sourceID: String, id: String) {
        self.mutationID = mutationID
        self.sourceID = sourceID
        self.id = id
    }

    enum CodingKeys: String, CodingKey {
        case id
        case mutationID = "mutation_id"
        case sourceID = "source_id"
    }
}

/// What the user keeps of a sibling layer and the layer its conflict_of names, each with the strokes_blob the screen
/// showed: the Hub changes nothing when either has others now.
public struct ResolveLayer: Sendable, Hashable, Codable {
    public var mutationID: String
    public var siblingID: String
    public var siblingStrokes: String
    public var originalID: String
    public var originalStrokes: String
    public var keep: LayerKept

    public init(
        mutationID: String, siblingID: String, siblingStrokes: String, originalID: String, originalStrokes: String, keep: LayerKept
    ) {
        self.mutationID = mutationID
        self.siblingID = siblingID
        self.siblingStrokes = siblingStrokes
        self.originalID = originalID
        self.originalStrokes = originalStrokes
        self.keep = keep
    }

    enum CodingKeys: String, CodingKey {
        case keep
        case mutationID = "mutation_id"
        case siblingID = "sibling_id"
        case siblingStrokes = "sibling_strokes"
        case originalID = "original_id"
        case originalStrokes = "original_strokes"
    }
}

public enum LayerKept: String, Sendable, Hashable, Codable, CaseIterable {
    case both, sibling, original
}

/// The entities patch, delete, restore and conflict.resolve name.
public enum MutableEntity: String, Sendable, Hashable, Codable, CaseIterable {
    case item, attachment, relation, tag, capture
}

/// A patch set entry: what the client last saw of the column, and the value to write; a null to removes it.
public struct SetEntry: Sendable, Hashable, Codable {
    /// The column as the client last saw it (D18, E11).
    public enum Seen: Sendable, Hashable {
        /// from: the value, null when the column was absent.
        case value(JSONValue)
        /// from_hash: textHash of an x-text column, nil when the column was absent.
        case textHash(String?)
    }

    public var seen: Seen
    public var to: JSONValue

    enum CodingKeys: String, CodingKey {
        case from, to
        case fromHash = "from_hash"
    }

    /// from and from_hash exclude each other and each may be null, so an absent member and a null one differ here.
    public init(from decoder: any Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        to = try container.decode(JSONValue.self, forKey: .to)
        if container.contains(.fromHash) {
            seen = .textHash(try container.decodeNil(forKey: .fromHash) ? nil : container.decode(String.self, forKey: .fromHash))
        } else {
            seen = .value(try container.decode(JSONValue.self, forKey: .from))
        }
    }

    public func encode(to encoder: any Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        switch seen {
        case .value(let from): try container.encode(from, forKey: .from)
        case .textHash(let fromHash?): try container.encode(fromHash, forKey: .fromHash)
        case .textHash(nil): try container.encodeNil(forKey: .fromHash)
        }
        try container.encode(to, forKey: .to)
    }
}

/// mutation/batch_request: body of POST /v1/mutations, one device's Outbox in order.
public struct MutationBatch: Sendable, Hashable, Codable {
    public var mutations: [Mutation]
}

/// mutation/batch_response: one result per Mutation, in request order.
public struct MutationResults: Sendable, Hashable, Codable {
    public var results: [MutationResult]
}

/// mutation/result: what the Hub did with one Mutation (D18). Each optional member belongs to one result.
public struct MutationResult: Sendable, Hashable, Codable {
    public var mutationID: String
    public var result: MutationOutcome
    public var reason: RejectReason?
    public var appliedFields: [String]?
    public var conflictedFields: [String]?
    public var conflictRecordIDs: [String]?
    public var missingBlobs: [String]?
    public var original: FirstResult?

    public init(
        mutationID: String, result: MutationOutcome, reason: RejectReason? = nil, appliedFields: [String]? = nil,
        conflictedFields: [String]? = nil, conflictRecordIDs: [String]? = nil, missingBlobs: [String]? = nil,
        original: FirstResult? = nil
    ) {
        self.mutationID = mutationID
        self.result = result
        self.reason = reason
        self.appliedFields = appliedFields
        self.conflictedFields = conflictedFields
        self.conflictRecordIDs = conflictRecordIDs
        self.missingBlobs = missingBlobs
        self.original = original
    }

    enum CodingKeys: String, CodingKey {
        case result, reason, original
        case mutationID = "mutation_id"
        case appliedFields = "applied_fields"
        case conflictedFields = "conflicted_fields"
        case conflictRecordIDs = "conflict_record_ids"
        case missingBlobs = "missing_blobs"
    }
}

/// The result a duplicate repeats: what the Hub gave the first time, applied, conflict or rejected, never another
/// duplicate's.
public struct FirstResult: Sendable, Hashable, Codable {
    public var mutationID: String
    public var result: MutationOutcome
    public var reason: RejectReason?
    public var appliedFields: [String]?
    public var conflictedFields: [String]?
    public var conflictRecordIDs: [String]?

    public init(
        mutationID: String, result: MutationOutcome, reason: RejectReason? = nil, appliedFields: [String]? = nil,
        conflictedFields: [String]? = nil, conflictRecordIDs: [String]? = nil
    ) {
        self.mutationID = mutationID
        self.result = result
        self.reason = reason
        self.appliedFields = appliedFields
        self.conflictedFields = conflictedFields
        self.conflictRecordIDs = conflictRecordIDs
    }

    enum CodingKeys: String, CodingKey {
        case result, reason
        case mutationID = "mutation_id"
        case appliedFields = "applied_fields"
        case conflictedFields = "conflicted_fields"
        case conflictRecordIDs = "conflict_record_ids"
    }
}

public enum MutationOutcome: String, Sendable, Hashable, Codable, CaseIterable {
    case applied, duplicate, conflict, rejected, retry
    case notAttempted = "not_attempted"
}

public enum RejectReason: String, Sendable, Hashable, Codable, CaseIterable {
    case owner, schema, deleted
    case idReuse = "id_reuse"
    case notCanonical = "not_canonical"
    case linkTargetMissing = "link_target_missing"
    case unsupportedEntity = "unsupported_entity"
}

extension SetEntry {
    public init(seen: Seen, to: JSONValue) {
        self.seen = seen
        self.to = to
    }
}

/// The x-text columns of each entity: a patch sends the from_hash of their text, not the text (E11).
public let textColumns: [MutableEntity: Set<String>] = [.item: ["body"]]
