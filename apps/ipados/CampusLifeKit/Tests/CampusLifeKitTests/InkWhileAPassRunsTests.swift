import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// The user writes while a pass waits for a Hub that does not answer, as one on a laptop that sleeps: the pass holds the
/// gate, as the DeviceLink does, and what is written is safe and shown without it (#17 PR5 review, major 2).
final class InkWhileAPassRunsTests: @unchecked Sendable {
    final class Gate: StoreGate, @unchecked Sendable {
        private let lock = NSRecursiveLock()

        func betweenPasses<T>(_ body: () throws -> T) throws -> T {
            lock.lock()
            defer { lock.unlock() }
            return try body()
        }

        func ifBetweenPasses<T>(_ body: () throws -> T) throws -> T? {
            guard lock.try() else { return nil }
            defer { lock.unlock() }
            return try body()
        }
    }

    static let slides = "%PDF-1.7 synthetic slides"
    static let other = HandwritingTests.other

    let store: StoreFixture
    let hub = FakeHub()
    let gate = Gate()
    let page = InkPage(target: HandwritingTests.sha(slides), number: 1)
    var ink: Handwriting

    init() throws {
        store = try StoreFixture()
        ink = Handwriting(db: store.db, files: store.files, copies: store.copies, gate: gate, deviceID: { FakeHub.deviceID })
        try fetch(Self.slides)
        hub.stored[page.target] = Data(Self.slides.utf8)
        _ = try pass()
    }

    // MARK: what is written

    @Test func aSaveReturnsAndIsShownWhileThePassWaits() throws {
        let first = try #require(try write([1], from: nil))
        _ = try pass()

        let (canvas, shown) = try whilePassWaits { ink in
            let canvas = try #require(try self.write([1, 2], from: first))
            return (canvas, try ink.shown(on: self.page))
        }

        #expect(shown.canvas == canvas && canvas.layerID == first.layerID)
        #expect(try shown.layers.map(\.strokes) == [strokes([1, 2])] && shown.layers[0].isOwn)
        #expect(try Data(contentsOf: try #require(ink.file(canvas.strokes))) == file([1, 2]).written())
        #expect(try Data(contentsOf: try #require(ink.file(shown.layers[0].drawing))) == drawing([1, 2]))
    }

    @Test func whatIsWrittenOneAfterTheOtherGoesInItsOrderAsOneSave() throws {
        let first = try #require(try write([1], from: nil))
        _ = try pass()
        var canvases: [Handwriting.Canvas] = []

        let shown = try whilePassWaits { ink in
            var canvas: Handwriting.Canvas? = first
            for strokes in [[1, 2], [1, 2, 3], [2, 3]] {
                canvas = try self.write(strokes, from: canvas)
                canvases.append(try #require(canvas))
            }
            return try ink.shown(on: self.page)
        }

        #expect(shown.canvas == canvases.last)
        #expect(try backlog() > 0, "it is told of as waiting")
        _ = try pass()
        #expect(try saves().map(\.layer.strokesBlob) == [strokes([1]), strokes([2, 3])])
        #expect(try saves().map(\.baseStrokes) == [nil, first.strokes])
        #expect(hub.row("annotation_layer", first.layerID)?["strokes_blob"] == .string(try strokes([2, 3])))
        #expect(try ink.shown(on: page).canvas == canvases.last)
    }

    /// Two windows on one page: neither loses its strokes to the other, and the one written first goes first.
    @Test func twoCanvasesOfOnePageKeepBothInTheOrderTheyWereWritten() throws {
        let first = try #require(try write([1], from: nil))
        _ = try pass()
        try whilePassWaits { _ in
            _ = try self.write([1, 2], from: first)
            _ = try self.write([1, 3], from: first)
        }
        _ = try ink.shown(on: page)
        _ = try pass()
        #expect(try saves().map(\.layer.strokesBlob) == [strokes([1]), strokes([1, 2]), strokes([1, 3])])
        #expect(try saves().map(\.baseStrokes) == [nil, first.strokes, first.strokes])
    }

    @Test func whatIsUndoneWhileThePassWaitsIsNotSent() throws {
        let first = try #require(try write([1], from: nil))
        _ = try pass()
        let shown = try whilePassWaits { ink in
            let second = try self.write([1, 2], from: first)
            #expect(try self.write([1], from: second) == first)
            return try ink.shown(on: self.page)
        }
        #expect(shown.canvas == first)
        _ = try pass()
        #expect(try saves().map(\.layer.strokesBlob) == [strokes([1])])
        #expect(try store.files.stored() == Set([strokes([1]), HandwritingTests.sha(drawing([1]))]))
    }

    @Test func anAdoptReturnsAndTheCopyIsShownWhileThePassWaits() throws {
        let source = try sourceOfAnotherDevice([5, 6])
        let files = try written([5, 6])

        let (canvas, shown) = try whilePassWaits { ink in
            let canvas = try #require(try ink.adopt(source, drawing: files.0, strokes: files.1).done)
            let second = try #require(try self.write([5, 6, 7], from: canvas))
            return (second, try ink.shown(on: self.page))
        }

        #expect(shown.canvas == canvas)
        #expect(shown.layers.map(\.id) == [canvas.layerID], "the original is drawn no more")
        _ = try pass()
        #expect(try store.db.inkRows().map(\.op) == [layerAdopt, layerSave, layerSave])
        #expect(try saves().map(\.layer.strokesBlob) == [strokes([5, 6]), strokes([5, 6, 7])])
    }

    /// The Hub was restored in the pass that was running: the layer it copies may be older than what the user saw.
    @Test func anAdoptWrittenBeforeTheHubWasRestoredHoldsTheCopyAsSeenBehindIt() throws {
        let source = try sourceOfAnotherDevice([5, 6])
        let files = try written([5, 6])
        try whilePassWaits(ending: { [hub] in
            hub.epoch = StoreFixture.epoch2
            return hub.refusal(409, "epoch_changed", ["epoch": .string(StoreFixture.epoch2)])
        }) { ink in
            _ = try ink.adopt(source, drawing: files.0, strokes: files.1)
        }

        _ = try pass(cutAfterTheAdopt: true)

        let seen = try #require(try store.db.inkRows().last)
        #expect(seen.savedLayer?.isCopyAsSeen == true && seen.isIn(unsentStates), "\(seen.state)")
    }

    // MARK: the app killed meanwhile

    @Test func anAppKilledWhileThePassWaitsFindsTheHandwritingAndQueuesItOnce() throws {
        let first = try #require(try write([1], from: nil))
        _ = try pass()

        let (restarted, shown) = try whilePassWaits { _ in
            _ = try self.write([1, 2], from: first)
            let restarted = try Restarted(self.store)
            return (restarted, try restarted.ink.shown(on: self.page))
        }

        #expect(try shown.canvas == Handwriting.Canvas(layerID: first.layerID, strokes: strokes([1, 2])))
        for _ in 0..<2 {
            try restarted.files.dropParts()
            try LocalCleanup(db: restarted.db, files: restarted.files, gate: Ungated(), now: { self.store.clock.now }, retentionDays: { 7 }).sweepUnnamed()
            #expect(try pass(restarted.sync) == .synced())
            #expect(try saves(restarted.db).map(\.layer.strokesBlob) == [strokes([1]), strokes([1, 2])])
        }
        #expect(hub.row("annotation_layer", first.layerID)?["strokes_blob"] == .string(try strokes([1, 2])))
        #expect(try restarted.ink.file(strokes([1, 2])) != nil)
    }

    // MARK: what the pass does meanwhile

    /// The pass that runs ends its pull and prunes the copies: the PDF just written on is not one of those that go.
    @Test func thePDFWrittenOnMeanwhileStaysThroughTheEndOfThePass() throws {
        let slides = "%PDF-1.7 other synthetic slides"
        let other = InkPage(target: HandwritingTests.sha(slides), number: 3)
        try fetch(slides)
        let asked = DispatchSemaphore(value: 0), wakes = DispatchSemaphore(value: 0)
        hub.once({ $0.path == "/v1/changes" }) { [hub] _ in
            asked.signal()
            wakes.wait()
            return hub.response(200, #"{"hub_id":"\#(FakeHub.hubID)","epoch":"\#(FakeHub.epoch)","changes":[],"next_since":0,"has_more":false}"#)
        }
        let ended = onAThread { try self.gate.betweenPasses { try self.pass() } }
        asked.wait()
        let wrote = onAThread { try self.write([1], on: other, from: nil) }
        #expect(wrote.wait(3) != nil, "the save waits for the pass")
        wakes.signal()
        #expect(ended.wait(10) != nil)
        _ = wrote.wait(10)

        #expect(store.copies.holds(other.target))
        let tight = HubCopies(directory: store.copies.directory, now: { 0 }, mostBytes: 1)
        try fetch("%PDF-1.7 a third", into: tight)
        #expect(tight.holds(other.target), "it is held, not only there")
    }

    @Test func roomMadeWhileThePassWaitsDoesNotTakeThePDFJustWrittenOn() throws {
        let slides = "%PDF-1.7 other synthetic slides"
        let other = InkPage(target: HandwritingTests.sha(slides), number: 3)
        try fetch(slides)
        let tight = HubCopies(directory: store.copies.directory, now: { 0 }, mostBytes: 1)

        let stays = try whilePassWaits { _ in
            _ = try self.write([1], on: other, from: nil)
            try self.fetch("%PDF-1.7 a third", into: tight)
            return tight.holds(other.target)
        }

        #expect(stays)
    }

    // MARK: helpers

    /// What a new process opens on the files of store.
    struct Restarted: @unchecked Sendable {
        let files: BlobFiles
        let db: StoreDatabase
        let sync: SyncStore
        let ink: Handwriting

        init(_ store: StoreFixture) throws {
            files = BlobFiles(directory: store.files.directory)
            try files.dropParts()
            db = try StoreDatabase(path: store.root.appending(path: "store.db").path, creating: files.keepUnnamed)
            let clock = store.clock
            sync = SyncStore(db: db, files: files, copies: store.copies, deviceID: { FakeHub.deviceID }, now: { clock.now })
            ink = Handwriting(db: db, files: files, copies: store.copies, deviceID: { FakeHub.deviceID })
        }
    }

    final class Running<T>: @unchecked Sendable {
        private let done = DispatchSemaphore(value: 0)
        private var result: Result<T, any Error>?

        func run(_ body: () throws -> T) {
            result = Result { try body() }
            done.signal()
        }

        /// What it gave within seconds; nil when it still runs, or threw.
        func wait(_ seconds: Double) -> T? {
            guard done.wait(timeout: .now() + seconds) == .success else { return nil }
            done.signal()
            return try? result?.get()
        }
    }

    private func onAThread<T>(_ body: @escaping () throws -> T) -> Running<T> {
        let running = Running<T>()
        nonisolated(unsafe) let work = body
        Thread.detachNewThread { running.run(work) }
        return running
    }

    /// What body gives while a pass waits for the Hub's answer and holds the gate. The Hub then answers as ending says.
    @discardableResult
    private func whilePassWaits<T>(
        ending: @escaping @Sendable () throws -> HubResponse = { throw HubTrouble.notReached("asleep") }, _ body: @escaping (Handwriting) throws -> T
    ) throws -> T {
        let asked = DispatchSemaphore(value: 0), wakes = DispatchSemaphore(value: 0)
        hub.once({ $0.path == "/v1/changes" }) { _ in
            asked.signal()
            wakes.wait()
            return try ending()
        }
        let ended = onAThread { try self.gate.betweenPasses { try self.pass() } }
        asked.wait()
        let ink = ink
        let wrote = onAThread { try body(ink) }
        let result = wrote.wait(5)
        wakes.signal()
        _ = ended.wait(10)
        _ = wrote.wait(10)
        return try #require(result, "it waits for the pass")
    }

    private func pass(_ sync: SyncStore? = nil, cutAfterTheAdopt: Bool = false) throws -> SyncOutcome {
        if cutAfterTheAdopt { hub.once({ $0.path == "/v1/mutations" }, FakeHub.cut) }
        let client = HubClient(base: SyncEngineTests.url, hubID: FakeHub.hubID, token: FakeHub.token, transport: hub)
        let clock = store.clock
        return try SyncEngine(store: sync ?? store.sync, hub: client, appVersion: "0.1.0") { clock.now }.run(allowLarge: true)
    }

    private func backlog() throws -> Int64 { try store.sync.backlog().pendingMutations }

    private func saves(_ db: StoreDatabase? = nil) throws -> [SaveLayer] {
        try (db ?? store.db).inkRows().compactMap(\.savedLayer)
    }

    private func sourceOfAnotherDevice(_ strokes: [Int]) throws -> Handwriting.Layer {
        let (drawing, strokes) = (drawing(strokes), try file(strokes).written())
        for data in [drawing, strokes] { hub.stored[HandwritingTests.sha(data)] = data }
        hub.write("annotation_layer", "source", [
            "id": .string("source"), "rev": .integer(1), "target_blob_sha256": .string(page.target), "page_number": .integer(1),
            "author_device_id": .string(Self.other), "drawing_blob": .string(HandwritingTests.sha(drawing)),
            "strokes_blob": .string(HandwritingTests.sha(strokes)), "has_ink": .bool(true),
        ])
        _ = try pass()
        return try #require(try ink.shown(on: page).layers.first)
    }

    private func written(_ strokes: [Int]) throws -> (URL, URL) {
        let (one, two) = (store.root.appending(path: "drawing"), store.root.appending(path: "strokes"))
        try drawing(strokes).write(to: one)
        try file(strokes).written().write(to: two)
        return (one, two)
    }

    private func write(_ strokes: [Int], on other: InkPage? = nil, from canvas: Handwriting.Canvas?) throws -> Handwriting.Canvas? {
        try ink.save(file(strokes), drawing: drawing(strokes), on: other ?? page, from: canvas)
    }

    private func drawing(_ strokes: [Int]) -> Data { Data("synthetic drawing \(strokes)".utf8) }

    private func strokes(_ strokes: [Int]) throws -> String { HandwritingTests.sha(try file(strokes).written()) }

    private func file(_ strokes: [Int]) -> Strokes {
        Strokes(pageBox: PageBox(w: 600, h: 800, rotation: 0), strokes: strokes.map {
            Stroke(ink: .pen, color: "#000000ff", width: 1, points: [StrokePoint(x: Double($0) / 100, y: 0)])
        })
    }

    private func fetch(_ content: String, into copies: HubCopies? = nil) throws {
        _ = try (copies ?? store.copies).fetching(HandwritingTests.sha(content)) { fetch in
            try fetch.writePart(from: 0) { try $0.write(contentsOf: Data(content.utf8)) }
            return try fetch.promote()
        }
    }
}
