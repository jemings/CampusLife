import Foundation
import Wire

/// The write seam of handwriting (#17, D42): what this device writes on a page goes through here into the Outbox, and what
/// a page shows is the Hub's layers with this device's unanswered Mutations laid over them. It knows strokes.v1 and files,
/// and nothing of PencilKit. wrote runs after each call that queued a Mutation.
///
/// Per page at most one save waits for its answer; what the user writes meanwhile is one held save, each new one taking the
/// place of the one before. A save is never changed once it may have been sent: another Mutation takes its place.
public final class Handwriting: @unchecked Sendable {
    /// A layer as a page draws it.
    public struct Layer: Sendable, Hashable, Identifiable {
        public let id: String
        public let page: InkPage
        public let drawing: String
        public let strokes: String
        /// Whether this device wrote it, and goes on in it. What it wrote before it was paired again is another Device's.
        public let isOwn: Bool
        /// The layer this one was written beside without either knowing of the other; the user is asked which to keep.
        public let conflictOf: String?
    }

    /// Where the editing canvas goes on: a layer, and the strokes the drawing in the canvas was made from.
    public struct Canvas: Sendable, Hashable {
        public let layerID: String
        public let strokes: String
    }

    /// A save the Hub refused, as the page and "확인 필요" show it. It stays until the user saves it again or drops it.
    public struct Refused: Sendable, Hashable, Identifiable {
        public let seq: Int64
        public let page: InkPage
        public let drawing: String
        public let strokes: String
        public let refusal: Rejection
        public let answeredAtMs: Int64?

        public var id: Int64 { seq }

        /// Why, in the user's words.
        public var text: String {
            switch refusal {
            case .reason(.linkTargetMissing), .reason(.deleted):
                "Hub가 이 필기를 받지 않았습니다. 필기한 PDF가 Hub에서 완전히 지워졌습니다. 필기는 이 기기에만 있습니다."
            case .blobs, .unanswered:
                "Hub가 이 필기를 받지 못했습니다. 필기한 PDF나 필기 파일이 이 기기에 없습니다. 필기는 이 기기에만 있습니다."
            default:
                "Hub가 이 필기를 받지 않았습니다. \(refusal.text) 필기는 이 기기에만 있습니다."
            }
        }
    }

    public struct Shown: Sendable, Hashable {
        /// In the order of their ids, which nothing but the drawing order depends on.
        public let layers: [Layer]
        /// Where this device goes on; nil when it has written nothing here.
        public let canvas: Canvas?
        /// The refused handwriting of the page, the latest first. It is in no layer.
        public let refused: [Refused]

        /// The layers that wait for the user to choose, each beside the one it conflicts with.
        public var conflicts: [(sibling: Layer, original: Layer)] {
            layers.compactMap { sibling in
                layers.first { $0.id == sibling.conflictOf }.map { (sibling, $0) }
            }
        }
    }

    /// The layer holds what this app does not know, as a newer one wrote it: it is drawn, and not written on.
    public struct NewerThanThisApp: Error, Sendable, Hashable {}

    private let db: StoreDatabase
    private let files: BlobFiles
    private let copies: HubCopies
    private let gate: any StoreGate
    private let deviceID: () -> String?
    private let wrote: () -> Void

    /// gate: what holds the store between passes; deviceID: the Device this one is paired as.
    public init(
        db: StoreDatabase, files: BlobFiles, copies: HubCopies, gate: any StoreGate = Ungated(),
        deviceID: @escaping () -> String?, wrote: @escaping () -> Void = {}
    ) {
        self.db = db
        self.files = files
        self.copies = copies
        self.gate = gate
        self.deviceID = deviceID
        self.wrote = wrote
    }

    // MARK: what a page shows

    public func shown(on page: InkPage) throws -> Shown {
        try gate.betweenPasses { try db.inTransaction { try read(page) } }
    }

    /// The file of a layer's drawing or strokes; nil when it has to be fetched first.
    public func file(_ sha256: String) -> URL? {
        files.has(sha256) ? files.file(sha256) : copies.copy(sha256)
    }

    // MARK: writing

    /// Keeps what the canvas holds and queues it. canvas is where it went on, as shown gave it or the save before; nil for
    /// the first handwriting of this device on the page. Returns where it goes on now; nil when nothing was written yet.
    /// The files are on the disk, and the Mutation in the Outbox, before this returns.
    @discardableResult
    public func save(_ strokes: Strokes, drawing: Data, on page: InkPage, from canvas: Canvas?) throws -> Canvas? {
        let copy = try files.copyIn(InputStream(data: try strokes.written()))
        defer { files.discard(copy) }
        if canvas == nil && !strokes.strokes.contains(where: { !$0.points.isEmpty }) { return nil }
        if copy.kept.sha256 == canvas?.strokes { return canvas }
        let drawn = try files.copyIn(InputStream(data: drawing))
        defer { files.discard(drawn) }
        let now = try gate.betweenPasses {
            try files.place([copy, drawn])
            try copies.hold(page.target)
            let (now, dropped) = try db.inTransaction { try queue(copy.kept, drawn.kept, on: page, from: canvas) }
            drop(dropped)
            return now
        }
        wrote()
        return now
    }

    /// Goes on in another Device's layer: the Hub copies it to a new one of this Device's, and the original is drawn no
    /// more. drawing and strokes are its files, fetched for this. The copy is kept as the user saw it too, beside the
    /// adopt: a restored Hub may hold only an older look of the original (HARNESS "앱이 지킬 것").
    public func adopt(_ source: Layer, drawing: URL, strokes: URL) throws -> Canvas {
        guard try mutated || Strokes.isWhollyKnown(try Data(contentsOf: strokes)) else { throw NewerThanThisApp() }
        let copy = try copyIn(source, drawing: drawing, strokes: strokes)
        defer { copy.forEach(files.discard) }
        let canvas = Canvas(layerID: newID(), strokes: source.strokes)
        try gate.betweenPasses {
            guard try db.inTransaction({ try read(source.page) }).layers.contains(source), !source.isOwn else {
                throw StoreError.gone("the layer \(source.id) is not shown as another Device's")
            }
            try files.place(copy)
            try copies.hold(source.page.target)
            try db.inTransaction {
                try nameBlobs(of: copy.map(\.kept), state: .stored)
                let adopt = AdoptLayer(mutationID: newID(), sourceID: source.id, id: canvas.layerID)
                try db.enqueue(.adoptLayer(adopt), state: .pending)
                try db.enqueue(.saveLayer(asSeen(source, id: canvas.layerID)), state: .settled)
            }
        }
        wrote()
        return canvas
    }

    /// Keeps the files of a layer of this Device's that were fetched to go on in it, as the copy an adopt made on the Hub
    /// from strokes this device had not seen. Such a copy is from now on the one the user saw.
    public func goOn(in layer: Layer, drawing: URL, strokes: URL) throws -> Canvas {
        guard Strokes.isWhollyKnown(try Data(contentsOf: strokes)) else { throw NewerThanThisApp() }
        let copy = try copyIn(layer, drawing: drawing, strokes: strokes)
        defer { copy.forEach(files.discard) }
        try gate.betweenPasses {
            try files.place(copy)
            try db.inTransaction {
                let rows = try db.inkRows().filter { $0.entityID == layer.id }
                guard let adopt = rows.first(where: { $0.op == layerAdopt && $0.isIn(keptAsSentStates) }),
                      !rows.contains(where: { $0.savedLayer?.layer.strokesBlob == layer.strokes })
                else { return }
                try nameBlobs(of: copy.map(\.kept), state: .stored)
                for row in rows where row.savedLayer?.isCopyAsSeen == true && (mutated || row.result == nil) && row.isIn([.settled]) {
                    try db.removeOutbox(seq: row.seq)
                }
                let seen = asSeen(layer, id: layer.id)
                try db.enqueue(.saveLayer(seen), state: .settled)
                if let answered = adopt.answeredAtMs, let row = try db.outbox(mutationID: seen.mutationID) {
                    try db.setAnswered(seq: row.seq, at: answered)
                }
            }
        }
        return Canvas(layerID: layer.id, strokes: layer.strokes)
    }

    /// The user's choice between a sibling and the layer it was written beside, both as the page showed them. The Hub
    /// changes nothing when either changed since, and the page asks again.
    public func resolve(_ sibling: Layer, _ original: Layer, keep: LayerKept) throws {
        try gate.betweenPasses {
            try db.inTransaction {
                let resolve = ResolveLayer(
                    mutationID: newID(), siblingID: sibling.id, siblingStrokes: sibling.strokes,
                    originalID: original.id, originalStrokes: original.strokes, keep: keep
                )
                try db.enqueue(.resolveLayer(resolve), state: .pending)
            }
        }
        wrote()
    }

    // MARK: refused handwriting

    /// Every refused save, the latest answer first. Of saves made one from another only the last is told of: it holds what
    /// the ones before did, but for what the user erased.
    public func refused() throws -> [Refused] {
        try gate.betweenPasses { try db.inTransaction { try refusedRows().compactMap(Self.refused) } }
    }

    /// Queues refused handwriting again as a new layer, so the Hub judges it as if never seen, and returns where the canvas
    /// goes on. nil when it is refused no more.
    @discardableResult
    public func saveAgain(_ seq: Int64) throws -> Canvas? {
        let canvas = try gate.betweenPasses {
            try db.inTransaction { () -> Canvas? in
                guard let row = try refusedRows().first(where: { $0.seq == seq }), let save = row.savedLayer else { return nil }
                let blobs = try InkBlobs(save.layer).payload.map { sha256 in
                    guard files.has(sha256) else { throw StoreError.gone("the file \(sha256) of the handwriting is gone") }
                    return BlobFiles.Kept(sha256: sha256, size: files.size(sha256))
                }
                try removeRefused(row, save)
                try nameBlobs(of: blobs, state: .stored)
                var layer = save.layer
                if !mutated { layer.id = newID() }
                try db.enqueue(.saveLayer(SaveLayer(mutationID: newID(), layer: layer, baseStrokes: nil)), state: .held)
                try db.settleHeld()
                return Canvas(layerID: layer.id, strokes: layer.strokesBlob)
            }
        }
        if canvas != nil { wrote() }
        return canvas
    }

    /// Drops refused handwriting for good, with its files. False when it is refused no more.
    @discardableResult
    public func discard(_ seq: Int64) throws -> Bool {
        try gate.betweenPasses {
            let named = try db.inTransaction { () -> Set<String>? in
                guard let row = try refusedRows().first(where: { $0.seq == seq }), let save = row.savedLayer else { return nil }
                return try removeRefused(row, save)
            }
            guard let named else { return false }
            drop(named)
            return true
        }
    }

    // MARK: rows

    private func read(_ page: InkPage) throws -> Shown {
        let device = deviceID()
        var layers: [String: Layer] = [:]
        for layer in try db.cachedLayers() where InkPage(layer) == page && layer.adoptedBy == nil {
            layers[layer.id] = Layer(
                id: layer.id, page: page, drawing: layer.drawingBlob, strokes: layer.strokesBlob,
                isOwn: layer.authorDeviceID == device, conflictOf: layer.conflictOf
            )
        }
        let rows = try db.inkRows()
        let copies = Dictionary(
            rows.compactMap { row in row.savedLayer.flatMap { $0.isCopyAsSeen ? ($0.layer.id, $0.layer) : nil } },
            uniquingKeysWith: { _, last in last }
        )
        var last = rows.last { row in
            row.isIn(keptAsSentStates) && copies[row.entityID].map { InkPage($0) == page } ?? (row.savedLayer.map { InkPage($0.layer) == page } == true)
        }?.entityID
        func lay(_ revision: LayerRevision, conflictOf: String?) {
            layers[revision.id] = Layer(
                id: revision.id, page: page, drawing: revision.drawingBlob, strokes: revision.strokesBlob, isOwn: true,
                conflictOf: conflictOf
            )
            last = revision.id
        }
        for row in rows where row.isIn(overlaidStates) {
            switch try? jsonValue(Mutation.self, from: row.body) {
            case .saveLayer(let save) where InkPage(save.layer) == page:
                if save.isCopyAsSeen && layers[save.layer.id] != nil { continue }
                lay(save.layer, conflictOf: layers[save.layer.id]?.conflictOf)
            case .adoptLayer(let adopt):
                guard let copy = copies[adopt.id], InkPage(copy) == page else { continue }
                let source = layers.removeValue(forKey: adopt.sourceID)
                if layers[adopt.id] == nil { lay(copy, conflictOf: source?.conflictOf) }
            case .resolveLayer(let resolve):
                guard let sibling = layers[resolve.siblingID], let original = layers[resolve.originalID],
                      sibling.strokes == resolve.siblingStrokes, original.strokes == resolve.originalStrokes
                else { continue }
                let kept = resolve.keep == .original ? original : sibling
                layers[kept.id] = Layer(
                    id: kept.id, page: page, drawing: kept.drawing, strokes: kept.strokes, isOwn: kept.isOwn, conflictOf: nil
                )
                if resolve.keep != .both { layers[resolve.keep == .original ? sibling.id : original.id] = nil }
            default:
                continue
            }
        }
        let drawn = layers.values.sorted { $0.id < $1.id }
        let own = drawn.filter(\.isOwn)
        let goesOn = own.first { $0.id == last } ?? own.first { $0.conflictOf == nil } ?? own.first
        return Shown(
            layers: drawn, canvas: goesOn.map { Canvas(layerID: $0.id, strokes: $0.strokes) },
            refused: try refusedRows().compactMap(Self.refused).filter { $0.page == page }
        )
    }

    /// Queues the save of the canvas, and returns where it goes on and the Blobs of the save it took the place of.
    private func queue(
        _ strokes: BlobFiles.Kept, _ drawing: BlobFiles.Kept, on page: InkPage, from canvas: Canvas?
    ) throws -> (Canvas, Set<String>) {
        try nameBlobs(of: [strokes, drawing], state: .waiting)
        let waiting = try db.inkRows().last { row in
            row.isIn(overlaidStates) && row.savedLayer.map { InkPage($0.layer) == page } == true
        }
        if let waiting, let before = waiting.savedLayer, waiting.isIn([.held]), waiting.answeredAtMs == nil, !before.isCopyAsSeen,
           let canvas, before.layer.id == canvas.layerID, mutated || before.layer.strokesBlob == canvas.strokes {
            if !mutated, before.baseStrokes == strokes.sha256 {
                try db.removeOutbox(seq: waiting.seq)
            } else {
                let save = SaveLayer(
                    mutationID: mutated ? before.mutationID : newID(), layer: revision(canvas.layerID, page, drawing, strokes), baseStrokes: before.baseStrokes
                )
                try db.replaceOutbox(seq: waiting.seq, mutationID: save.mutationID, body: try jsonText(Mutation.saveLayer(save)), state: .held)
            }
            try db.settleHeld()
            return (Canvas(layerID: canvas.layerID, strokes: strokes.sha256), InkBlobs(before.layer).payload)
        }
        let layerID = try canvas.map { try waiting == nil && !isOnItsWay($0) ? holder(of: $0, on: page) : $0.layerID } ?? newID()
        let save = SaveLayer(
            mutationID: newID(), layer: revision(layerID, page, drawing, strokes), baseStrokes: canvas?.strokes
        )
        try db.enqueue(.saveLayer(save), state: .held)
        try db.settleHeld()
        return (Canvas(layerID: layerID, strokes: strokes.sha256), [])
    }

    /// Whether the layer of canvas is made by a Mutation the feed has not told of yet, as a layer.adopt.
    private func isOnItsWay(_ canvas: Canvas) throws -> Bool {
        try db.inkRows().contains { $0.isIn(overlaidStates) && $0.entityID == canvas.layerID }
    }

    /// The layer of this Device's that holds the strokes of canvas now that the feed was read: a sibling, when the save of
    /// them became one. The layer of canvas when none does; the Hub then finds where the save belongs.
    private func holder(of canvas: Canvas, on page: InkPage) throws -> String {
        let device = deviceID()
        let same = try db.cachedLayers().filter {
            InkPage($0) == page && $0.adoptedBy == nil && $0.authorDeviceID == device && $0.strokesBlob == canvas.strokes
        }.map(\.id)
        return mutated || same.contains(canvas.layerID) ? canvas.layerID : same.min() ?? canvas.layerID
    }

    private func revision(_ id: String, _ page: InkPage, _ drawing: BlobFiles.Kept, _ strokes: BlobFiles.Kept) -> LayerRevision {
        LayerRevision(
            id: id, targetBlobSHA256: page.target, pageNumber: page.number, drawingBlob: drawing.sha256, strokesBlob: strokes.sha256
        )
    }

    private func asSeen(_ layer: Layer, id: String) -> SaveLayer {
        SaveLayer(
            mutationID: newID(),
            layer: LayerRevision(
                id: id, targetBlobSHA256: layer.page.target, pageNumber: layer.page.number, drawingBlob: layer.drawing,
                strokesBlob: layer.strokes
            ),
            baseStrokes: layer.strokes
        )
    }

    private func nameBlobs(of kept: [BlobFiles.Kept], state: TransferState) throws {
        for blob in kept {
            try db.addBlobIfAbsent(sha256: blob.sha256, size: blob.size, state: state)
        }
    }

    /// The refused saves the user is told of, the latest answer first.
    private func refusedRows() throws -> [OutboxRow] {
        let superseded = try db.supersededInk()
        return try db.inkRows()
            .filter { $0.isIn([.rejected]) && $0.savedLayer != nil && !superseded.contains($0.seq) }
            .sorted { ($0.answeredAtMs ?? .min, $0.seq) > ($1.answeredAtMs ?? .min, $1.seq) }
    }

    private static func refused(_ row: OutboxRow) -> Refused? {
        row.savedLayer.map { save in
            Refused(
                seq: row.seq, page: InkPage(save.layer), drawing: save.layer.drawingBlob, strokes: save.layer.strokesBlob,
                refusal: Rejection.of(result: row.result), answeredAtMs: row.answeredAtMs
            )
        }
    }

    /// Removes the refused save with those it was made from, and returns the Blobs of them all.
    @discardableResult
    private func removeRefused(_ row: OutboxRow, _ save: SaveLayer) throws -> Set<String> {
        let before = try db.inkRows()
        try db.removeRefusedSave(row, save)
        let left = Set(try db.inkRows().map(\.seq))
        return before.filter { !left.contains($0.seq) }.reduce(into: []) { blobs, gone in
            if let save = gone.savedLayer { blobs.formUnion(InkBlobs(save.layer).payload) }
        }
    }

    // MARK: files

    private func copyIn(_ layer: Layer, drawing: URL, strokes: URL) throws -> [BlobFiles.Copy] {
        var copied: [BlobFiles.Copy] = []
        do {
            for (file, sha256) in [(drawing, layer.drawing), (strokes, layer.strokes)] {
                guard let source = InputStream(url: file) else { throw StoreError.gone("no file \(file.path)") }
                copied.append(try files.copyIn(source))
                guard mutated || copied.last?.kept.sha256 == sha256 else { throw StoreError.refused("\(file.path) is not \(sha256)") }
            }
        } catch {
            copied.forEach(files.discard)
            throw error
        }
        return copied
    }

    /// Drops the files of blobs that nothing here names any more. One that stays, as its delete failed, goes with
    /// LocalCleanup.sweepUnnamed.
    private func drop(_ blobs: Set<String>) {
        for sha256 in blobs {
            guard (try? db.attachmentNames(sha256: sha256)) == false else { continue }
            try? db.removeBlob(sha256: sha256)
            try? files.drop(sha256)
        }
    }
}
