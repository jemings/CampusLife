import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// What the canvases hand over is saved at every lift of the pen, one save after another, sent once it rests, and never
/// lost in silence (#17 PR6).
final class InkDeskTests: @unchecked Sendable {
    typealias Canvas = Handwriting.Canvas
    struct Broken: Error {}
    struct Save {
        let ink: String
        let page: InkPage
        let from: Canvas?
    }

    let page = InkPage(target: "t", number: 1)
    let second = InkPage(target: "t", number: 2)
    /// The work handed to run and after, done as the test says.
    var work: [@Sendable () -> Void] = []
    var rests: [@Sendable () -> Void] = []
    var saved: [Save] = []
    var sent = 0
    var fails: (any Error)?
    var meanwhile: (() -> Void)?

    lazy var desk = InkDesk<String>(
        save: { [unowned self] ink, page, canvas, _ in
            let hook = meanwhile
            meanwhile = nil
            hook?()
            if let fails { throw fails }
            saved.append(Save(ink: ink, page: page, from: canvas))
            return Canvas(layerID: canvas?.layerID ?? "layer of \(page.number)", strokes: ink)
        },
        send: { [unowned self] in sent += 1 }, run: { [unowned self] in work.append($0) },
        after: { [unowned self] _, work in rests.append(work) }, writing: { [unowned self] page in Writing(self, page) }
    )

    /// Counts the pages written on.
    final class Writing: @unchecked Sendable {
        let tests: InkDeskTests, page: InkPage
        init(_ tests: InkDeskTests, _ page: InkPage) {
            (self.tests, self.page) = (tests, page)
            tests.written[page, default: 0] += 1
        }
        deinit { tests.written[page, default: 0] -= 1 }
    }
    var written: [InkPage: Int] = [:]

    /// The canvases that may still hand something over.
    var turns: [InkDesk<String>.Turn] = []

    /// A canvas opens on page and goes on from canvas, or from what is not saved yet.
    @discardableResult
    private func open(_ page: InkPage, from canvas: Canvas?) -> InkDesk<String>.Turn {
        switch desk.start(on: page) {
        case .unsaved(_, let turn): turns.append(turn)
        case .read(let reading): turns.append(desk.open(reading, from: canvas)!)
        }
        return turns[turns.count - 1]
    }

    private func runAll() {
        while !work.isEmpty { work.removeFirst()() }
    }

    @Test func eachLiftOfThePenIsSavedFromTheOneBefore() {
        let turn = open(page, from: nil)
        for ink in ["1", "12"] {
            desk.keep(ink, by: turn)
            #expect(desk.unsaved(on: page) == ink)
            runAll()
            #expect(desk.unsaved(on: page) == nil)
        }
        #expect(saved.map(\.ink) == ["1", "12"])
        #expect(saved.map(\.from) == [nil, Canvas(layerID: "layer of 1", strokes: "1")])
    }

    /// Many strokes while a save runs are one save after it, made from it.
    @Test func whatIsWrittenWhileASaveRunsIsOneSaveAfterIt() {
        let turn = open(page, from: nil)
        desk.keep("1", by: turn)
        meanwhile = { [self] in
            desk.keep("12", by: turn)
            desk.keep("123", by: turn)
            #expect(desk.unsaved(on: page) == "123")
        }
        runAll()
        #expect(saved.map(\.ink) == ["1", "123"])
        #expect(saved.last?.from == Canvas(layerID: "layer of 1", strokes: "1"))
        #expect(desk.unsaved(on: page) == nil)
    }

    /// Handwriting.saveAgain asks: from before the canvas is read until it can hand nothing over any more and nothing of it is
    /// only in memory.
    @Test func aPageIsWrittenOnUntilItsCanvasIsLetGoAndSaved() {
        if case .read(let reading) = desk.start(on: page) {
            withExtendedLifetime(reading) { #expect(written[page] == 1) }
        }
        #expect(written[page] == 0, "nothing opened")

        desk.keep("1", by: open(page, from: nil))
        desk.putAway(turns[0])
        runAll()
        #expect(written[page] == 1 && desk.openCanvas(on: page) == nil, "a late stroke may come")

        desk.keep("12", by: turns[0])
        turns = []
        #expect(written[page] == 1, "it is not saved")
        runAll()
        #expect(written[page] == 0)
    }

    /// As its window went without a word.
    @Test func aCanvasThatIsGoneIsOpenNoMore() {
        open(page, from: nil)
        #expect(desk.openCanvas(on: page) != nil && written[page] == 1)
        turns = []
        #expect(desk.openCanvas(on: page) == nil && written[page] == 0)
    }

    /// The next canvas has it, and lets the page go as any.
    @Test(arguments: [false, true]) func aPageWhoseUnsavedHandwritingWasTakenOverOrDroppedIsLetGo(isDropped: Bool) {
        fails = Broken()
        desk.keep("1", by: open(page, from: nil))
        turns = []
        runAll()
        #expect(written[page] == 1)
        if isDropped {
            desk.drop(desk.troubles())
        } else {
            fails = nil
            desk.keep("12", by: open(page, from: nil))
            runAll()
            #expect(desk.openCanvas(on: page) != nil && written[page] == 1, "still open once it is saved")
            turns = []
        }
        #expect(written[page] == 0)
    }

    /// The page opens on the next canvas then: erasing there, and lifting the pen, does nothing for the late stroke.
    @Test func whatALateStrokeCouldNotSaveIsNotOnThePage() {
        let one = open(page, from: nil)
        let two = open(page, from: nil)
        fails = Broken()
        desk.keep("1", by: two)
        desk.keep("2", by: one)
        runAll()
        #expect(desk.troubles().map(\.isOnThePage) == [true, false])
        fails = nil
        desk.keep("13", by: two)
        runAll()
        #expect(desk.troubles().map(\.isOnThePage) == [false])
        desk.again()
        runAll()
        #expect(desk.troubles().isEmpty)
    }

    @Test func aPageOpenedAgainGoesOnFromWhatItIsOpenedWith() {
        let first = open(page, from: Canvas(layerID: "a", strokes: "0"))
        desk.keep("1", by: first)
        runAll()
        let second = open(page, from: Canvas(layerID: "b", strokes: "9"))
        desk.keep("91", by: second)
        runAll()
        #expect(saved.map(\.from) == [Canvas(layerID: "a", strokes: "0"), Canvas(layerID: "b", strokes: "9")])
    }

    /// The Hub keeps every version it is sent: the pen that lifts for a moment sends none.
    @Test func whatIsWrittenIsSentOnceThePenRests() {
        let turn = open(page, from: nil)
        for ink in ["1", "12"] {
            desk.keep(ink, by: turn)
            runAll()
        }
        #expect(sent == 0 && rests.count == 2)
        rests[0]()
        runAll()
        #expect(sent == 0, "the pen wrote on since")
        rests[1]()
        runAll()
        #expect(sent == 1)
    }

    @Test func aPageLeftIsSentOnceItIsSavedAndOnceOnly() {
        let turn = open(page, from: nil)
        desk.keep("1", by: turn)
        desk.putAway(turn)
        #expect(sent == 0)
        runAll()
        #expect(sent == 1 && saved.count == 1)
        rests.forEach { $0() }
        desk.putAway(turn)
        runAll()
        #expect(sent == 1, "nothing was written since")
    }

    /// As the app goes to the background: the time the system gives ends only once the page is on the disk.
    @Test func settlingIsDoneOnceAllIsSavedAndSent() {
        final class Done: @unchecked Sendable { var saves: [Int] = [] }
        let done = Done()
        desk.settle { done.saves.append(0) }
        #expect(done.saves == [0], "nothing is being saved")
        let turn = open(page, from: nil)
        desk.keep("1", by: turn)
        desk.settle { [self] in done.saves.append(saved.count) }
        #expect(done.saves == [0])
        runAll()
        #expect(done.saves == [0, 1] && sent == 1)
    }

    @Test func whatCouldNotBeSavedStaysAndIsSavedWithTheNextLift() {
        let turn = open(page, from: Canvas(layerID: "a", strokes: "0"))
        fails = Broken()
        desk.keep("1", by: turn)
        runAll()
        #expect(desk.unsaved(on: page) == "1")
        #expect(desk.troubles(of: "t").map(\.page) == [page] && desk.troubles(of: "u").isEmpty)
        let again = open(page, from: nil)
        #expect(desk.unsaved(on: page) == "1", "the page opened again shows it")

        fails = nil
        desk.keep("12", by: again)
        runAll()
        #expect(saved.map(\.ink) == ["12"] && saved.first?.from == Canvas(layerID: "a", strokes: "0"))
        #expect(desk.troubles(of: "t").isEmpty)
    }

    @Test(arguments: [false, true]) func whatCouldNotBeSavedIsTriedAgain(asTheAppIsLeft: Bool) {
        let turn = open(page, from: nil)
        let other = open(second, from: nil)
        fails = Strokes.TooLarge(bytes: 1)
        desk.keep("1", by: turn)
        desk.keep("2", by: other)
        runAll()
        #expect(desk.troubles(of: "t").map(\.trouble) == [.tooLarge, .tooLarge])

        fails = nil
        if asTheAppIsLeft { desk.settle {} } else { desk.again() }
        runAll()

        #expect(Set(saved.map(\.ink)) == ["1", "2"] && desk.troubles(of: "t").isEmpty)
    }

    @Test func whatCouldNotBeSavedGoesOnlyAsTheUserLetsGoOfIt() {
        let turn = open(page, from: nil)
        let other = open(InkPage(target: "u", number: 1), from: nil)
        fails = Broken()
        desk.keep("1", by: turn)
        desk.keep("2", by: other)
        runAll()

        #expect(desk.troubles().count == 2)
        [turn, other].forEach(desk.putAway)
        desk.drop(desk.troubles(of: "t"))

        fails = nil
        desk.again()
        runAll()
        #expect(saved.map(\.ink) == ["2"])
        #expect(desk.unsaved(on: page) == nil)
    }

    /// What was asked about was saved since: it is no trouble any more, and what is written now is not dropped.
    @Test func whatWasSavedSinceTheQuestionIsNoLongerDropped() {
        let turn = open(page, from: nil)
        fails = Broken()
        desk.keep("1", by: turn)
        runAll()
        let asked = desk.troubles()
        fails = nil
        desk.keep("12", by: turn)
        runAll()
        #expect(desk.troubles().isEmpty)

        desk.keep("123", by: turn)
        desk.putAway(turn)
        desk.drop(asked)

        #expect(desk.unsaved(on: page) == "123")
        runAll()
        #expect(saved.map(\.ink) == ["12", "123"])
    }

    /// Tried again and not saved again, it is what was asked about still.
    @Test func whatIsTriedInVainSinceTheQuestionIsDropped() {
        let turn = open(page, from: nil)
        fails = Broken()
        desk.keep("1", by: turn)
        runAll()
        let asked = desk.troubles()
        desk.again()
        runAll()
        desk.putAway(open(page, from: nil))

        desk.drop(asked)

        #expect(desk.troubles().isEmpty && desk.unsaved(on: page) == nil)
    }

    /// The canvas of one window still shows the strokes: another window neither lists nor drops them (#178).
    @Test func whatACanvasStillShowsIsNoOtherWindowsToDrop() {
        let told = Told()
        desk.changed = { told.count += 1 }
        let turn = open(page, from: nil)
        fails = Broken()
        desk.keep("1", by: turn)
        runAll()
        #expect(desk.troublesLeft().isEmpty)
        #expect(desk.troubles(of: "t").map(\.page) == [page], "the window that writes tells of it")
        #expect(told.count == 1)

        desk.putAway(turn)
        let asked = desk.troublesLeft()
        #expect(asked.map(\.page) == [page] && told.count == 2)

        // The question is still on the screen as a window writes on the page again.
        let again = open(page, from: nil)
        #expect(desk.troublesLeft().isEmpty && told.count == 3)
        desk.drop(asked)
        #expect(desk.unsaved(on: page) == "1" && desk.troubles(of: "t") == asked)

        desk.putAway(again)
        #expect(desk.troublesLeft() == asked)
        desk.drop(asked)
        #expect(desk.unsaved(on: page) == nil && desk.troubles().isEmpty)
    }

    /// Of a late stroke too, which the canvas open since does not show: it is listed once that is put away. Of another page
    /// it is there all the while.
    @Test func whatIsListedIsOfThePagesNoCanvasIsOpenOn() {
        let told = Told()
        desk.changed = { told.count += 1 }
        let one = open(page, from: nil)
        let other = open(second, from: nil)
        desk.putAway(one)
        desk.putAway(other)
        fails = Broken()
        desk.keep("1", by: one)
        desk.keep("2", by: other)
        runAll()
        #expect(desk.troublesLeft().map(\.page) == [page, second])
        fails = nil
        desk.again()
        runAll()

        let two = open(page, from: nil)
        fails = Broken()
        desk.keep("3", by: one)
        desk.keep("4", by: other)
        runAll()
        #expect(desk.troublesLeft().map(\.page) == [second])
        let before = told.count
        desk.putAway(two)
        #expect(desk.troublesLeft().map(\.page) == [page, second] && told.count == before + 1)
        // Read from the disk, as nothing of the page's last canvas waits.
        open(page, from: nil)
        #expect(desk.troublesLeft().map(\.page) == [second] && told.count == before + 2)
    }

    private final class Told: @unchecked Sendable { var count = 0 }

    @Test func theScreenIsToldOfAFailedSaveAndOfADrop() {
        let told = Told()
        desk.changed = { told.count += 1 }
        let turn = open(page, from: nil)
        fails = Broken()
        desk.keep("1", by: turn)
        runAll()
        #expect(told.count == 1)
        desk.putAway(turn)
        #expect(told.count == 2)
        desk.drop(desk.troubles())
        #expect(told.count == 3)
    }

    // MARK: a page opened again

    /// A late stroke of the canvas before waits as the page is read: the disk is newer than the reading once it is saved.
    @Test func aPageSavedWhileItIsReadIsReadAgain() throws {
        let one = open(page, from: nil)
        open(page, from: nil)
        desk.keep("1", by: one)
        guard case .read(let reading) = desk.start(on: page) else { throw Broken() }
        runAll()

        #expect(desk.open(reading, from: nil) == nil)
        guard case .read(let again) = desk.start(on: page) else { throw Broken() }
        #expect(desk.open(again, from: nil) != nil)
    }

    /// The canvas that takes over what is being saved goes on from that save, and has nothing left to save itself.
    @Test func aPageOpenedAgainWhileItIsSavedGoesOnFromThatSave() {
        let one = open(page, from: nil)
        desk.keep("1", by: one)
        desk.putAway(one)
        var two = one
        meanwhile = { [unowned self] in two = open(page, from: nil) }
        runAll()
        #expect(two !== one && desk.unsaved(on: page) == nil)

        desk.keep("12", by: two)
        runAll()
        #expect(saved.map(\.from) == [nil, Canvas(layerID: "layer of 1", strokes: "1")])
    }

    /// What waits for another page's save is saved all the same once the canvas that takes it over writes nothing.
    @Test func aPageOpenedAgainWhileItWaitsToBeSavedIsSaved() {
        let one = open(page, from: nil)
        desk.keep("1", by: one)
        desk.putAway(one)
        open(page, from: nil)
        runAll()

        #expect(saved.map(\.ink) == ["1"] && desk.unsaved(on: page) == nil)
    }

    // MARK: one pen

    @Test func thePenGoesToAnotherWindowOnceItIsPutDown() {
        let (one, two) = (UUID(), UUID())
        var isDrawing = true
        var asked = 0
        let putDown = {
            asked += 1
            return !isDrawing
        }
        #expect(desk.take(one, putDown: putDown))
        #expect(desk.take(one, putDown: putDown), "a window asks nothing of itself")
        #expect(asked == 0)

        #expect(!desk.take(two, putDown: { true }))
        isDrawing = false
        var askedTwo = false
        let putDownTwo = {
            askedTwo = true
            return true
        }
        #expect(desk.take(two, putDown: putDownTwo))
        #expect(asked == 2)

        desk.release(one)
        #expect(desk.take(one, putDown: { true }))
        #expect(askedTwo, "a window that had not the pen let go of nothing")
    }

    @Test func aPenLetGoOfIsTakenWithoutAsking() {
        let (one, two) = (UUID(), UUID())
        #expect(desk.take(one, putDown: { false }))
        desk.release(one)
        #expect(desk.take(two, putDown: { true }))
    }

    /// The strokes the first window hands over as it puts the pen down are what the second starts with.
    @Test func whatAWindowWroteAsItPutThePenDownIsThereForTheNext() {
        let turn = open(page, from: nil)
        let putDown = { [self] in
            desk.keep("1", by: turn)
            return true
        }
        #expect(desk.take(UUID(), putDown: putDown))
        #expect(desk.take(UUID(), putDown: { true }))
        #expect(desk.unsaved(on: page) == "1")
        runAll()
        #expect(saved.map(\.ink) == ["1"])
    }

    /// The user is told of what could not be saved until a save of it is done, not only until the next lift.
    @Test func whatCouldNotBeSavedIsToldOfWhileTheNextLiftWaits() {
        let turn = open(page, from: nil)
        fails = Broken()
        desk.keep("1", by: turn)
        runAll()
        #expect(desk.troubles().count == 1)
        desk.keep("12", by: turn)
        #expect(desk.troubles().count == 1, "nothing of it is saved yet")
        runAll()
        #expect(desk.troubles().count == 1)
        fails = nil
        desk.again()
        runAll()
        #expect(desk.troubles().isEmpty && saved.map(\.ink) == ["12"])
    }
}
