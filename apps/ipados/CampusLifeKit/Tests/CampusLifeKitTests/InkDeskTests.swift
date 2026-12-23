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
        save: { [unowned self] ink, page, canvas in
            let hook = meanwhile
            meanwhile = nil
            hook?()
            if let fails { throw fails }
            saved.append(Save(ink: ink, page: page, from: canvas))
            return Canvas(layerID: canvas?.layerID ?? "layer of \(page.number)", strokes: ink)
        },
        send: { [unowned self] in sent += 1 }, run: { [unowned self] in work.append($0) },
        after: { [unowned self] _, work in rests.append(work) }
    )

    private func runAll() {
        while !work.isEmpty { work.removeFirst()() }
    }

    @Test func eachLiftOfThePenIsSavedFromTheOneBefore() {
        desk.open(page, from: nil)
        for ink in ["1", "12"] {
            desk.keep(ink, on: page)
            #expect(desk.unsaved(on: page) == ink)
            runAll()
            #expect(desk.unsaved(on: page) == nil)
        }
        #expect(saved.map(\.ink) == ["1", "12"])
        #expect(saved.map(\.from) == [nil, Canvas(layerID: "layer of 1", strokes: "1")])
    }

    /// Many strokes while a save runs are one save after it, made from it.
    @Test func whatIsWrittenWhileASaveRunsIsOneSaveAfterIt() {
        desk.open(page, from: nil)
        desk.keep("1", on: page)
        meanwhile = { [self] in
            desk.keep("12", on: page)
            desk.keep("123", on: page)
            #expect(desk.unsaved(on: page) == "123")
        }
        runAll()
        #expect(saved.map(\.ink) == ["1", "123"])
        #expect(saved.last?.from == Canvas(layerID: "layer of 1", strokes: "1"))
        #expect(desk.unsaved(on: page) == nil)
    }

    @Test func aPageNoCanvasWasOpenedOnTakesNothing() {
        desk.keep("1", on: page)
        runAll()
        #expect(saved.isEmpty)
    }

    /// The Hub keeps every version it is sent: the pen that lifts for a moment sends none.
    @Test func whatIsWrittenIsSentOnceThePenRests() {
        desk.open(page, from: nil)
        for ink in ["1", "12"] {
            desk.keep(ink, on: page)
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
        desk.open(page, from: nil)
        desk.keep("1", on: page)
        desk.leave()
        #expect(sent == 0)
        runAll()
        #expect(sent == 1 && saved.count == 1)
        rests.forEach { $0() }
        desk.leave()
        runAll()
        #expect(sent == 1, "nothing was written since")
    }

    /// As the app goes to the background: the time the system gives ends only once the page is on the disk.
    @Test func settlingIsDoneOnceAllIsSavedAndSent() {
        final class Done: @unchecked Sendable { var saves: [Int] = [] }
        let done = Done()
        desk.settle { done.saves.append(0) }
        #expect(done.saves == [0], "nothing is being saved")
        desk.open(page, from: nil)
        desk.keep("1", on: page)
        desk.settle { [self] in done.saves.append(saved.count) }
        #expect(done.saves == [0])
        runAll()
        #expect(done.saves == [0, 1] && sent == 1)
    }

    @Test func whatCouldNotBeSavedStaysAndIsSavedWithTheNextLift() {
        desk.open(page, from: Canvas(layerID: "a", strokes: "0"))
        fails = Broken()
        desk.keep("1", on: page)
        runAll()
        #expect(desk.unsaved(on: page) == "1")
        #expect(desk.troubles(of: "t").map(\.page) == [page] && desk.troubles(of: "u").isEmpty)
        desk.open(page, from: nil)
        #expect(desk.unsaved(on: page) == "1", "the page opened again shows it")

        fails = nil
        desk.keep("12", on: page)
        runAll()
        #expect(saved.map(\.ink) == ["12"] && saved.first?.from == Canvas(layerID: "a", strokes: "0"))
        #expect(desk.troubles(of: "t").isEmpty)
    }

    @Test(arguments: [false, true]) func whatCouldNotBeSavedIsTriedAgain(asTheAppIsLeft: Bool) {
        desk.open(page, from: nil)
        desk.open(second, from: nil)
        fails = Strokes.TooLarge(bytes: 1)
        desk.keep("1", on: page)
        desk.keep("2", on: second)
        runAll()
        #expect(desk.troubles(of: "t").map(\.trouble) == [.tooLarge, .tooLarge])

        fails = nil
        if asTheAppIsLeft { desk.settle {} } else { desk.again() }
        runAll()

        #expect(Set(saved.map(\.ink)) == ["1", "2"] && desk.troubles(of: "t").isEmpty)
    }

    @Test func whatCouldNotBeSavedGoesOnlyAsTheUserLetsGoOfIt() {
        desk.open(page, from: nil)
        desk.open(InkPage(target: "u", number: 1), from: nil)
        fails = Broken()
        desk.keep("1", on: page)
        desk.keep("2", on: InkPage(target: "u", number: 1))
        runAll()

        #expect(desk.troubles().count == 2)
        desk.drop(desk.troubles(of: "t"))

        fails = nil
        desk.again()
        runAll()
        #expect(saved.map(\.ink) == ["2"])
        #expect(desk.unsaved(on: page) == nil)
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
        desk.open(page, from: nil)
        let putDown = { [self] in
            desk.keep("1", on: page)
            return true
        }
        #expect(desk.take(UUID(), putDown: putDown))
        #expect(desk.take(UUID(), putDown: { true }))
        #expect(desk.unsaved(on: page) == "1")
        runAll()
        #expect(saved.map(\.ink) == ["1"])
    }
}
