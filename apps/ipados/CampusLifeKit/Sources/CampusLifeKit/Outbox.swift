import Wire

extension StoreDatabase {
    /// Queues mutation behind every Mutation made before it.
    func enqueue(_ mutation: Mutation, state: TransferState, result: String? = nil, editions: Editions? = nil) throws {
        guard case .object(let members) = try JSONValue(encoding: mutation), case .string(let op)? = members["op"] else {
            throw StoreError.corrupt("a Mutation encodes with no op")
        }
        let (entity, id) = target(of: mutation)
        let seq = try addOutbox(
            mutationID: mutation.mutationID, op: op, entity: entity, entityID: id, body: try jsonText(mutation),
            state: state, result: result
        )
        if let editions { try note(editions, seq: seq) }
    }

    /// Puts a new capture.commit, without the Attachments of the Blobs in gone, in the place of the one in row, and has
    /// its Capture forget them (#218 decision 7). It is the same row, so one commit is left wherever the process dies; the
    /// mutation_id is new, as a Hub remembers its answer to the old one.
    func replaceCommit(_ row: OutboxRow, without gone: Set<String>, state: TransferState) throws {
        guard case .commitCapture(var commit) = try jsonValue(Mutation.self, from: row.body) else {
            throw StoreError.corrupt("the Mutation \(row.mutationID) is no capture.commit")
        }
        commit.mutationID = newID()
        commit.capture.attachments.removeAll { gone.contains($0.blobSHA256) }
        try replaceOutbox(seq: row.seq, mutationID: commit.mutationID, body: try jsonText(Mutation.commitCapture(commit)), state: state)
        for sha256 in gone {
            try removeAttachments(captureID: row.entityID, sha256: sha256)
        }
    }

    /// Sends the Mutation of a rejected row again, in its old place and under a new mutation_id, as a Hub remembers its
    /// refusal of the old one (#253). It goes as one never answered; only that a Hub took a commit before stays.
    func sendAgain(_ row: OutboxRow, state: TransferState) throws {
        guard case .object(var members) = try jsonValue(JSONValue.self, from: row.body) else {
            throw StoreError.corrupt("the Mutation \(row.mutationID) is no object")
        }
        let id = newID()
        members["mutation_id"] = .string(id)
        try sendAgain(
            seq: row.seq, mutationID: id, body: try jsonText(JSONValue.object(members)), state: state,
            answeredAtMs: row.wasTakenBeforeItsRefusal ? row.answeredAtMs : nil
        )
    }

    /// Moves every held Mutation on: to rejected when a Blob it names has no row left, since its copy is lost; to pending
    /// when they are all stored and, for handwriting, no earlier Mutation of its page still waits for its answer.
    func settleHeld() throws {
        var ahead: Set<String> = []
        for row in try outboxRows(in: unsentStates) {
            if row.state == TransferState.held.column {
                let blobs = try blobsNamed(by: row).map { try blob(sha256: $0)?.state }
                if blobs.contains(nil) {
                    try move(seq: row.seq, to: TransferState.held.after(.blobLost))
                    continue
                }
                if blobs.allSatisfy({ $0 == TransferState.stored.column }), row.inkNames.isDisjoint(with: ahead) {
                    try move(seq: row.seq, to: TransferState.held.after(.blobsStored))
                }
            }
            ahead.formUnion(row.inkNames)
        }
    }
}

extension MutationResult {
    /// The result that decided a Mutation: for a duplicate, the one the Hub decided when the Mutation first reached it.
    func decided() -> FirstResult {
        if result == .duplicate, let original {
            return original
        }
        return FirstResult(
            mutationID: mutationID, result: result, reason: reason, appliedFields: appliedFields,
            conflictedFields: conflictedFields, conflictRecordIDs: conflictRecordIDs
        )
    }
}

extension OutboxRow {
    /// The member the device adds to the refusal it keeps of a capture.commit that a Hub took before it: the refusal
    /// writes answered_at_ms, which said so until then (#218 decision 7).
    private static let takenBefore = "taken_before"

    /// The text of the refusal this row keeps.
    func refusal(_ result: MutationResult) throws -> String {
        guard op == "capture.commit", answeredAtMs != nil, case .object(var members) = try JSONValue(encoding: result) else {
            return try jsonText(result)
        }
        members[Self.takenBefore] = .bool(true)
        return try jsonText(JSONValue.object(members))
    }

    /// Whether a Hub took this refused capture.commit before it was refused. One that an earlier build left refused does
    /// not tell, and counts as one no Hub took.
    var wasTakenBeforeItsRefusal: Bool {
        guard let result, case .object(let members)? = try? jsonValue(JSONValue.self, from: result) else { return false }
        return members[Self.takenBefore] == .bool(true)
    }
}

extension Mutation {
    /// The rows, by "entity:id", that the Hub looks up before it takes a Mutation which goes again once they are back
    /// (#253): a capture.commit's links and both ends of a Relation. Empty for every other Mutation: a refused one stays
    /// for the user.
    var targets: [String] {
        switch self {
        case .commitCapture(let commit):
            commit.capture.links.map(\.to)
        case .createRelation(let create):
            [create.data.from, create.data.to]
        default:
            []
        }
    }
}

private func target(of mutation: Mutation) -> (String, String) {
    switch mutation {
    case .commitCapture(let commit):
        (EntityName.capture.rawValue, commit.capture.id)
    case .createItem(let create):
        (EntityName.item.rawValue, create.id)
    case .createRelation(let create):
        (EntityName.relation.rawValue, create.id)
    case .createTag(let create):
        (EntityName.tag.rawValue, create.id)
    case .createRecall(let create):
        (EntityName.recall.rawValue, create.id)
    case .patch(let patch):
        (patch.entity.rawValue, patch.id)
    case .delete(let delete):
        (delete.entity.rawValue, delete.id)
    case .restore(let restore):
        (restore.entity.rawValue, restore.id)
    case .acceptSuggestion(let accept):
        (EntityName.suggestion.rawValue, accept.suggestionID)
    case .dismissSuggestion(let dismiss):
        (EntityName.suggestion.rawValue, dismiss.suggestionID)
    case .resolveConflict(let resolve):
        (EntityName.conflictRecord.rawValue, resolve.conflictRecordID)
    case .saveLayer(let save):
        (EntityName.annotationLayer.rawValue, save.layer.id)
    case .adoptLayer(let adopt):
        (EntityName.annotationLayer.rawValue, adopt.id)
    case .resolveLayer(let resolve):
        (EntityName.annotationLayer.rawValue, resolve.siblingID)
    }
}
