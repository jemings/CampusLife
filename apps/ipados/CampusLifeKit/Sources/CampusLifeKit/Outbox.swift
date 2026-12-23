import Wire

extension StoreDatabase {
    /// Queues mutation behind every Mutation made before it.
    func enqueue(_ mutation: Mutation, state: TransferState) throws {
        guard case .object(let members) = try JSONValue(encoding: mutation), case .string(let op)? = members["op"] else {
            throw StoreError.corrupt("a Mutation encodes with no op")
        }
        let (entity, id) = target(of: mutation)
        try addOutbox(
            mutationID: mutation.mutationID, op: op, entity: entity, entityID: id, body: try jsonText(mutation),
            state: state
        )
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
        for sha256 in gone.sorted().prefix(1) {
            try removeAttachments(captureID: row.entityID, sha256: sha256)
        }
    }

    /// Moves every held capture.commit on: to rejected when a Blob of it has no row left, since its copy is lost; to
    /// pending when its Blobs are all stored.
    func settleHeldCommits() throws {
        for row in try heldWithLostBlob() {
            try move(seq: row.seq, to: TransferState.held.after(.blobLost))
        }
        for row in try heldWithEveryBlobStored() {
            try move(seq: row.seq, to: TransferState.held.after(.blobsStored))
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
