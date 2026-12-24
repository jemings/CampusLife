import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// PencilKit may finish a stroke once its canvas was put away and the page is open on another: what it hands over then is
/// neither lost nor laid over what the other writes (#17 PR6).
final class LateStrokeTests: @unchecked Sendable {
    typealias F = StoreFixture

    let store: StoreFixture
    let ink: Handwriting
    let page = InkPage(target: F.abcSHA, number: 1)
    var work: [@Sendable () -> Void] = []
    var fails: (any Error)?

    lazy var desk = InkDesk<[Int]>(
        save: { [unowned self] ids, page, canvas in
            if let fails { throw fails }
            return try ink.save(Self.strokes(ids), drawing: Data("d\(ids)".utf8), on: page, from: canvas, sends: false)
        },
        send: {}, run: { [unowned self] in work.append($0) }, after: { _, _ in }
    )

    init() throws {
        store = try StoreFixture()
        try store.sync.knowHub(hubID: F.hubID, epoch: F.epoch)
        ink = store.ink
    }

    // MARK: the canvas of a window

    /// Opens a canvas as the screen does; whileRead runs once what it starts from was read. Gives the strokes it holds.
    private func open(whileRead: () -> Void = {}) throws -> [Int] {
        if let unsaved = desk.unsaved(on: page) { return unsaved }
        guard case .ready(let from, let drawing) = try ink.start(on: page, open: { _ in .unavailable(.offline) }) else {
            throw StoreError.gone("no start")
        }
        whileRead()
        desk.open(page, from: from)
        return drawing.map { String(decoding: $0, as: UTF8.self) }.map { $0.filter(\.isNumber).compactMap(\.wholeNumberValue) } ?? []
    }

    private func saveAll() {
        while !work.isEmpty { work.removeFirst()() }
    }

    /// The strokes of each layer the page shows.
    private func shown() throws -> Set<[Int]> {
        Set(try ink.shown(on: page).layers.map { layer in
            let file = try #require(ink.file(layer.strokes))
            return try WireJSON.decode(Strokes.self, from: Data(contentsOf: file)).strokes.map { Int(($0.points[0].x * 100).rounded()) }
        })
    }

    private static func strokes(_ ids: [Int]) -> Strokes {
        Strokes(pageBox: PageBox(w: 600, h: 800, rotation: 0), strokes: ids.map { n in
            Stroke(ink: .pen, color: "#000000ff", width: 2, points: [StrokePoint(x: Double(n) / 100, y: 0.1)])
        })
    }

    // MARK: late strokes

    @Test(arguments: [false, true]) func aStrokeOfACanvasPutAwayStandsBesideWhatTheNextWrites(comesFirst: Bool) throws {
        _ = try open()
        desk.keep([1], on: page)
        saveAll()
        #expect(try open() == [1])

        for ids in comesFirst ? [[1, 2], [1, 3]] : [[1, 3], [1, 2]] {
            desk.keep(ids, on: page)
            saveAll()
        }

        #expect(try shown() == [[1, 2], [1, 3]])
    }

    /// The next canvas starts with it when it comes before that one is laid over the page.
    @Test func aStrokeThatComesWhileTheNextCanvasIsReadIsInIt() throws {
        _ = try open()
        desk.keep([1], on: page)
        saveAll()

        let started = try open(whileRead: { desk.keep([1, 2], on: page) })
        #expect(started == [1, 2])

        desk.keep([1, 2, 3], on: page)
        saveAll()
        #expect(try shown() == [[1, 2, 3]])
    }

    // MARK: "버리기" and "다시 저장"

    @Test func whatIsWrittenAfterTheQuestionIsNotDropped() throws {
        struct Broken: Error {}
        fails = Broken()
        _ = try open()
        desk.keep([1], on: page)
        saveAll()
        let asked = desk.troubles()

        desk.keep([1, 2], on: page)
        saveAll()
        desk.drop(asked)

        #expect(desk.unsaved(on: page) == [1, 2])
        #expect(desk.troubles().map(\.page) == [page], "the user is still told")
    }

    @Test func refusedHandwritingIsNotSavedAgainWhileItsCanvasIsOpen() throws {
        _ = try open()
        desk.keep([1], on: page)
        saveAll()
        for blob in try store.sync.uploads() { try store.storeBlob(blob.sha256) }
        let sent = try #require(try store.batch().first)
        try store.sync.onResults([MutationResult(mutationID: sent, result: .rejected, reason: .schema)])

        _ = try ink.saveAgain(#require(ink.refused().first).seq)
        desk.keep([1, 2], on: page)
        saveAll()

        #expect(try shown() == [[1, 2]], "no stroke is drawn twice")
    }
}
