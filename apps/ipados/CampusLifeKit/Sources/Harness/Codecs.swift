import Foundation
import Wire

/// How the harness reads and writes one schema_id: the model, then the typed view the app reads.
struct Codec {
    let read: (Data) throws -> Void
    let roundTrip: (Data) throws -> Data

    init<Model: Codable>(_ model: Model.Type, view: @escaping (Model) throws -> Model = { $0 }) {
        read = { data in _ = try view(WireJSON.decode(Model.self, from: data)) }
        roundTrip = { data in try WireJSON.encode(view(WireJSON.decode(Model.self, from: data))) }
    }
}

/// The groups the app passes along without reading (#16 decision 5): Artifacts, Suggestions, Locators, ConflictRecords.
private let keptGroups: Set<String> = ["artifact", "suggestion", "locator", "conflict_record"]

/// The model for a schema_id: a typed one, or JSON for the shapes the app does not read; anything else has none.
func codec(for schemaID: String) throws -> Codec {
    switch schemaID {
    case "annotation_layer/annotation_layer": return Codec(AnnotationLayer.self)
    case "annotation_layer/strokes": return Codec(Strokes.self)
    case "artifact/body", "artifact/lecture_note", "artifact/transcript":
        // The bodies the app reads go through its reader, then are written as they came (#16 PR8d decision 2).
        return Codec([String: JSONValue].self) { body in
            _ = try ArtifactBody.read(WireJSON.encode(body))
            return body
        }
    case "blob/stored": return Codec(StoredBlob.self)
    case "blob/upload_request": return Codec(UploadRequest.self)
    case "blob/upload_session": return Codec(UploadSession.self)
    case "capture/attachment": return Codec(Attachment.self)
    case "capture/capture": return Codec(Capture.self)
    case "capture/commit": return Codec(CaptureCommit.self)
    case "capture/commit_attachment": return Codec(CommitAttachment.self)
    case "capture/origin": return Codec(Origin.self)
    case "capture/timeline": return Codec(Timeline.self)
    case "common/box": return Codec([Double].self)
    case "common/cloud_policy": return Codec(CloudPolicy.self)
    case "common/entity_ref": return Codec(String.self)
    case "common/error": return Codec(ErrorBody.self)
    case "common/evidence_refs": return Codec([JSONValue].self)
    case "common/forked_from_artifact": return Codec(String.self)
    case "common/instant": return Codec(Instant.self)
    case "common/int64": return Codec(Int64.self)
    case "common/local_date": return Codec(LocalDay.self)
    case "common/local_time_rule": return Codec(LocalTimeRule.self)
    case "common/open_name": return Codec(String.self)
    case "common/original_text": return Codec(String.self)
    case "common/priority": return Codec(Priority.self)
    case "common/progress": return Codec(ItemProgress.self)
    case "common/reminders": return Codec([Instant].self)
    case "common/sha256": return Codec(String.self)
    case "common/tz": return Codec(String.self)
    case "common/uuid": return Codec(String.self)
    case "device/pair_request": return Codec(PairRequest.self)
    case "device/pair_response": return Codec(PairResponse.self)
    case "device/pairing_offer": return Codec(PairingOffer.self)
    case "device/platform": return Codec(Platform.self)
    case "device/status": return Codec(DeviceStatus.self)
    case "item/item": return Codec(Item.self, view: typedItem)
    case "mutation/batch_request":
        return Codec(MutationBatch.self) { batch in
            var typed = batch
            typed.mutations = try batch.mutations.map(typedMutation)
            return typed
        }
    case "mutation/batch_response": return Codec(MutationResults.self)
    case "mutation/mutation": return Codec(Mutation.self, view: typedMutation)
    case "mutation/result": return Codec(MutationResult.self)
    case "recall/recall": return Codec(Recall.self)
    case "relation/relation": return Codec(Relation.self)
    case "sync/changes_page":
        return Codec(ChangesPage.self) { page in
            var typed = page
            typed.changes = try page.changes.map(typedChange)
            return typed
        }
    case "sync/changes_query": return Codec(ChangesQuery.self)
    case "sync/hub": return Codec(HubInfo.self)
    case "tag/tag": return Codec(Tag.self)
    default:
        if let kind = ItemFields.knownKinds.first(where: { "item/fields/\($0.rawValue)" == schemaID }) {
            return Codec([String: JSONValue].self) { try ItemFields.read(kind: kind, fields: $0).json() }
        }
        let group = String(schemaID.prefix(while: { $0 != "/" }))
        if keptGroups.contains(group) || schemaID.hasSuffix("_headers") {
            return Codec([String: JSONValue].self)
        }
        throw HarnessError(description: "no Swift model for \(schemaID)")
    }
}

private func typedItem(_ item: Item) throws -> Item {
    var typed = item
    typed.fields = try item.typedFields().json()
    return typed
}

private func typedMutation(_ mutation: Mutation) throws -> Mutation {
    guard case .createItem(var create) = mutation else { return mutation }
    create.data.fields = try create.data.typedFields().json()
    return .createItem(create)
}

private func typedChange(_ change: Change) throws -> Change {
    var typed = change
    switch try change.row() {
    case nil: typed.data = nil
    case .item(let item)?: typed.data = try JSONValue.members(of: typedItem(item))
    case .capture(let capture)?: typed.data = try JSONValue.members(of: capture)
    case .attachment(let attachment)?: typed.data = try JSONValue.members(of: attachment)
    case .kept(_, let data)?: typed.data = data
    }
    return typed
}
