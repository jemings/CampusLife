import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// Handwriting through whole passes against FakeHub (#17 PR5).
final class InkPassTests {
    typealias F = StoreFixture

    static let slides = "%PDF-1.7 synthetic slides"

    let store: StoreFixture
    let hub = FakeHub()
    let ink: Handwriting
    let page = InkPage(target: HandwritingTests.sha(slides), number: 1)

    init() throws {
        store = try StoreFixture()
        ink = Handwriting(db: store.db, files: store.files, copies: store.copies, deviceID: { FakeHub.deviceID })
        let content = Data(Self.slides.utf8)
        _ = try store.copies.fetching(page.target) { fetch in
            try fetch.writePart(from: 0) { try $0.write(contentsOf: content) }
            return try fetch.promote()
        }
    }

    @Test func aSaveGoesUpWithItsFilesAndComesBackAsTheLayerOfThePage() throws {
        hub.stored[page.target] = Data(Self.slides.utf8)
        let canvas = try #require(try write([1], from: nil))

        #expect(try pass() == .synced())

        let shown = try ink.shown(on: page)
        #expect(shown.canvas == canvas && shown.layers.count == 1)
        #expect(try store.db.cachedLayers().map(\.id) == [canvas.layerID])
        #expect(try Data(contentsOf: try #require(ink.file(canvas.strokes))) == hub.stored[canvas.strokes])
        #expect(hub.asked("GET", "/v1/hub").count == 2, "for the epoch, and for the ops")
        _ = try pass()
        #expect(hub.asked("GET", "/v1/hub").count == 2, "nothing to send")
    }

    @Test(arguments: [nil, ["create", "layer.adopt"]])
    func aHubThatDoesNotListTheOpGetsTheRestAndTheSaveOnceItIsNewer(applied: [String]?) throws {
        hub.appliedOps = applied
        hub.stored[page.target] = Data(Self.slides.utf8)
        _ = try write([1], from: nil)
        _ = try store.items.create(store.course("자료구조"))

        #expect(try pass() == .synced())
        #expect(try sentOps() == ["create"])
        #expect(try ink.refused().isEmpty)

        hub.appliedOps = ["create", "layer.save"]
        #expect(try pass() == .synced())
        #expect(try sentOps() == ["create", "layer.save"])
    }

    @Test func aHubRestoredFromBeforeThePDFGetsItFromThisDevice() throws {
        _ = try write([1], from: nil)
        #expect(try pass() == .synced())
        #expect(hub.stored[page.target] == Data(Self.slides.utf8))
        #expect(try store.db.cachedLayers().count == 1)
    }

    /// The purge comes while the PDF goes up: the session is gone, and nothing opens another.
    @Test func aPDFPurgedWhileItGoesUpIsNotSentAgain() throws {
        _ = try write([1], from: nil)
        let target = page.target
        hub.once({ $0.method == "PUT" && $0.path.contains(target) }) { [hub] _ in
            hub.purged = [target]
            return hub.refusal(404, "not_found")
        }

        #expect(try pass() == .synced())
        _ = try pass()

        #expect(hub.stored[target] == nil)
        let opened = try hub.asked("POST", "/v1/blobs/uploads").filter { try $0.json()["sha256"] == .string(target) }
        #expect(opened.count == 1)
        #expect(try ink.refused().map(\.page) == [page])
    }

    /// The device was away between the Hub's question and the upload, and the user purged the PDF meanwhile.
    @Test func aPDFPurgedBetweenTwoPassesIsNotSent() throws {
        _ = try write([1], from: nil)
        let target = page.target
        hub.once({ $0.method == "PUT" && $0.path.contains(target) }, FakeHub.cut)
        #expect(try pass() == .hubNotReached)
        hub.purged = [target]
        hub.requests.removeAll()

        _ = try pass()

        #expect(hub.stored[target] == nil)
        #expect(hub.requests.first { $0.method == "POST" }?.path == "/v1/mutations")
        #expect(try ink.refused().count == 1)
    }

    @Test func anUploadOfAPDFCutTwiceGoesOnWhereItWas() throws {
        _ = try write([1], from: nil)
        let target = page.target
        for _ in 0..<5 {
            hub.once({ $0.method == "PUT" && $0.path.contains(target) }, FakeHub.cut)
            #expect(try pass() == .hubNotReached)
        }
        #expect(try pass() == .synced())
        #expect(hub.stored[target] == Data(Self.slides.utf8))
        #expect(try ink.refused().isEmpty, "a cut upload is no retry answer")
    }

    // MARK: helpers

    private func pass() throws -> SyncOutcome {
        let client = HubClient(base: SyncEngineTests.url, hubID: FakeHub.hubID, token: FakeHub.token, transport: hub)
        let clock = store.clock
        return try SyncEngine(store: store.sync, hub: client, appVersion: "0.1.0") { clock.now }.run(allowLarge: true)
    }

    private func sentOps() throws -> [String] {
        try hub.asked("POST", "/v1/mutations").flatMap { asked -> [String] in
            guard case .array(let batch)? = try asked.json()["mutations"] else { return [] }
            return batch.compactMap { if case .object(let mutation) = $0, case .string(let op)? = mutation["op"] { op } else { nil } }
        }
    }

    private func write(_ strokes: [Int], from canvas: Handwriting.Canvas?) throws -> Handwriting.Canvas? {
        let drawn = strokes.map { Stroke(ink: .pen, color: "#000000ff", width: 1, points: [StrokePoint(x: Double($0) / 100, y: 0)]) }
        let file = Strokes(pageBox: PageBox(w: 600, h: 800, rotation: 0), strokes: drawn)
        return try ink.save(file, drawing: Data("synthetic drawing \(strokes)".utf8), on: page, from: canvas)
    }
}
