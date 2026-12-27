import Foundation
import Wire

/// An unanswered act on a page, as the Hub will be sent it.
enum InkStep {
    /// A held one was never sent, so the next save may take its place. isNew: it is not in the Outbox yet, so not sent either.
    case save(SaveLayer, state: TransferState, isNew: Bool)
    /// With the copy as seen.
    case adopt(AdoptLayer, LayerRevision)
    case resolve(ResolveLayer)

    var save: SaveLayer? {
        if case .save(let save, _, _) = self { save } else { nil }
    }
}

extension StoreDatabase {
    /// What a page shows: the Hub's layers with this device's unanswered Mutations laid over them.
    /// picked: the layer the user has the canvas go on in (Handwriting.pick), instead of the one written last.
    func shownInk(
        on page: InkPage, device: String?, written: [WrittenInk.Note] = [], picked: Handwriting.Layer? = nil
    ) throws -> Handwriting.Shown {
        let steps = try inkSteps(on: page, device: device, written: written)
        let (drawn, last, beside) = try laid(steps, on: page, device: device)
        let own = drawn.filter(\.isOwn)
        let goesOn = own.first { $0.id == picked?.id && $0.strokes == picked?.strokes } ?? own.first { $0.id == last } ?? own.first { $0.conflictOf == nil } ?? own.first
        return Handwriting.Shown(
            layers: drawn, canvas: goesOn.map { Handwriting.Canvas(layerID: beside[$0.id] ?? $0.id, strokes: $0.strokes) },
            own: goesOn?.id,
            refused: try refusedInk(written: written).filter { $0.page == page }, isAhead: steps.contains { $0.save != nil }
        )
    }

    /// The layers of page with steps laid over the feed, the id of the one written last, and for each sibling the Hub has yet
    /// to make the layer its save names.
    private func laid(
        _ steps: [InkStep], on page: InkPage, device: String?
    ) throws -> (drawn: [Handwriting.Layer], last: String?, beside: [String: String]) {
        typealias Layer = Handwriting.Layer
        var layers: [String: Layer] = [:]
        /// Those a copy is drawn in place of, by the id of the copy.
        var adopted: [String: (Layer, by: String)] = [:]
        for cached in try cachedLayers(on: page) {
            let layer = Layer(
                id: cached.id, page: page, drawing: cached.drawingBlob, strokes: cached.strokesBlob,
                isOwn: cached.authorDeviceID == device, conflictOf: cached.conflictOf
            )
            if let copy = cached.adoptedBy { adopted[layer.id] = (layer, copy) } else { layers[layer.id] = layer }
        }
        /// The layer the Hub puts beside what comes for one that is adopted.
        func root(of id: String) -> String? {
            var root = id, passed: Set<String> = []
            while passed.insert(root).inserted, let copy = adopted[root]?.by { root = copy }
            return layers[root].map { $0.conflictOf ?? $0.id }
        }
        func moveSiblings(of id: String, to stays: String) {
            for sibling in layers.values where sibling.conflictOf == id { layers[sibling.id] = sibling.beside(stays) }
        }
        let kept = try lastKeptSave(in: layers.values.filter(\.isOwn).map(\.id))
        let unsentCopy = try inkRows(in: unsentStates).last { row in
            row.savedLayer.map { $0.isCopyAsSeen && InkPage($0.layer) == page } == true
        }
        var beside: [String: String] = [:]
        var last = [kept, unsentCopy].compactMap { $0 }.max { $0.seq < $1.seq }?.entityID
        func lay(_ revision: LayerRevision, conflictOf: String?) {
            layers[revision.id] = Layer(
                id: revision.id, page: page, drawing: revision.drawingBlob, strokes: revision.strokesBlob, isOwn: true,
                conflictOf: conflictOf
            )
            last = revision.id
        }
        /// The strokes a Hub that took save may have made of its layer, by the saves after it that may have been sent too.
        func made(of save: SaveLayer) -> Set<String> {
            let sent = steps.compactMap { step -> SaveLayer? in
                if case .save(let sent, let state, let isNew) = step, state != .held && !isNew { sent } else { nil }
            }
            // only what goes on from it: the open canvas may come back to strokes that were there before a late save
            return sent.drop { $0 != save }.filter { $0.layer.id == save.layer.id }.reduce(into: []) { made, next in
                if next == save || next.baseStrokes.map(made.contains) == true { made.insert(next.layer.strokesBlob) }
            }
        }
        /// As the Hub takes it: into the layer it names, or the one of its family that holds what it was made from, and else
        /// beside that layer, under its mutation_id.
        func lay(_ save: SaveLayer) throws {
            var layer = save.layer
            // One another Device goes on in is not changed any more, whatever its strokes.
            let gone = layers[layer.id] == nil ? adopted[layer.id].map { $0.0.beside(root(of: layer.id)) } : nil
            guard let now = layers[layer.id] ?? gone, now.isOwn, let base = save.baseStrokes, now.strokes != base || gone != nil else {
                if !save.isCopyAsSeen || layers[layer.id] == nil { lay(layer, conflictOf: layers[layer.id]?.conflictOf) }
                return
            }
            let isOfIts = try family(of: layer.id, on: page)
            if let same = layers.values.filter({ $0.isOwn && $0.strokes == base && isOfIts(beside[$0.id] ?? $0.id) }).map(\.id).min() {
                layer.id = same
            } else if made(of: save).contains(now.strokes) {
                last = layer.id
                return
            } else {
                beside[save.mutationID] = layer.id
                layer.id = save.mutationID
                return lay(layer, conflictOf: now.conflictOf ?? now.id)
            }
            lay(layer, conflictOf: layers[layer.id]?.conflictOf)
        }
        for step in steps {
            switch step {
            case .save(let save, _, _): try lay(save)
            case .adopt(let adopt, let copy):
                let source = layers.removeValue(forKey: adopt.sourceID)
                if layers[adopt.id] == nil { lay(copy, conflictOf: source == nil ? root(of: adopt.sourceID) : source?.conflictOf) }
                moveSiblings(of: adopt.sourceID, to: adopt.id)
            case .resolve(let resolve):
                guard let sibling = layers[resolve.siblingID], let original = layers[resolve.originalID],
                      sibling.conflictOf == original.id, sibling.strokes == resolve.siblingStrokes, original.strokes == resolve.originalStrokes
                else { continue }
                if resolve.keep != .original {
                    layers[sibling.id] = sibling.beside(nil)
                    beside[sibling.id] = nil
                }
                if resolve.keep == .both { continue }
                let (stays, lost) = resolve.keep == .original ? (original, sibling) : (sibling, original)
                layers[lost.id] = nil
                moveSiblings(of: lost.id, to: stays.id)
            }
        }
        return (layers.values.sorted { $0.id < $1.id }, last, beside)
    }

    /// Whether note has nothing to queue though no Mutation of it is here: what it was made from is gone and its strokes are
    /// there, as after an undo that took a save back. That they are there says nothing as long as something holds what it was
    /// made from: two layers may be wholly erased.
    func isTakenBack(_ note: WrittenInk.Note, after steps: [InkStep]) throws -> Bool {
        guard let canvas = note.canvas else { return false }
        let there = try laid(steps, on: note.page, device: note.deviceID).drawn.filter(\.isOwn).map(\.strokes)
        let answered = try inkRows(of: canvas.layerID).filter { !$0.isIn(overlaidStates) }.compactMap(\.savedLayer)
        return there.contains(note.save.layer.strokesBlob) && !there.contains(canvas.strokes)
            && !(answered + steps.compactMap(\.save)).contains { $0.layer.strokesBlob == canvas.strokes }
    }

    enum Joined {
        case apart
        case one(SaveLayer, insteadOf: SaveLayer)
        case takenBack(SaveLayer)
    }

    /// What save and the last one of its page are to the Hub when that one is still held: one save, or none when save goes
    /// back to what the last was made from, and a layer still holds that. at: where in steps the one save stands.
    func joined(_ save: SaveLayer, to steps: [InkStep], device: String?) throws -> (Joined, at: Int) {
        guard let index = steps.lastIndex(where: { $0.save != nil }), case .save(let last, .held, _) = steps[index],
              last.layer.id == save.layer.id, last.layer.strokesBlob == save.baseStrokes, !last.isCopyAsSeen,
              try !isCarried(last.layer.targetBlobSHA256, behind: last.mutationID)
        else { return (.apart, steps.count) }
        guard last.baseStrokes == save.layer.strokesBlob else {
            return (.one(SaveLayer(mutationID: save.mutationID, layer: save.layer, baseStrokes: last.baseStrokes), insteadOf: last), index)
        }
        var before = steps
        before.remove(at: index)
        let isThere = try laid(before, on: InkPage(save.layer), device: device).drawn.contains { $0.isOwn && $0.strokes == last.baseStrokes }
        return isThere ? (.takenBack(last), index) : (.apart, steps.count)
    }

    /// What is unanswered of page, in its order: the rows of the Outbox, and what is written and not in it yet as InkQueue
    /// will queue it. One thing differs: an adopt or a choice before it that has no answer is not counted here (isReady). Two
    /// saves written behind one, the first with files that are up already, may be two here, and InkQueue makes them one, or
    /// none when the second takes the first back. No stroke is lost by it and the page shows the same layers; isAhead alone may
    /// be true until they are queued.
    func inkSteps(on page: InkPage, device: String?, written: [WrittenInk.Note] = []) throws -> [InkStep] {
        var steps: [InkStep] = []
        for row in try inkRows(in: overlaidStates) {
            switch try? jsonValue(Mutation.self, from: row.body) {
            case .saveLayer(let save) where InkPage(save.layer) == page:
                let state = try TransferState.of(row.state)
                steps.append(.save(save, state: state == .held && row.answeredAtMs != nil ? .pending : state, isNew: false))
            case .adoptLayer(let adopt):
                guard let copy = try copiesAsSeen(of: adopt.id).last?.savedLayer?.layer, InkPage(copy) == page else { continue }
                steps.append(.adopt(adopt, copy))
            case .resolveLayer(let resolve): steps.append(.resolve(resolve))
            default: continue
            }
        }
        for note in written where note.page == page && note.isOfHubLeft != true {
            // queued already, as when the process died before it removed the folder
            if try outbox(mutationID: note.mutationID) != nil { continue }
            if let adopt = note.adopt {
                steps.append(.adopt(adopt, note.save.layer))
                continue
            }
            if try isTakenBack(note, after: steps) { continue }
            var save = note.save
            if let canvas = note.canvas {
                save.layer.id = try holder(of: canvas, on: page, device: device, saves: steps.compactMap(\.save))
            }
            let (joined, index) = try joined(save, to: steps, device: device)
            if case .apart = joined {} else { steps.remove(at: index) }
            if case .takenBack = joined { continue }
            if case .one(let both, _) = joined { save = both }
            let isReady = try steps[..<index].allSatisfy { if case .save(_, let state, _) = $0 { !unsentStates.contains(state) } else { true } }
                && note.sizes.keys.allSatisfy { try blob(sha256: $0)?.state == TransferState.stored.column }
            steps.insert(.save(save, state: isReady ? .pending : .held, isNew: true), at: index)
        }
        return steps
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
    /// saves: those of the page that are not answered yet, in the Outbox or not.
    func holder(of canvas: Handwriting.Canvas, on page: InkPage, device: String?, saves all: [SaveLayer]) throws -> String {
        let isOfIts = try family(of: canvas.layerID, on: page)
        let saves = all.filter { isOfIts($0.layer.id) }
        let holding = saves.filter { $0.layer.strokesBlob == canvas.strokes }.map(\.layer.id)
        if holding.contains(canvas.layerID) { return canvas.layerID }
        if let last = holding.last { return last }
        // the feed has not told yet of what these make
        if try !saves.isEmpty || inkRows(in: overlaidStates).contains(where: { $0.entityID == canvas.layerID }) { return canvas.layerID }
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
        var from: [Handwriting.Canvas] = []
        for page in Set(written.map(\.page)) {
            let saves = try inkSteps(on: page, device: written.first { $0.page == page }?.deviceID, written: written).compactMap(\.save)
            from += saves.compactMap { save in save.baseStrokes.map { Handwriting.Canvas(layerID: save.layer.id, strokes: $0) } }
        }
        let superseded = try supersededInk()
        return refused
            .filter { row in
                guard let layer = row.savedLayer?.layer, !superseded.contains(row.seq) else { return false }
                return !from.contains(Handwriting.Canvas(layerID: layer.id, strokes: layer.strokesBlob))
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
