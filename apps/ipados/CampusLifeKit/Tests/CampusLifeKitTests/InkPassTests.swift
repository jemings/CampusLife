import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// Handwriting through whole passes against FakeHub (#17 PR5).
final class InkPassTests {
    typealias F = StoreFixture

    /// Larger than a synthetic drawing or its strokes.
    static let slides = "%PDF-1.7 synthetic slides" + String(repeating: " ", count: 1_000)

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

    /// The Hub asked for the PDF, which did not get there; the user writes on, and purges the PDF at the Hub meanwhile.
    @Test(arguments: ["a network that is expensive", "a cut", "a cut, and the session ended"])
    func whatIsWrittenOnWhileThePDFWaitsDoesNotBringAPurgedPDFBack(after: String) throws {
        let first = try write([1], from: nil)
        try thePDFWaits(expensive: after == "a network that is expensive")
        _ = try write([1, 2], from: first)
        hub.purged = [page.target]
        let target = page.target
        if after == "a cut, and the session ended" {
            hub.once({ $0.method == "PUT" && $0.path.contains(target) }) { [hub] _ in hub.refusal(404, "not_found") }
        }

        _ = try pass()

        try nothingCameBack(to: hub)
        #expect(try ink.refused().map(\.strokes) == [try strokes([1, 2])])
    }

    @Test func thePDFAnotherHubAskedForIsNotSentBeforeTheNewHubIsAsked() throws {
        _ = try write([1], from: nil)
        try thePDFWaits()
        let other = FakeHub(hubID: StoreFixture.otherHubID)
        other.purged = [page.target]
        try store.sync.changeHub()

        _ = try pass(to: other)

        try nothingCameBack(to: other)
        #expect(try ink.refused().count == 1)
    }

    /// The Hub was full, so the PDF stayed; before the pass ended it was restored, had room, and the user purged the PDF.
    @Test func aRestoreInTheMiddleOfAPassAsksForThePDFAgain() throws {
        _ = try write([1], from: nil)
        let (hub, target) = (hub, page.target)
        hub.once({ $0.path == "/v1/blobs/uploads" && $0.text.contains(target) }) { _ in hub.refusal(400, "hub_storage_full") }
        hub.once({ $0.path == "/v1/changes" }) { _ in
            hub.epoch = StoreFixture.epoch2
            hub.purged = [target]
            return hub.refusal(409, "epoch_changed", ["epoch": .string(StoreFixture.epoch2)])
        }

        #expect(try pass() == .synced(deferred: true))

        #expect(hub.stored[target] == nil)
        #expect(try ink.refused().count == 1)
    }

    // MARK: helpers

    /// A pass in which the Hub asks for the PDF, and gets a part of it at most.
    private func thePDFWaits(expensive: Bool = false) throws {
        let target = page.target
        if !expensive { hub.once({ $0.method == "PUT" && $0.path.contains(target) }, FakeHub.cut) }
        _ = try pass(largest: expensive ? Int64(Self.slides.utf8.count) - 1 : SyncEngine.largeBlobBytes)
        #expect(try store.sync.uploads().map(\.sha256) == [target])
        hub.requests.removeAll()
    }

    private func nothingCameBack(to hub: FakeHub) throws {
        #expect(hub.stored[page.target] == nil)
        #expect(try hub.asked("POST", "/v1/blobs/uploads").allSatisfy { try $0.json()["sha256"] != .string(page.target) })
    }

    private func strokes(_ strokes: [Int]) throws -> String {
        HandwritingTests.sha(try file(strokes).written())
    }

    private func pass(to other: FakeHub? = nil, largest: Int64 = SyncEngine.largeBlobBytes) throws -> SyncOutcome {
        let hub = other ?? hub
        let client = HubClient(base: SyncEngineTests.url, hubID: hub.hubID, token: FakeHub.token, transport: hub)
        let clock = store.clock
        let engine = SyncEngine(store: store.sync, hub: client, appVersion: "0.1.0", largeBlobBytes: largest) { clock.now }
        return try engine.run(allowLarge: largest == SyncEngine.largeBlobBytes)
    }

    private func sentOps() throws -> [String] {
        try hub.asked("POST", "/v1/mutations").flatMap { asked -> [String] in
            guard case .array(let batch)? = try asked.json()["mutations"] else { return [] }
            return batch.compactMap { if case .object(let mutation) = $0, case .string(let op)? = mutation["op"] { op } else { nil } }
        }
    }

    private func write(_ strokes: [Int], from canvas: Handwriting.Canvas?) throws -> Handwriting.Canvas? {
        try ink.save(file(strokes), drawing: Data("synthetic drawing \(strokes)".utf8), on: page, from: canvas)
    }
    private func file(_ strokes: [Int]) -> Strokes {
        Strokes(pageBox: PageBox(w: 600, h: 800, rotation: 0), strokes: strokes.map {
            Stroke(ink: .pen, color: "#000000ff", width: 1, points: [StrokePoint(x: Double($0) / 100, y: 0)])
        })
    }
}
