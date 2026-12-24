import Foundation
import Wire

extension StoreDatabase {
    /// What a page shows: the Hub's layers with this device's unanswered Mutations laid over them, and over those what is
    /// written and not in the Outbox yet, as InkQueue will queue it.
    func shownInk(on page: InkPage, device: String?, written: [WrittenInk.Note] = []) throws -> Handwriting.Shown {
        typealias Layer = Handwriting.Layer
        var layers: [String: Layer] = [:]
        for layer in try cachedLayers(on: page) where layer.adoptedBy == nil {
            layers[layer.id] = Layer(
                id: layer.id, page: page, drawing: layer.drawingBlob, strokes: layer.strokesBlob,
                isOwn: layer.authorDeviceID == device, conflictOf: layer.conflictOf
            )
        }
        let rows = try inkRows(in: overlaidStates)
        let kept = try lastKeptSave(in: layers.values.filter(\.isOwn).map(\.id))
        let unsentCopy = rows.last { row in
            row.isIn(unsentStates) && row.savedLayer.map { $0.isCopyAsSeen && InkPage($0.layer) == page } == true
        }
        var last = [kept, unsentCopy].compactMap { $0 }.max { $0.seq < $1.seq }?.entityID
        func lay(_ revision: LayerRevision, conflictOf: String?) {
            layers[revision.id] = Layer(
                id: revision.id, page: page, drawing: revision.drawingBlob, strokes: revision.strokesBlob, isOwn: true,
                conflictOf: conflictOf
            )
            last = revision.id
        }
        let saves = rows.compactMap(\.savedLayer).filter { InkPage($0.layer) == page }
        /// As the Hub takes it: into the layer it names, or the one of its family that holds what it was made from, and else
        /// beside that layer, under its mutation_id.
        func lay(_ save: SaveLayer) throws {
            var layer = save.layer
            guard let now = layers[layer.id], now.isOwn, let base = save.baseStrokes, ![base, layer.strokesBlob].contains(now.strokes) else {
                if !save.isCopyAsSeen || layers[layer.id] == nil { lay(layer, conflictOf: layers[layer.id]?.conflictOf) }
                return
            }
            // the Hub has taken this one, and what was made from it since
            if let taken = saves.firstIndex(of: save), saves[taken...].contains(where: { $0.layer.strokesBlob == now.strokes }) { return }
            let isOfIts = try family(of: layer.id, on: page)
            if layers[save.mutationID] != nil {
                layer.id = save.mutationID
            } else if let same = layers.values.filter({ $0.isOwn && $0.strokes == base && isOfIts($0.id) }).map(\.id).min() {
                layer.id = same
            } else {
                layer.id = save.mutationID
                return lay(layer, conflictOf: now.conflictOf ?? now.id)
            }
            lay(layer, conflictOf: layers[layer.id]?.conflictOf)
        }
        func lay(_ adopt: AdoptLayer, _ copy: LayerRevision) {
            let source = layers.removeValue(forKey: adopt.sourceID)
            if layers[adopt.id] == nil { lay(copy, conflictOf: source?.conflictOf) }
        }
        for row in rows {
            switch try? jsonValue(Mutation.self, from: row.body) {
            case .saveLayer(let save) where InkPage(save.layer) == page:
                try lay(save)
            case .adoptLayer(let adopt):
                guard let copy = try copiesAsSeen(of: adopt.id).last?.savedLayer?.layer, InkPage(copy) == page else { continue }
                lay(adopt, copy)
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
        for note in written where note.page == page {
            // queued already, as when the process died before it removed the folder
            if try outbox(mutationID: note.mutationID) != nil { continue }
            if let adopt = note.adopt {
                lay(adopt, note.save.layer)
            } else {
                var save = note.save
                if let canvas = note.canvas {
                    let isOfIts = try family(of: canvas.layerID, on: page)
                    let same = layers.values.filter { $0.isOwn && $0.strokes == canvas.strokes && isOfIts($0.id) }.map(\.id)
                    save.layer.id = try same.contains(canvas.layerID)
                        ? canvas.layerID : same.min() ?? holder(of: canvas, on: page, device: device)
                }
                try lay(save)
            }
        }
        let drawn = layers.values.sorted { $0.id < $1.id }
        let own = drawn.filter(\.isOwn)
        let goesOn = own.first { $0.id == last } ?? own.first { $0.conflictOf == nil } ?? own.first
        return Handwriting.Shown(
            layers: drawn, canvas: goesOn.map { Handwriting.Canvas(layerID: $0.id, strokes: $0.strokes) },
            refused: try refusedInk(written: written).filter { $0.page == page }
        )
    }

    /// Whether a layer is the one of id or a sibling of it, as the Hub goes on in no other: one the feed leads to the same
    /// root, or one a save of id made, which a layer.resolve may have parted from it since.
    private func family(of id: String, on page: InkPage) throws -> (String) -> Bool {
        let layers = Dictionary(try cachedLayers(on: page).map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
        let made = Set(try inkRows(of: id).map(\.mutationID))
        func root(of id: String) -> String {
            var root = id, passed: Set<String> = []
            while passed.insert(root).inserted, let onward = layers[root].flatMap({ $0.adoptedBy ?? $0.conflictOf }) { root = onward }
            return root
        }
        return { $0 == id || made.contains($0) || root(of: $0) == root(of: id) }
    }

    /// The layer of this Device's that the strokes of canvas are in now: canvas's, or a sibling when the save of them became
    /// one. The layer of canvas when none is known; the Hub then finds where the save belongs.
    func holder(of canvas: Handwriting.Canvas, on page: InkPage, device: String?) throws -> String {
        let rows = try inkRows(in: overlaidStates)
        let isOfIts = try family(of: canvas.layerID, on: page)
        let saves = rows.compactMap(\.savedLayer).filter { InkPage($0.layer) == page && isOfIts($0.layer.id) }
        let holding = saves.filter { $0.layer.strokesBlob == canvas.strokes }.map(\.layer.id)
        if holding.contains(canvas.layerID) { return canvas.layerID }
        if let last = holding.last { return last }
        // the feed has not told yet of what these make
        if !saves.isEmpty || rows.contains(where: { $0.entityID == canvas.layerID }) { return canvas.layerID }
        let same = try cachedLayers(on: page).filter {
            $0.adoptedBy == nil && $0.authorDeviceID == device && $0.strokesBlob == canvas.strokes && isOfIts($0.id)
        }.map(\.id)
        return same.contains(canvas.layerID) ? canvas.layerID : same.min() ?? canvas.layerID
    }

    /// The rows of the refused saves the user is told of, the latest answer first: none that a later save, queued or only
    /// written, was made from.
    func refusedInkRows(written: [WrittenInk.Note] = []) throws -> [OutboxRow] {
        let refused = try inkRows(in: [.rejected])
        if refused.isEmpty { return [] }
        let superseded = try supersededInk()
        return refused
            .filter { row in
                guard let layer = row.savedLayer?.layer, !superseded.contains(row.seq) else { return false }
                return !written.contains { $0.canvas == Handwriting.Canvas(layerID: layer.id, strokes: layer.strokesBlob) }
            }
            .sorted { ($0.answeredAtMs ?? .min, $0.seq) > ($1.answeredAtMs ?? .min, $1.seq) }
    }

    func refusedInk(written: [WrittenInk.Note]) throws -> [Handwriting.Refused] {
        try refusedInkRows(written: written).compactMap { row in
            try row.savedLayer.map { save in
                Handwriting.Refused(
                    seq: row.seq, refusalID: try refusalID(of: row), page: InkPage(save.layer), drawing: save.layer.drawingBlob,
                    strokes: save.layer.strokesBlob, refusal: Rejection.of(result: row.result), answeredAtMs: row.answeredAtMs, lacksFiles: false,
                    isSavable: true, takesPDF: false
                )
            }
        }
    }
}
