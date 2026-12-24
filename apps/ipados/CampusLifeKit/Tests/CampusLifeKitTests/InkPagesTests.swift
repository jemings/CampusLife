import Foundation
import Testing

@testable import CampusLifeKit

/// What the pages on the screen draw of their handwriting, and what they say of what is not here (#17 PR6).
final class InkPagesTests: @unchecked Sendable {
    typealias Page = InkPages.Page

    var ink: [Int64: PageInk] = [:]
    var here: Set<String> = []
    var opened: [String: MaterialFiles.Opened] = [:]
    var asked: [String] = []
    var told: [Int64: Page] = [:]
    var meanwhile: (() -> Void)?
    /// Whether what comes is gone at once.
    var vanishes = false

    lazy var pages: InkPages = {
        let pages = InkPages(
            target: "t",
            read: { [unowned self] page in
                guard let ink = ink[page.number] else { throw StoreError.gone("no page") }
                return ink
            },
            file: { [unowned self] in here.contains($0) ? Self.file($0) : nil },
            open: { [unowned self] sha256, stopped in
                asked.append(sha256)
                meanwhile?()
                if stopped() { throw CancellationError() }
                let answer = opened[sha256] ?? .unavailable(.offline)
                if case .ready = answer, !vanishes { here.insert(sha256) }
                return answer
            },
            run: { $0() }
        )
        pages.changed = { [unowned self] in told[$0] = $1 }
        return pages
    }()

    static func file(_ sha256: String) -> URL { URL(filePath: "/copies/\(sha256)") }

    private func page(_ layers: [(String, PageInk.Look)], own: String? = nil) -> PageInk {
        PageInk(layers: layers.map { PageInk.Layer(id: $0.0, look: $0.1) }, own: own, others: 0, conflicts: 0, refused: 0)
    }

    @Test func aPageOnTheScreenIsDrawnAndWhatIsNotHereIsFetched() {
        ink[1] = page([("a", .overlay("A")), ("b", .drawing("B"))], own: "b")
        ink[2] = page([("c", .overlay("C"))])
        here = ["B"]
        opened["A"] = .ready(Self.file("A"))

        pages.appear(1)

        #expect(asked == ["A"], "the pages off the screen ask for nothing")
        #expect(told[1]?.layers.map(\.file) == [.overlay(Self.file("A")), .drawing(Self.file("B"))])
        #expect(told[1]?.missing == nil && told[1]?.own == "b" && told[2] == nil)
    }

    @Test func aPageTellsWhatTheUserCanDoAboutIt() {
        ink[1] = PageInk(layers: [], own: nil, others: 1, conflicts: 2, refused: 3)
        pages.appear(1)
        #expect(told[1] == InkPages.Page(others: 1, conflicts: 2, refused: 3))
    }

    @Test func aPageSaysThatItsHandwritingIsOnItsWay() {
        ink[1] = page([("a", .overlay("A"))])
        meanwhile = { [self] in #expect(told[1]?.missing == .coming && told[1]?.layers.isEmpty == true) }
        pages.appear(1)
        #expect(asked == ["A"])
    }

    /// Asked again after a pass that reached the Hub, or by the user, and not at each save.
    @Test func whatDidNotComeIsSaidAndAskedForAgainOnlyWhenTold() {
        ink[1] = page([("a", .overlay("A"))])
        pages.appear(1)
        #expect(told[1]?.missing == .unavailable(.offline))

        pages.reload()
        #expect(asked == ["A"])
        opened["A"] = .ready(Self.file("A"))
        pages.reload(again: true)

        #expect(asked == ["A", "A"] && told[1]?.missing == nil && told[1]?.layers.count == 1)
    }

    @Test func whatTheHubHasNotDrawnIsNotSaidToBeNoHandwriting() {
        ink[1] = page([("a", .notDrawn)])
        pages.appear(1)
        #expect(told[1] == Page(missing: .notDrawn))
    }

    /// Another Device writes on: until the Hub drew it anew, the page shows it as it was and says so.
    @Test(arguments: [PageInk.Look.notDrawn, .overlay("A2")]) func aLayerThatChangedShowsAsItWasUntilItsNewLookIsHere(look: PageInk.Look) {
        ink[1] = page([("a", .overlay("A"))])
        here = ["A"]
        pages.appear(1)
        ink[1] = page([("a", look)])

        pages.reload()

        #expect(told[1]?.layers.map(\.sha256) == ["A"] && told[1]?.showsBefore == true && told[1]?.missing != nil)
        here.insert("A2")
        ink[1] = page([("a", .overlay("A2"))])
        pages.reload(again: true)
        #expect(told[1]?.layers.map(\.sha256) == ["A2"] && told[1]?.showsBefore == false && told[1]?.missing == nil)
    }

    /// Of several reasons the page says the one the user can act on.
    @Test func thePageSaysFirstWhatTheUserCanActOn() {
        ink[1] = page([("a", .notDrawn), ("b", .overlay("B")), ("c", .notDrawn)])
        pages.appear(1)
        #expect(told[1]?.missing == .unavailable(.offline))
    }

    @Test func aPageThatCouldNotBeReadStaysAsItWas() {
        ink[1] = page([("a", .overlay("A"))])
        here = ["A"]
        pages.appear(1)
        ink[1] = nil
        pages.reload()
        #expect(told[1]?.layers.count == 1)
    }

    @Test func aPageOffTheScreenIsReadNoMore() {
        ink[1] = page([])
        pages.appear(1)
        pages.disappear(1)
        ink[1] = page([("a", .overlay("A"))])
        pages.reload()
        #expect(asked.isEmpty && told[1] == Page())
    }

    @Test func aClosedDocumentFetchesAndTellsNothingMore() {
        ink[1] = page([("a", .overlay("A")), ("b", .overlay("B"))])
        meanwhile = { [self] in
            told = [:]
            pages.close()
        }
        pages.appear(1)
        #expect(asked == ["A"] && told.isEmpty)
    }

    /// Its copy went before it could be read, as with a clear: it is said, and not fetched over and over.
    @Test func aFileThatIsGoneAsSoonAsItCameIsAskedForOnce() {
        ink[1] = page([("a", .overlay("A"))])
        opened["A"] = .ready(Self.file("A"))
        meanwhile = { [self] in if asked.count > 3 { opened["A"] = .unavailable(.offline) } }
        vanishes = true

        pages.appear(1)

        #expect(asked == ["A"] && told[1]?.missing == .unavailable(.cleared))
    }

    /// The reads run beside each other: one that began before another is told before it.
    @Test func anOlderReadIsNotToldAfterANewerOne() throws {
        final class Reads: @unchecked Sendable {
            let lock = NSLock(), first = DispatchSemaphore(value: 0), release = DispatchSemaphore(value: 0), done = DispatchSemaphore(value: 0)
            var count = 0, told: [Int] = []
            func next() -> Int {
                lock.lock()
                defer { lock.unlock() }
                count += 1
                return count
            }
            func tell(_ number: Int) {
                lock.lock()
                told.append(number)
                lock.unlock()
                done.signal()
            }
        }
        let reads = Reads()
        let pages = InkPages(target: "t", read: { _ in
            let mine = reads.next()
            if mine == 1 {
                reads.first.signal()
                _ = reads.release.wait(timeout: .now() + 0.5)
            }
            return PageInk(layers: [], own: nil, others: 0, conflicts: mine, refused: 0)
        }, file: { _ in nil }, open: { _, _ in .unavailable(.offline) }, run: { work in Thread.detachNewThread { work() } })
        pages.changed = { reads.tell($1.conflicts) }
        pages.appear(1)
        #expect(reads.first.wait(timeout: .now() + 10) == .success)
        pages.reload()
        if reads.done.wait(timeout: .now() + 0.3) == .success { Issue.record("the newer read was told first") }
        reads.release.signal()
        for _ in 0..<2 { _ = reads.done.wait(timeout: .now() + 10) }
        #expect(reads.told == [1, 2])
    }
}
