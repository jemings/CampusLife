import Foundation
import Wire

/// Takes the handwriting written (WrittenInk) into the Outbox. Its caller holds the store.
struct InkQueue {
    let db: StoreDatabase
    let files: BlobFiles
    let copies: HubCopies

    /// Queues what waits, in the order it was written, each one once wherever the process dies: its files are linked in
    /// place, one transaction queues it, and only then its folder goes. Returns where each canvas goes on, by the
    /// mutation_id of its note. One that fails stops it, as those after it may build on it; all of them stay.
    @discardableResult
    func take() throws -> [String: Handwriting.Canvas] {
        try files.written.locked {
            var canvases: [String: Handwriting.Canvas] = [:]
            for entry in try files.written.entries() {
                let note = entry.note
                var dropped: Set<String> = []
                if let canvas = try db.inTransaction({ try taken(note) }) {
                    canvases[note.mutationID] = canvas
                } else {
                    let linked = try note.sizes.map { try files.link(files.written.file($0.key, of: entry), sha256: $0.key, size: $0.value) }
                    defer { linked.forEach(files.discard) }
                    try files.place(linked)
                    try copies.hold(note.page.target)
                    (canvases[note.mutationID], dropped) = try db.inTransaction { try queue(note) }
                }
                try files.written.remove(entry)
                drop(dropped)
            }
            return canvases
        }
    }

    /// Where the canvas of note goes on when there is nothing to queue: the process died with its Mutation in the Outbox and
    /// its folder still here, or the layer it was written on in holds its strokes already, as after an undo that took a save
    /// back. That another layer holds the same strokes, as two wholly erased ones do, says nothing of this one.
    private func taken(_ note: WrittenInk.Note) throws -> Handwriting.Canvas? {
        if let row = try db.outbox(mutationID: note.mutationID) {
            return Handwriting.Canvas(layerID: row.entityID, strokes: note.save.layer.strokesBlob)
        }
        guard let canvas = note.canvas else { return nil }
        let id = try db.holder(of: canvas, on: note.page, device: note.deviceID)
        return try db.shownInk(on: note.page, device: note.deviceID).layers
            .first { $0.id == id && $0.isOwn && $0.strokes == note.save.layer.strokesBlob }
            .map { Handwriting.Canvas(layerID: $0.id, strokes: $0.strokes) }
    }

    /// Queues note, and returns where its canvas goes on and the Blobs of the save it took the place of.
    private func queue(_ note: WrittenInk.Note) throws -> (Handwriting.Canvas, Set<String>) {
        var layer = note.save.layer
        if let adopt = note.adopt {
            try nameBlobs(of: note, state: .stored)
            try db.enqueue(.adoptLayer(adopt), state: .pending)
            // a Hub restored since may hold only an older look of the original
            let seen = try db.meta()?.epoch == note.epoch ? TransferState.settled : .settled.after(.copyMayDiffer)
            try db.enqueue(.saveLayer(note.save), state: seen)
            return (Handwriting.Canvas(layerID: layer.id, strokes: layer.strokesBlob), [])
        }
        try nameBlobs(of: note, state: .waiting)
        let page = note.page
        if let canvas = note.canvas { layer.id = try db.holder(of: canvas, on: page, device: note.deviceID) }
        let now = Handwriting.Canvas(layerID: layer.id, strokes: layer.strokesBlob)
        let waiting = try db.inkRows(in: overlaidStates).last { row in
            row.savedLayer.map { InkPage($0.layer) == page } == true
        }
        if let waiting, let before = waiting.savedLayer, waiting.isIn([.held]), waiting.answeredAtMs == nil, !before.isCopyAsSeen,
           before.layer.id == layer.id, before.layer.strokesBlob == note.save.baseStrokes {
            if before.baseStrokes == layer.strokesBlob {
                try db.removeOutbox(seq: waiting.seq)
            } else {
                let save = SaveLayer(mutationID: note.mutationID, layer: layer, baseStrokes: before.baseStrokes)
                try db.replaceOutbox(seq: waiting.seq, mutationID: save.mutationID, body: try jsonText(Mutation.saveLayer(save)), state: .held)
            }
            try db.settleHeld()
            return (now, InkBlobs(before.layer).payload)
        }
        let save = SaveLayer(mutationID: note.mutationID, layer: layer, baseStrokes: note.save.baseStrokes)
        try db.enqueue(.saveLayer(save), state: .held)
        try db.settleHeld()
        return (now, [])
    }

    private func nameBlobs(of note: WrittenInk.Note, state: TransferState) throws {
        for (sha256, size) in note.sizes {
            try db.addBlobIfAbsent(sha256: sha256, size: size, state: state)
        }
    }

    /// Drops the files of blobs that nothing here names any more. One that stays, as its delete failed, goes with
    /// LocalCleanup.sweepUnnamed.
    func drop(_ blobs: Set<String>) {
        files.written.locked {
            guard let waiting = try? files.written.targets() else { return }
            for sha256 in blobs {
                guard (try? db.attachmentNames(sha256: sha256, waiting: waiting)) == false else { continue }
                try? db.removeBlob(sha256: sha256)
                try? files.drop(sha256)
            }
        }
    }
}
