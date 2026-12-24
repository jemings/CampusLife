import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// Which rendition of a file opens once one of them is written on (#17 decisions 4 and 14).
final class ShelfInkTests {
    typealias F = StoreFixture
    typealias Rows = MaterialShelfTests

    private struct PassRuns: StoreGate { func betweenPasses<T>(_ body: () throws -> T) throws -> T { try body() } }

    let store: StoreFixture
    let ink: Handwriting
    let inkInAPass: Handwriting
    /// The rendition written on, and the one the Hub made after it.
    let old = Rows.sha("a"), new = Rows.sha("b")
    var seq: Int64 = 0

    init() throws {
        store = try StoreFixture()
        try store.sync.knowHub(hubID: F.hubID, epoch: F.epoch)
        ink = Handwriting(db: store.db, files: store.files, copies: store.copies, deviceID: { F.deviceID })
        inkInAPass = Handwriting(db: store.db, files: store.files, copies: store.copies, gate: PassRuns(), deviceID: { F.deviceID })
        try pull([])
    }

    enum Layer: String, CaseIterable { case inked, erased, adopted }

    @Test(arguments: Layer.allCases) func theRenditionALayerHasInkOnOpens(layer: Layer) throws {
        #expect(try opens() == new)

        try pull([layerRow("another", strokes: Rows.sha("5"), hasInk: layer != .erased, adoptedBy: layer == .adopted ? "copy" : nil)])

        #expect(try opens() == (layer == .inked ? old : new))
    }

    enum Stage: String, CaseIterable { case written, queued, taken, refused }

    /// The Hub has not told of what is written here: a newer rendition does not take it from the screen meanwhile.
    @Test(arguments: Stage.allCases) func whatIsWrittenHereKeepsItsRenditionOpen(stage: Stage) throws {
        _ = try (stage == .written ? inkInAPass : ink).save(strokes, drawing: Data("d".utf8), on: InkPage(target: old, number: 1), from: nil)
        if stage == .taken || stage == .refused {
            for blob in try store.sync.uploads() { try store.storeBlob(blob.sha256) }
            let id = try #require(try store.db.inkRows().last).mutationID
            try store.sync.onResults([
                MutationResult(mutationID: id, result: stage == .taken ? .applied : .rejected, reason: stage == .taken ? nil : .schema),
            ])
        }

        #expect(try opens() == old)
        guard stage == .taken else { return }

        let saved = try #require(try store.db.inkRows().last?.savedLayer).layer
        try pull([layerRow(saved.id, strokes: saved.strokesBlob, hasInk: false)])
        #expect(try opens() == new, "once the Hub tells of it, what it tells counts")
    }

    // MARK: helpers

    private func opens() throws -> String? {
        MaterialShelf.of(try store.sync.shelfRows()).unfiled.first?.viewedBlob
    }

    private func pull(_ changes: [Change]) throws {
        let file = [
            try Rows.attachment(Rows.a1, capture: Rows.c1, blob: "1", name: "4주차.pptx", detected: Rows.pptx),
            try Rows.artifact("00000000-0000-4000-8000-000000000101", of: "1", content: "a", at: "2026-03-02T01:10:00.000Z"),
            try Rows.artifact("00000000-0000-4000-8000-000000000102", of: "1", content: "b", at: "2026-03-03T01:10:00.000Z"),
        ]
        seq += 1
        try store.sync.beginPull()
        try store.sync.applyPage(store.lastPage(cursor: seq, try file.map { row in
            Change(
                entity: EntityName(rawValue: row.entity), id: row.id, rev: 1, deleted: false,
                data: try WireJSON.decode([String: JSONValue].self, from: Data(row.data.utf8))
            )
        } + changes))
    }

    private func layerRow(_ id: String, strokes: String, hasInk: Bool, adoptedBy: String? = nil) -> Change {
        var data: [String: JSONValue] = [
            "id": .string(id), "rev": .integer(1), "target_blob_sha256": .string(old), "page_number": .integer(1),
            "author_device_id": .string(F.deviceID), "drawing_blob": .string(Rows.sha("6")), "strokes_blob": .string(strokes),
            "has_ink": .bool(hasInk),
        ]
        if let adoptedBy { data["adopted_by"] = .string(adoptedBy) }
        return Change(entity: .annotationLayer, id: id, rev: 1, deleted: false, data: data)
    }

    private var strokes: Strokes {
        Strokes(pageBox: PageBox(w: 600, h: 800, rotation: 0), strokes: [
            Stroke(ink: .pen, color: "#000000ff", width: 2, points: [StrokePoint(x: 0.1, y: 0.1)]),
        ])
    }
}
