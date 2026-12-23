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

    /// What the row reads or writes of a page's handwriting. Two rows that share a name are of one page, so the later waits
    /// for the earlier; a mutation_id is one too, as it names the sibling its save may have become.
    var inkNames: Set<String> {
        guard isInk else { return [] }
        switch try? jsonValue(Mutation.self, from: body) {
        case .saveLayer(let save): return [save.layer.id, save.mutationID, InkPage(save.layer).name]
        case .adoptLayer(let adopt): return [adopt.id, adopt.sourceID]
        case .resolveLayer(let resolve): return [resolve.siblingID, resolve.originalID]
        default: return [entityID]
        }
    }

    /// The layer.save this row holds; nil for any other row, and for one whose body this build cannot read.
    var savedLayer: SaveLayer? {
        guard op == layerSave, case .saveLayer(let save)? = try? jsonValue(Mutation.self, from: body) else { return nil }
        return save
    }

    var isOnItsWayOrKept: Bool {
        isIn(unsentStates) || isIn(keptAsSentStates)
    }

    func isIn(_ states: [TransferState]) -> Bool {
        states.contains { $0.column == state }
    }
}

extension SaveLayer {
    /// Whether this is the copy as seen, kept beside a layer.adopt: the copy's first look, made from itself. The user's own
    /// saves never have the strokes they were made from (Handwriting.save).
    var isCopyAsSeen: Bool {
        baseStrokes == layer.strokesBlob
    }
}

/// One page of a PDF.
public struct InkPage: Sendable, Hashable {
    /// The sha256 of the PDF.
    public let target: String
    /// Counted from 1.
    public let number: Int64

    public init(target: String, number: Int64) {
        self.target = target
        self.number = number
    }

    init(_ revision: LayerRevision) {
        self.init(target: revision.targetBlobSHA256, number: revision.pageNumber)
    }

    init(_ layer: AnnotationLayer) {
        self.init(target: layer.targetBlobSHA256, number: layer.pageNumber)
    }

    var name: String {
        "\(target)|\(number)"
    }
}

let layerSave = "layer.save"
let layerAdopt = "layer.adopt"
let layerResolve = "layer.resolve"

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

    func cachedLayers() throws -> [AnnotationLayer] {
        try cachedRows(entity: EntityName.annotationLayer.rawValue).compactMap { try? jsonValue(AnnotationLayer.self, from: $0.data) }
    }

    /// Whether a layer.save still to go names sha256.
    func inkStillNeeds(sha256: String) throws -> Bool {
        try inkRows().contains { row in
            guard row.isIn(unsentStates), let save = row.savedLayer else { return false }
            let ink = InkBlobs(save.layer)
            return ink.payload.contains(sha256) || ink.target == sha256
        }
    }

    // MARK: the order of a page

    /// The seqs of the handwriting that may not go now: held, of an op in withheld, or behind one that may not and is of the
    /// same page. Nothing else waits for them.
    func inkThatWaits(withholding withheld: Set<String>) throws -> Set<Int64> {
        var waits: Set<Int64> = []
        var ahead: Set<String> = []
        for row in try inkRows() where row.isIn(unsentStates) {
            let names = row.inkNames
            guard row.state == TransferState.held.column || withheld.contains(row.op) || !names.isDisjoint(with: ahead) else { continue }
            waits.insert(row.seq)
            ahead.formUnion(names)
        }
        return waits
    }

    // MARK: the copy as seen (HARNESS "앱이 지킬 것")

    /// The copies as seen of the layer id.
    func copiesAsSeen(of id: String) throws -> [OutboxRow] {
        try inkRows().filter { $0.entityID == id && $0.savedLayer?.isCopyAsSeen == true }
    }

    /// The Hub answered the layer.adopt of adopted. A Hub that remembers it holds the copy. One that made the copy anew,
    /// after a restore, may have copied an older look of the source than the user adopted, and one that refused made none:
    /// then the copy as seen goes, the refused adopt giving way to it, and the Hub judges it.
    func adoptAnswered(_ adopted: OutboxRow, refused: Bool, remembered: Bool) throws {
        let seen = try copiesAsSeen(of: adopted.entityID)
        for row in seen {
            let state = try TransferState.of(row.state)
            if refused {
                try move(seq: row.seq, to: state.after(.copyMayDiffer))
            } else if remembered && !mutated {
                try move(seq: row.seq, to: state.after(.copyIsThere))
            }
        }
        if refused {
            if !seen.isEmpty { try removeOutbox(seq: adopted.seq) }
        } else if let answered = try outbox(seq: adopted.seq)?.answeredAtMs {
            for row in seen { try setAnswered(seq: row.seq, at: answered) }
        }
    }

    // MARK: refused saves

    /// The refused saves that a later save, whatever its state, was made from: its strokes are theirs but for what the user
    /// erased since.
    func supersededInk() throws -> Set<Int64> {
        let saves = try inkRows().compactMap { row in row.savedLayer.map { (row, $0) } }
        return Set(saves.filter { row, save in
            row.state == TransferState.rejected.column
                && saves.contains { later, made in
                    !mutated && later.seq > row.seq && made.layer.id == save.layer.id && made.baseStrokes == save.layer.strokesBlob
                }
        }.map(\.0.seq))
    }

    /// Removes the refused save of row with those it was made from.
    func removeRefusedSave(_ row: OutboxRow, _ save: SaveLayer) throws {
        try removeOutbox(seq: row.seq)
        try removeRefusedInk(id: save.layer.id, before: row.seq, base: save.baseStrokes)
    }

    /// Removes the refused saves that the save made from base in the layer id goes back to, one after the other.
    func removeRefusedInk(id: String, before seq: Int64, base: String?) throws {
        var base = base, seq = seq
        while let from = base, let row = try inkRows().last(where: {
            $0.seq < seq && $0.state == TransferState.rejected.column && $0.entityID == id && $0.savedLayer?.layer.strokesBlob == from
        }) {
            try removeOutbox(seq: row.seq)
            (base, seq) = (row.savedLayer?.baseStrokes, row.seq)
        }
    }

    // MARK: what a whole feed tells

    /// Forgets the saves and adopts kept as sent of each page the feed has no layer of: a page that had one loses its last
    /// only to a purge of its PDF, and sent to a restored Hub again they would bring back what the user purged. A save still
    /// to go stays: the Hub answers it, and the user is told.
    func forgetPurgedInk() throws {
        let rows = try inkRows().filter { $0.state == TransferState.settled.column && $0.answeredAtMs != nil }
        if rows.isEmpty { return }
        let drawn = Set(try cachedRows(entity: EntityName.annotationLayer.rawValue).compactMap { row -> InkPage? in
            guard let data = try? jsonValue([String: JSONValue].self, from: row.data),
                  case .string(let target)? = data["target_blob_sha256"], case .integer(let number)? = data["page_number"]
            else { return nil }
            return InkPage(target: target, number: number)
        })
        var gone: Set<String> = []
        for row in rows {
            guard let save = row.savedLayer, !drawn.contains(InkPage(save.layer)) else { continue }
            gone.insert(save.layer.id)
            try removeOutbox(seq: row.seq)
        }
        for row in rows where row.op == layerAdopt && gone.contains(row.entityID) {
            try removeOutbox(seq: row.seq)
        }
    }

    /// Forgets the transfer of each Blob that no Capture holds and no handwriting here is made of, so that its file goes
    /// too (LocalCleanup.sweepUnnamed).
    func forgetUnnamedBlobs() throws {
        let unnamed = try blobsOfNoCapture()
        if unnamed.isEmpty { return }
        for sha256 in try unnamed.subtracting(inkBlobs()) {
            try removeBlob(sha256: sha256)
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
