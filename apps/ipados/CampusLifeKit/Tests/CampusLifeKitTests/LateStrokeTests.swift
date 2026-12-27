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
    /// Whether what is saved waits for a pass to end, before it is queued.
    var aPassRuns = false
    /// Runs once as a save does.
    var meanwhile: (() -> Void)?

    /// Finds the store held, as while a pass runs.
    var inkOfAPass: Handwriting {
        Handwriting(db: store.db, files: store.files, copies: store.copies, gate: HandwritingTests.PassRuns(), deviceID: { F.deviceID })
    }

    lazy var desk = InkDesk<[Int]>(
        save: { [unowned self] ids, page, canvas, writing in
            let hook = meanwhile
            meanwhile = nil
            hook?()
            if let fails { throw fails }
            let hand = aPassRuns ? inkOfAPass : ink
            return try hand.save(Self.strokes(ids), drawing: Data("d\(ids)".utf8), on: page, from: canvas, by: writing as? Handwriting.Writing, sends: false)
        },
        send: {}, run: { [unowned self] in work.append($0) }, after: { _, _ in }, writing: { [ink] in ink.write(on: $0) }
    )

    init() throws {
        store = try StoreFixture()
        try store.sync.knowHub(hubID: F.hubID, epoch: F.epoch)
        ink = store.ink
    }

    // MARK: the canvas of a window

    private struct Canvas {
        /// The strokes it starts with.
        let holds: [Int]
        let turn: InkDesk<[Int]>.Turn
    }

    /// Opens a canvas as the screen does; whileRead runs once what it starts from was read the first time.
    private func open(whileRead: () throws -> Void = {}) throws -> Canvas {
        var isFirst = true
        while true {
            switch desk.start(on: page) {
            case .unsaved(let ids, let turn): return Canvas(holds: ids, turn: turn)
            case .read(let reading):
                guard case .ready(let from, let drawing) = try ink.start(on: page, open: { _ in .unavailable(.offline) }) else {
                    throw StoreError.gone("no start")
                }
                if isFirst { try whileRead() }
                isFirst = false
                guard let turn = desk.open(reading, from: from) else { continue }
                let held = drawing.map { String(decoding: $0, as: UTF8.self) } ?? ""
                return Canvas(holds: held.compactMap(\.wholeNumberValue), turn: turn)
            }
        }
    }

    private func write(_ ids: [Int], on canvas: Canvas) {
        desk.keep(ids, by: canvas.turn)
        saveAll()
    }

    private func saveAll() {
        while !work.isEmpty { work.removeFirst()() }
    }

    /// The strokes of each layer the page shows, by its id.
    private func layers() throws -> [String: [Int]] {
        Dictionary(uniqueKeysWithValues: try ink.shown(on: page).layers.map { layer in
            let file = try #require(ink.file(layer.strokes))
            return (layer.id, try WireJSON.decode(Strokes.self, from: Data(contentsOf: file)).strokes.map { Int(($0.points[0].x * 100).rounded()) })
        })
    }

    private func shown() throws -> [[Int]] {
        try layers().values.sorted { $0.lexicographicallyPrecedes($1) }
    }

    /// The Hub takes what is sent, one after another.
    private func takeAll() throws {
        for blob in try store.sync.uploads() { try store.storeBlob(blob.sha256) }
        while case let sent = try store.batch(), !sent.isEmpty {
            try store.sync.onResults(sent.map { MutationResult(mutationID: $0, result: .applied) })
        }
    }

    // MARK: late strokes

    enum Saved: String, CaseIterable { case each, together, sentBetween }

    /// Whichever of the two is saved first, saved one by one or both at once, and with the Hub's answer to the first between.
    @Test(arguments: [false, true], Saved.allCases) func aStrokeOfACanvasPutAwayStandsBesideWhatTheNextWrites(comesFirst: Bool, how: Saved) throws {
        let one = try open()
        write([1], on: one)
        if how == .sentBetween { try takeAll() }
        desk.putAway(one.turn)
        let two = try open()
        #expect(two.holds == [1])

        for (canvas, ids) in comesFirst ? [(one, [1, 2]), (two, [1, 3])] : [(two, [1, 3]), (one, [1, 2])] {
            desk.keep(ids, by: canvas.turn)
            if how != .together { saveAll() }
            if how == .sentBetween { try takeAll() }
        }
        saveAll()
        #expect(try shown() == [[1, 2], [1, 3]])
        #expect(try ink.shown(on: page).conflicts.count == 1, "the user is told")

        write([1, 3, 4], on: two)
        #expect(try shown() == [[1, 2], [1, 3, 4]], "the open canvas goes on in its own")
    }

    /// The next canvas starts with it when it comes before that one is laid over the page.
    @Test func aStrokeThatComesWhileTheNextCanvasIsReadIsInIt() throws {
        let one = try open()
        write([1], on: one)
        desk.putAway(one.turn)

        let two = try open(whileRead: { desk.keep([1, 2], by: one.turn) })
        #expect(two.holds == [1, 2])

        write([1, 2, 3], on: two)
        #expect(try shown() == [[1, 2, 3]])
    }

    /// The same, saved by the time the reading is over: what was read is older than the disk.
    @Test func whatWasSavedWhileTheNextCanvasIsReadIsInIt() throws {
        let one = try open()
        write([1], on: one)
        let two = try open(whileRead: { write([1, 2], on: one) })
        #expect(two.holds == [1, 2])
    }

    /// What the first canvas could not save is the next one's; what the first still hands over is not.
    @Test(arguments: [false, true]) func aStrokeAfterWhatWasNotSavedWentToTheNextCanvasIsKept(whileItIsSaved: Bool) throws {
        struct Broken: Error {}
        let one = try open()
        if whileItIsSaved {
            desk.keep([1], by: one.turn)
        } else {
            fails = Broken()
            write([1], on: one)
            fails = nil
        }
        desk.putAway(one.turn)
        let two = try open()
        #expect(two.holds == [1])

        desk.keep([1, 2], by: one.turn)
        saveAll()
        write([1, 3], on: two)

        #expect(try shown() == [[1, 2], [1, 3]])
        #expect(desk.troubles().isEmpty)
    }

    /// The save that runs as the page is opened again is one both canvases go on from.
    @Test func aStrokeOfTheCanvasWhoseSaveRanAsThePageWasOpenedAgainIsToldOf() throws {
        let one = try open()
        desk.keep([1], by: one.turn)
        var two: Canvas?
        meanwhile = { [unowned self] in two = try? open() }
        saveAll()
        let next = try #require(two)
        #expect(next.holds == [1])

        write([1, 3], on: next)
        write([1, 2], on: one)

        #expect(try shown() == [[1, 2], [1, 3]])
        #expect(try ink.shown(on: page).conflicts.count == 1)
    }

    /// Whichever was saved first: the page draws the other under the canvas.
    @Test func theOpenCanvasDrawsItsOwnThoughALateStrokeWasSavedFirst() throws {
        let one = try open()
        write([1], on: one)
        let two = try open()
        write([1, 2], on: one)
        write([1, 3], on: two)

        let layers = try layers()
        #expect(try ink.ink(on: page, open: desk.openCanvas(on: page)).own.flatMap { layers[$0] } == [1, 3])
        withExtendedLifetime(two) {}
    }

    /// As after a Hub restored without it. What the page has stays in sight.
    @Test func aCanvasWhoseStrokesNoLayerHoldsHidesNone() throws {
        write([1], on: try open())
        let gone = OpenCanvas(at: Handwriting.Canvas(layerID: "gone", strokes: "gone"))
        #expect(try ink.ink(on: page, open: gone).own == nil)
        #expect(try ink.ink(on: page).own != nil)
    }

    /// What waits is shown as the queue will send it: what is erased back to the strokes of another layer is no third one.
    @Test func handwritingErasedBackToAnotherLayerIsNoThirdOneAsAPassRuns() throws {
        let one = try open()
        write([1], on: one)
        try takeAll()
        let two = try open()
        aPassRuns = true
        write([1, 2], on: two)
        write([1, 2, 3], on: one)
        let three = try open()
        #expect(three.holds == [1, 2, 3])
        write([1, 2, 3, 4], on: one)
        write([1, 2], on: three)

        #expect(try shown() == [[1, 2], [1, 2, 3, 4]])
        aPassRuns = false
        try store.sync.queueWrittenInk()
        #expect(try shown() == [[1, 2], [1, 2, 3, 4]])
    }

    /// The Hub goes on in the layer that holds what a save was made from, though another has what it leaves already.
    @Test func aStrokeErasedInASiblingIsGoneThoughTheOtherLayerHasTheSameLeft() throws {
        let one = try open()
        write([1], on: one)
        try takeAll()
        let two = try open()
        write([1, 2], on: two)
        write([1, 3], on: one)
        write([1], on: two)
        try takeAll()
        #expect(try shown() == [[1], [1, 3]])
        write([1], on: one)
        #expect(try shown() == [[1], [1]])
        #expect(try ink.shown(on: page).conflicts.count == 1)
    }

    /// What waits to be queued was never sent, so it is not why the page has those strokes already.
    @Test func aSiblingStaysAsItsLastStrokeIsErasedWhileAPassRuns() throws {
        let one = try open()
        write([1], on: one)
        try takeAll()
        let two = try open()
        write([1, 2], on: two)
        write([1, 2, 3], on: one)
        try takeAll()
        aPassRuns = true
        write([1, 2], on: one)
        #expect(try shown() == [[1, 2], [1, 2]])
        #expect(try ink.shown(on: page).conflicts.count == 1)
    }

    @Test func twoCanvasesThatWriteInTurnAsAPassRunsLeaveTwoLayers() throws {
        let one = try open()
        write([1], on: one)
        try takeAll()
        let two = try open()
        aPassRuns = true
        write([1, 2], on: one)
        write([1, 3], on: two)
        write([1, 2, 4], on: one)
        write([1, 3, 5], on: two)
        #expect(try shown() == [[1, 2, 4], [1, 3, 5]])
    }

    /// The first save goes as it is once the pass has ended, as the Hub has its files from before, and the next one is a
    /// save of its own.
    @Test func aSiblingWrittenAsAPassRunsKeepsItsIDOnceQueued() throws {
        let one = try open()
        write([1, 3], on: one)
        try takeAll()
        write([1], on: one)
        try takeAll()
        write([1, 2], on: try open())
        try takeAll()
        aPassRuns = true
        write([1, 3], on: one)
        write([1, 3, 4], on: one)

        let waiting = try layers()
        #expect(Set(waiting.values) == [[1, 2], [1, 3, 4]])
        aPassRuns = false
        try store.sync.queueWrittenInk()
        #expect(try layers() == waiting)
    }

    /// The refused strokes are gone by the user's own hand: there is nothing to save again.
    @Test func aRefusedStrokeThatIsErasedIsToldOfNoMore() throws {
        let one = try open()
        write([1], on: one)
        try takeAll()
        write([1, 2], on: one)
        try refuseAll()
        #expect(try ink.refused().count == 1)
        write([1], on: one)
        #expect(try ink.refused().isEmpty)
    }

    @Test func aPageIsWrittenOnWhileOneOfTwoCanvasesIs() throws {
        let one = try open()
        write([1], on: one)
        do {
            let two = try open()
            withExtendedLifetime(two) { #expect(store.files.written.isWritten(on: page)) }
        }
        withExtendedLifetime(one) { #expect(store.files.written.isWritten(on: page)) }
    }

    /// The user undoes a stroke that was sent already, before the page is pulled.
    @Test func aLateStrokeStaysInSightAsTheOpenCanvasGoesBackToWhatWasSent() throws {
        let late = try open()
        write([1], on: late)
        try takeAll()
        desk.putAway(late.turn)
        let now = try open()
        write([1, 3], on: now)
        try takeAll()
        write([1, 2], on: late)
        write([1, 3, 4], on: now)
        try takeAll()
        #expect(try shown() == [[1, 2], [1, 3, 4]])
        write([1, 3], on: now)
        #expect(try shown() == [[1, 2], [1, 3]], "held")
        for blob in try store.sync.uploads() { try store.storeBlob(blob.sha256) }
        _ = try store.batch()
        #expect(try shown() == [[1, 2], [1, 3]], "sent")
        try takeAll()
        #expect(try shown() == [[1, 2], [1, 3]], "taken, and not pulled yet")
        desk.putAway(now.turn)
        write([1, 3, 5], on: try open())
        #expect(try shown() == [[1, 2], [1, 3, 5]], "written on")
    }

    /// The canvas draws its own layer, and the page draws the one with the late stroke beside it.
    @Test func thePageDrawsTheLayerOfALateStrokeUnderTheOpenCanvas() throws {
        let one = try open()
        write([1], on: one)
        let two = try open()
        write([1, 3], on: two)
        write([1, 2], on: one)

        let layers = try layers()
        let own = try ink.ink(on: page, open: desk.openCanvas(on: page)).own
        #expect(own.flatMap { layers[$0] } == [1, 3])
        desk.putAway(two.turn)
        #expect(desk.openCanvas(on: page) == nil)
        #expect(try ink.ink(on: page).own.flatMap { layers[$0] } == [1, 2], "the last written goes on")
    }

    // MARK: the page opened again before the Hub has the layer of a late stroke

    /// The page is opened on what a pass keeps from being queued, and it is queued as the canvas is open.
    @Test func aStrokeErasedOnThePageOpenedDuringAPassIsGone() throws {
        let one = try open()
        write([1], on: one)
        try takeAll()
        desk.putAway(one.turn)
        let two = try open()
        write([1, 2], on: one)
        write([1, 3], on: two)
        aPassRuns = true
        write([1, 3, 4], on: two)
        desk.putAway(two.turn)
        let three = try open()
        #expect(three.holds == [1, 3, 4])
        aPassRuns = false
        try store.sync.queueWrittenInk()

        write([1, 3], on: three)

        #expect(try shown() == [[1, 2], [1, 3]])
        #expect(try ink.shown(on: page).conflicts.count == 1)
    }

    /// The save the page was opened on gives way to one the late canvas makes from it.
    @Test func aSecondLateStrokeAfterThePageWasOpenedAgainIsToldOfToo() throws {
        let one = try open()
        write([1], on: one)
        try takeAll()
        desk.putAway(one.turn)
        let two = try open()
        write([1, 3], on: two)
        write([1, 2], on: one)
        desk.putAway(two.turn)
        let three = try open()
        #expect(three.holds == [1, 2])

        write([1, 2, 5], on: one)
        write([1, 2, 6], on: three)

        #expect(try shown() == [[1, 2, 5], [1, 2, 6], [1, 3]])
        #expect(try ink.shown(on: page).conflicts.count == 2)
    }

    /// The same where the late canvas takes back what it wrote. No other layer holds what that leaves, so it stays.
    @Test func aPageOpenedOnASaveThatIsTakenBackGoesOnBesideTheOthers() throws {
        let one = try open()
        write([1], on: one)
        try takeAll()
        desk.putAway(one.turn)
        let two = try open()
        write([1, 3], on: two)
        write([1, 2], on: one)
        desk.putAway(two.turn)
        let three = try open()

        write([1], on: one)
        write([1, 2, 6], on: three)

        #expect(try shown() == [[1], [1, 2, 6], [1, 3]])
        #expect(try ink.shown(on: page).conflicts.count == 2)
    }

    /// The other layer is wholly erased too, and says nothing of this one.
    @Test func aSiblingWhollyErasedStaysErased() throws {
        let one = try open()
        write([1], on: one)
        try takeAll()
        write([], on: try open())
        write([1, 2], on: one)
        let three = try open()
        #expect(three.holds == [1, 2])

        write([], on: three)

        #expect(try shown() == [[], []])
    }

    /// The open canvas goes on and back to what its layer held as the late stroke came.
    @Test(arguments: [false, true]) func aLateStrokeStaysInSightAsTheOpenCanvasUndoes(duringAPass: Bool) throws {
        let one = try open()
        write([1], on: one)
        try takeAll()
        let two = try open()
        aPassRuns = duringAPass
        write([1, 3], on: two)
        write([1, 2], on: one)
        write([1, 3, 4], on: two)
        write([1, 3], on: two)

        #expect(try shown() == [[1, 2], [1, 3]])
    }

    /// The page keeps what the canvas holds as it is put away, though the other canvas erased it.
    @Test func aStrokeWhoseSiblingIsTakenBackIsNotLost() throws {
        let one = try open()
        write([1], on: one)
        try takeAll()
        let two = try open()
        write([], on: two)
        write([1, 2], on: one)
        let three = try open()
        #expect(three.holds == [1, 2])

        write([1], on: three)

        #expect(try shown() == [[], [1]])
        #expect(try open().holds == [1])
    }

    // MARK: "버리기" and "다시 저장"

    @Test func whatIsWrittenAfterTheQuestionIsNotDropped() throws {
        struct Broken: Error {}
        fails = Broken()
        let canvas = try open()
        write([1], on: canvas)
        let asked = desk.troubles()

        write([1, 2], on: canvas)
        desk.putAway(canvas.turn)
        desk.drop(asked)

        #expect(desk.unsaved(on: page) == [1, 2])
        #expect(desk.troubles().map(\.page) == [page], "the user is still told")
        desk.drop(desk.troubles())
        #expect(desk.unsaved(on: page) == nil && desk.troubles().isEmpty)
    }

    /// From before the canvas is read until all of it is on the disk. Each other page is as before.
    @Test func refusedHandwritingIsNotSavedAgainWhileItsPageIsWrittenOn() throws {
        struct Broken: Error {}
        let other = InkPage(target: page.target, number: 2)
        let canvas = try open()
        write([1], on: canvas)
        _ = try ink.save(Self.strokes([7]), drawing: Data("d7".utf8), on: other, from: nil)
        try refuseAll()
        let refused = Dictionary(uniqueKeysWithValues: try ink.refused().map { ($0.page, $0.seq) })
        let seq = try #require(refused[page])

        #expect(try ink.saveAgain(seq) == .isWrittenOn)
        #expect(try ink.saveAgain(#require(refused[other])).canvas != nil)
        #expect(try ink.refused().map(\.seq) == [seq])

        fails = Broken()
        write([1, 2], on: canvas)
        desk.putAway(canvas.turn)
        #expect(try ink.saveAgain(seq) == .isWrittenOn, "what is in memory holds the same strokes")
        desk.drop(desk.troubles())
        fails = nil

        var again: Handwriting.SavedAgain?
        _ = try open(whileRead: { again = try ink.saveAgain(seq) })
        #expect(again == .isWrittenOn, "the canvas is about to open")
    }

    /// A canvas that is about to be read as the user taps "다시 저장" waits for it, and so starts from what it left.
    @Test func noCanvasStartsWhileRefusedHandwritingIsSavedAgain() throws {
        final class Meanwhile: @unchecked Sendable {
            let began = DispatchSemaphore(value: 0)
            var waited: DispatchTimeoutResult?
        }
        try write([1], on: open())
        try refuseAll()
        let seq = try #require(try ink.refused().first).seq
        let (ink, page, meanwhile) = (ink, page, Meanwhile())
        store.db.connection.ended = {
            if meanwhile.waited != nil { return }
            Thread.detachNewThread {
                withExtendedLifetime(ink.write(on: page)) { _ = meanwhile.began.signal() }
            }
            meanwhile.waited = meanwhile.began.wait(timeout: .now() + 0.3)
        }
        #expect(try ink.saveAgain(seq).canvas != nil)
        store.db.connection.ended = nil

        #expect(meanwhile.waited == .timedOut)
        #expect(meanwhile.began.wait(timeout: .now() + 10) == .success)
    }

    @Test func refusedHandwritingIsSavedAgainOnceItsCanvasIsLetGo() throws {
        var canvas: Canvas? = try open()
        write([1], on: try #require(canvas))
        try refuseAll()
        let seq = try #require(try ink.refused().first).seq

        canvas = nil

        #expect(try ink.saveAgain(seq).canvas != nil)
        #expect(try shown() == [[1]])
    }

    /// Its canvas can still hand over a stroke, which would bring those saved again a second time.
    @Test func refusedHandwritingIsNotSavedAgainWhileALateStrokeMayCome() throws {
        let canvas = try open()
        write([1], on: canvas)
        try refuseAll()
        desk.putAway(canvas.turn)

        #expect(try ink.saveAgain(#require(ink.refused().first).seq) == .isWrittenOn)
        write([1, 2], on: canvas)
        #expect(try shown() == [[1, 2]])
        #expect(try ink.refused().isEmpty)
    }

    /// A window may go without a word, and the page is opened again after.
    @Test func aWindowThatIsGoneKeepsNoRefusedHandwritingFromBeingSavedAgain() throws {
        do {
            let gone = try open()
            write([1], on: gone)
        }
        try refuseAll()
        do {
            let next = try open()
            desk.putAway(next.turn)
        }

        #expect(desk.openCanvas(on: page) == nil)
        #expect(try ink.saveAgain(#require(ink.refused().first).seq).canvas != nil)
    }

    // MARK: another Hub (#178 decision 10)

    private func moveToAnotherHub() throws {
        try store.sync.changeHub()
        try store.sync.knowHub(hubID: F.otherHubID, epoch: F.epoch2)
    }

    /// The strokes of each refused save the user is told of.
    private func refused() throws -> [[Int]] {
        try store.ink.refused().map { try ids(of: $0.strokes) }
    }

    private func ids(of strokes: String) throws -> [Int] {
        try WireJSON.decode(Strokes.self, from: Data(contentsOf: #require(store.ink.file(strokes)))).strokes
            .map { Int(($0.points[0].x * 100).rounded()) }
    }

    /// Every save the Hub gets, with its files uploaded.
    private func sent() throws -> [[Int]] {
        for blob in try store.sync.uploads() { try store.storeBlob(blob.sha256) }
        return try store.sync.nextBatch().compactMap { row in
            guard case .saveLayer(let save) = try jsonValue(Mutation.self, from: row.body) else { return nil }
            return try ids(of: save.layer.strokesBlob)
        }
    }

    /// What was saved before goes to the Hub the user moves to, as all that is unsent does; what its canvas still held is told
    /// of as handwriting a Hub refused, and waits for the user.
    @Test(arguments: [false, true]) func whatACanvasHandsOverAfterAMoveGoesToNoHubUntilTheUserSavesItAgain(aPassRuns: Bool) throws {
        var canvas: Canvas? = try open()
        write([1], on: try #require(canvas))
        try moveToAnotherHub()

        self.aPassRuns = aPassRuns
        desk.putAway(try #require(canvas).turn)
        for late in [[1, 2], [1, 2, 3]] { write(late, on: try #require(canvas)) }
        try store.sync.queueWrittenInk()

        #expect(try refused() == [[1, 2, 3]])
        #expect(try sent() == [[1]])
        canvas = nil
        self.aPassRuns = false
        #expect(try ink.saveAgain(#require(ink.refused().first).seq).canvas != nil)
        // One save of a page waits for the answer to the one before.
        try store.sync.onResults(store.batch().map { MutationResult(mutationID: $0, result: .applied) })
        #expect(try sent() == [[1, 2, 3]])
    }

    /// The Hub left had no part in them, and the new one is asked for nothing of them either.
    @Test func noFileOfWhatACanvasHandsOverAfterAMoveIsUploaded() throws {
        let canvas = try open()
        try moveToAnotherHub()
        write([1], on: canvas)
        #expect(try refused() == [[1]])
        #expect(try store.sync.uploads().isEmpty)
    }

    /// They were sent to no Hub, so none refused them. What the user can do is said where it can be done.
    @Test func whatACanvasHandsOverAfterAMoveIsNotSaidToBeRefusedByAHub() throws {
        var canvas: Canvas? = try open()
        try moveToAnotherHub()
        write([1], on: try #require(canvas))
        func told() throws -> Handwriting.Refused { try #require(ink.refused().first) }
        let kept = try told()
        #expect(kept.refusal == .ofHubLeft && kept.isSavable)
        #expect(kept.text.contains("어느 Hub에도 보내지 않았습니다"))
        #expect(kept.text.contains("'다시 저장'") && kept.text.contains("'버리기'") && !kept.text.contains("받지"))
        #expect(try Rejected(db: store.db, ink: ink).shown().map(\.why) == [kept.text])

        try moveToAnotherHub()
        #expect(try told().text == kept.text, "one more move says something else")

        // Sent again, it is refused with the batch it was in.
        canvas = nil
        #expect(try ink.saveAgain(told().seq).canvas != nil)
        for blob in try store.sync.uploads() { try store.storeBlob(blob.sha256) }
        try store.sync.refuse(mutationID: #require(store.batch().first))
        #expect(try told().refusal == .unanswered && !told().text.contains("어느 Hub에도"))
    }

    /// The PDF went with the Hub left; the strokes are here, so they can be saved.
    @Test func whatACanvasHandsOverAfterAMoveIsSaidToLackItsPDFWhileItCanBeSavedAgain() throws {
        let canvas = try open()
        try moveToAnotherHub()
        write([1], on: canvas)
        let told = try #require(try ink.refused().first)
        #expect(told.lacksFiles && told.isSavable)
        #expect(told.text.contains("이 기기에 없습니다") && told.text.contains("'다시 저장'"))
    }

    @Test func whatACanvasHandedOverAfterAMoveIsNotToBeSavedAgainWithoutItsFiles() throws {
        let canvas = try open()
        try moveToAnotherHub()
        write([1], on: canvas)
        try store.deleteBlobFile(#require(ink.refused().first).strokes)
        let told = try #require(try ink.refused().first)
        #expect(!told.isSavable && !told.text.contains("다시 저장") && told.text.contains("기기에 없습니다"))
    }

    /// The process ended before the store was free to queue it.
    @Test func whatWasWrittenForTheHubBeforeIsKnownAsThatInANewProcess() throws {
        let canvas = try open()
        try moveToAnotherHub()
        aPassRuns = true
        write([1], on: canvas)
        #expect(try ink.shown(on: page).layers.isEmpty, "it stands on the page as if the new Hub was to get it")

        try store.reopen()
        try store.sync.queueWrittenInk()

        #expect(try refused() == [[1]] && sent().isEmpty)
    }

    /// The disk was full before the move, and has room after.
    @Test func whatCouldNotBeSavedBeforeAMoveGoesToNoHubEither() throws {
        let canvas = try open()
        fails = StoreError.refused("full")
        write([1], on: canvas)
        try moveToAnotherHub()
        fails = nil

        desk.again()
        saveAll()

        #expect(try refused() == [[1]] && sent().isEmpty)
    }

    @Test func aCanvasOpenedAfterTheMoveWritesForTheNewHub() throws {
        try moveToAnotherHub()
        try write([1], on: open())
        #expect(try refused().isEmpty && sent() == [[1]])
    }

    /// One saved as the store changes waits for it, and is known to be of the Hub before.
    @Test func aSaveInTheMiddleOfAMoveIsOfTheHubBefore() throws {
        final class Meanwhile: @unchecked Sendable {
            let saved = DispatchSemaphore(value: 0)
            var waited: DispatchTimeoutResult?
        }
        // the move holds the store, as a pass does
        let (ink, page, meanwhile) = (inkOfAPass, page, Meanwhile())
        let writing = ink.write(on: page)
        store.db.connection.ended = {
            if meanwhile.waited != nil { return }
            Thread.detachNewThread {
                _ = try? ink.save(Self.strokes([1]), drawing: Data("d".utf8), on: page, from: nil, by: writing)
                meanwhile.saved.signal()
            }
            meanwhile.waited = meanwhile.saved.wait(timeout: .now() + 0.3)
        }
        try moveToAnotherHub()
        store.db.connection.ended = nil
        #expect(meanwhile.waited == .timedOut)
        #expect(meanwhile.saved.wait(timeout: .now() + 10) == .success)

        try store.sync.queueWrittenInk()

        #expect(try refused() == [[1]] && sent().isEmpty)
    }

    private func refuseAll() throws {
        for blob in try store.sync.uploads() { try store.storeBlob(blob.sha256) }
        try store.sync.onResults(store.batch().map { MutationResult(mutationID: $0, result: .rejected, reason: .schema) })
    }

    private static func strokes(_ ids: [Int]) -> Strokes {
        Strokes(pageBox: PageBox(w: 600, h: 800, rotation: 0), strokes: ids.map { n in
            Stroke(ink: .pen, color: "#000000ff", width: 2, points: [StrokePoint(x: Double(n) / 100, y: 0.1)])
        })
    }
}

extension Handwriting.SavedAgain {
    var canvas: Handwriting.Canvas? {
        if case .saved(let canvas) = self { canvas } else { nil }
    }
}
