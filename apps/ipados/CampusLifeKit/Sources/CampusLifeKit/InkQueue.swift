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

    /// Where the canvas of note goes on when there is nothing to queue, as when the process died with its Mutation in the
    /// Outbox and its folder still here.
    private func taken(_ note: WrittenInk.Note) throws -> Handwriting.Canvas? {
        let strokes = note.save.layer.strokesBlob
        if let row = try db.outbox(mutationID: note.mutationID) { return Handwriting.Canvas(layerID: row.entityID, strokes: strokes) }
        guard note.isOfHubLeft != true, let canvas = note.canvas,
              try db.isTakenBack(note, after: db.inkSteps(on: note.page, device: note.deviceID))
        else { return nil }
        return Handwriting.Canvas(layerID: try holder(of: canvas, note), strokes: strokes)
    }

    /// Queues note, and returns where its canvas goes on and the Blobs of the save it took the place of.
    private func queue(_ note: WrittenInk.Note) throws -> (Handwriting.Canvas, Set<String>) {
        var layer = note.save.layer
        if let adopt = note.adopt {
            try nameBlobs(of: note, state: .stored)
            try db.enqueue(.adoptLayer(adopt), state: .pending, editions: .on(note.page))
            // a Hub restored since may hold only an older look of the original
            let seen = try db.meta()?.epoch == note.epoch ? TransferState.settled : .settled.after(.copyMayDiffer)
            try db.enqueue(.saveLayer(note.save), state: seen)
            return (Handwriting.Canvas(layerID: layer.id, strokes: layer.strokesBlob), [])
        }
        if note.isOfHubLeft == true {
            try nameBlobs(of: note, state: .stored)
            try db.enqueue(
                .saveLayer(note.save), state: TransferState.pending.after(.unsendable), result: Rejection.keptAtMove(mutationID: note.mutationID)
            )
            return (Handwriting.Canvas(layerID: layer.id, strokes: layer.strokesBlob), [])
        }
        try nameBlobs(of: note, state: .waiting)
        let page = note.page
        if let canvas = note.canvas { layer.id = try holder(of: canvas, note) }
        let now = Handwriting.Canvas(layerID: layer.id, strokes: layer.strokesBlob)
        let save = SaveLayer(mutationID: note.mutationID, layer: layer, baseStrokes: note.save.baseStrokes)
        func seq(of last: SaveLayer) throws -> Int64 {
            guard let row = try db.outbox(mutationID: last.mutationID) else { throw StoreError.gone("no save \(last.mutationID)") }
            return row.seq
        }
        var dropped: Set<String> = []
        switch try db.joined(save, to: db.inkSteps(on: page, device: note.deviceID), device: note.deviceID).0 {
        case .apart:
            try db.enqueue(.saveLayer(save), state: .held)
        case .one(let both, insteadOf: let last):
            try db.replaceOutbox(seq: seq(of: last), mutationID: both.mutationID, body: try jsonText(Mutation.saveLayer(both)), state: .held)
            dropped = InkBlobs(last.layer).payload
        case .takenBack(let last):
            try db.removeOutbox(seq: seq(of: last))
            dropped = InkBlobs(last.layer).payload
        }
        try db.settleHeld()
        return (now, dropped)
    }

    private func holder(of canvas: Handwriting.Canvas, _ note: WrittenInk.Note) throws -> String {
        let saves = try db.inkRows(in: overlaidStates).compactMap(\.savedLayer).filter { InkPage($0.layer) == note.page }
        return try db.holder(of: canvas, on: note.page, device: note.deviceID, saves: saves)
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
            guard let waiting = try? files.written.held() else { return }
            for sha256 in blobs {
                guard (try? db.attachmentNames(sha256: sha256, waiting: waiting)) == false else { continue }
                try? db.removeBlob(sha256: sha256)
                try? files.drop(sha256)
            }
        }
    }
}
