import Foundation
import Wire

/// The Blobs one Outbox row or cached annotation_layer row names (#17).
struct InkBlobs: Sendable, Hashable {
    /// The drawing and the strokes: they are the handwriting, so nothing goes without them.
    var payload: Set<String> = []
    /// The PDF written on. The Hub mostly has it, and asks for it only after a restore from a backup older than it.
    var target: String?

    init(_ revision: LayerRevision) {
        payload = [revision.drawingBlob, revision.strokesBlob]
        target = revision.targetBlobSHA256
    }

    init(_ layer: AnnotationLayer) {
        payload = [layer.drawingBlob, layer.strokesBlob]
    }
}

extension OutboxRow {
    var isInk: Bool {
        entity == EntityName.annotationLayer.rawValue
    }

    /// The layer.save this row holds; nil for any other row, and for one whose body this build cannot read.
    var savedLayer: SaveLayer? {
        guard op == layerSave, case .saveLayer(let save)? = try? jsonValue(Mutation.self, from: body) else { return nil }
        return save
    }

    var isOnItsWayOrKept: Bool {
        unsentStates.contains { $0.column == state } || keptAsSentStates.contains { $0.column == state }
    }
}

let layerSave = "layer.save"

extension StoreDatabase {
    /// The Blobs the Hub needs before it can take the Mutation of row: a capture.commit's files, and a layer.save's
    /// drawing and strokes, with the PDF once the Hub asked for it, which is when it has a transfer row.
    func blobsNamed(by row: OutboxRow) throws -> Set<String> {
        if row.op == "capture.commit" {
            return Set(try attachments(captureID: row.entityID).map(\.sha256))
        }
        guard let save = row.savedLayer else { return [] }
        let ink = InkBlobs(save.layer)
        guard let target = ink.target, try blob(sha256: target) != nil else { return ink.payload }
        return ink.payload.union([target])
    }

    /// Every Blob the handwriting on this device is made of: the drawing and strokes of each layer.save in the Outbox, a
    /// refused one too, and of each cached layer, and the PDF of each save on its way or kept as sent.
    func inkBlobs() throws -> Set<String> {
        var named = try inkTargets()
        for row in try inkRows() {
            if let save = row.savedLayer { named.formUnion(InkBlobs(save.layer).payload) }
        }
        for row in try cachedRows(entity: EntityName.annotationLayer.rawValue) {
            if let layer = try? jsonValue(AnnotationLayer.self, from: row.data) {
                named.formUnion(InkBlobs(layer).payload)
            } else {
                named.formUnion(SyncStore.sha256s(in: row.data))
            }
        }
        return named
    }

    /// The PDFs a restored Hub may ask this device for: those of the saves on their way or kept as sent.
    func inkTargets() throws -> Set<String> {
        Set(try inkRows().filter(\.isOnItsWayOrKept).compactMap { $0.savedLayer?.layer.targetBlobSHA256 })
    }

    func inkRows() throws -> [OutboxRow] {
        try outboxRows(entity: EntityName.annotationLayer.rawValue)
    }

    /// Whether a layer.save still to go names sha256.
    func inkStillNeeds(sha256: String) throws -> Bool {
        try inkRows().contains { row in
            guard unsentStates.contains(where: { $0.column == row.state }), let save = row.savedLayer else { return false }
            let ink = InkBlobs(save.layer)
            return ink.payload.contains(sha256) || ink.target == sha256
        }
    }
}

/// Where this device has the bytes of a Blob it may have to upload: its own originals, and for a PDF written on also the
/// copies fetched from the Hub.
struct Originals {
    let files: BlobFiles
    let copies: HubCopies

    func has(_ sha256: String) -> Bool {
        files.has(sha256) || copies.holds(sha256)
    }

    func file(_ sha256: String) -> URL {
        files.has(sha256) || !copies.holds(sha256) ? files.file(sha256) : copies.file(sha256)
    }

    func size(_ sha256: String) -> Int64 {
        files.has(sha256) || !copies.holds(sha256) ? files.size(sha256) : copies.size(sha256)
    }

    /// Whether a copy is here that still holds the bytes of sha256; one that does not goes.
    func verifyOrDrop(_ sha256: String) throws -> Bool {
        if try files.verify(sha256) { return true }
        try files.drop(sha256)
        return try copies.verifyOrDrop(sha256)
    }
}
