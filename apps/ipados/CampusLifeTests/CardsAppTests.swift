import CampusLifeKit
import Foundation
import SwiftUI
import Testing
import UIKit
import Wire

@testable import CampusLife

/// "카드 복습" in the app (#210): its answers behind a pass that holds the store and as the app is left, each window's own
/// review, today read again, and its words. The rules are the kit's, tested there.
@MainActor
@Suite(.serialized)
final class CardsAppTests {
    static let first = UITestHub.cards[0]
    static let second = UITestHub.cards[1]

    let cardTime = AgendaAppTests.CheckTime()
    let told = AgendaAppTests.Told()
    let directory: URL
    let parts: Parts
    let clock: AgendaAppTests.SetClock
    let services: AppServices

    /// The three cards of the seeded Hub pulled, on 2026-03-05 in Seoul.
    init() async throws {
        let launch = try UITestHub.launch("seeded", trouble: "has-cards")
        directory = launch.directory
        parts = try StorageScreenTests.parts(launch)
        launch.started(parts)
        _ = try parts.link.sync(allowLarge: true)
        let clock = try AgendaAppTests.SetClock("2026-03-05T00:00:00.000Z")
        self.clock = clock
        services = AppServices(
            parts: parts, opened: launch.inbox, wake: Wake(), routes: ItemRoutes(), now: { clock.now },
            timer: AgendaAppTests.AsleepTimer(), cardTime: cardTime, announcer: Announcer(post: { [told] in told.tell($0) }), permission: { .refused }
        )
        services.cards.reload()
        try #require(try await eventually { services.cards.state.dueToday == 3 })
    }

    deinit {
        try? FileManager.default.removeItem(at: directory)
    }

    func eventually(_ check: () -> Bool) async throws -> Bool {
        for _ in 0..<200 {
            if check() { return true }
            try await Task.sleep(for: .milliseconds(50))
        }
        return check()
    }

    /// The store as a pass holds it, until what this gives is signalled.
    func holdTheStore() async -> DispatchSemaphore {
        let link = parts.link, release = DispatchSemaphore(value: 0)
        await withCheckedContinuation { taken in
            DispatchQueue.global().async {
                try? link.betweenPasses {
                    taken.resume()
                    release.wait()
                }
            }
        }
        return release
    }

    func rate(_ card: String, _ rating: Rating, in window: CardsWindowScreen) throws {
        try #require(window.state.round?.card == card)
        window.reveal(card)
        window.rate(card, rating)
    }

    /// Whatever screen asked is gone by then, as SwiftUI lets go of a window closed.
    @Test func anAnswerGivenDuringAPassHoldsBackgroundTimeUntilItIsStoredThoughItsWindowIsGone() async throws {
        var window: CardsWindowScreen? = services.cards.window()
        window?.start(.init(course: nil, every: false))
        let release = await holdTheStore()
        #expect(cardTime.steps.isEmpty)

        try rate(Self.first, .good, in: try #require(window))
        // Asked for in the press itself: the app may leave right after it.
        #expect(cardTime.steps == ["begin"])
        #expect(window?.state.round?.card == Self.second)
        #expect(services.cards.state.storing == 1)
        weak let isThere = window
        window = nil
        #expect(isThere == nil)

        cardTime.expired?()
        services.cards.lookAgain()
        #expect(cardTime.steps == ["begin", "end 7", "begin"])

        release.signal()
        #expect(try await eventually { cardTime.steps == ["begin", "end 7", "begin", "end 7"] })
        #expect(try await eventually { services.cards.state.dueToday == 2 })
        #expect(services.cards.state.storing == 0)
    }

    @Test func eachWindowHasItsOwnReviewWhichIsKeptForWhenItIsMadeAgain() async throws {
        let first = services.cards.window(), second = services.cards.window()
        first.choose(UITestHub.course)
        first.start(.init(course: UITestHub.course, every: false))
        #expect(second.state.round == nil)
        #expect(second.state.course == nil)
        try rate(Self.first, .again, in: first)
        first.reveal(Self.second)
        #expect(try await eventually { second.state.deck?.due.count == 2 })

        let again = services.cards.window()
        again.restore(nil)
        #expect(again.state.round == nil)
        again.restore(first.state.kept)

        #expect(again.state.open == first.state.open)
        #expect(again.state.open?.card == Self.second)
        #expect(again.state.open?.isRevealed == true)
        #expect(again.state.course == UITestHub.course)
    }

    @Test func theCardsDueAreCountedAgainWhenTheClockIsSetAndWhenTheAppComesToTheFront() async throws {
        let window = services.cards.window()
        window.start(.init(course: nil, every: false))
        try rate(Self.first, .good, in: window)
        #expect(try await eventually { services.cards.state.dueToday == 2 })

        try clock.set("2026-03-05T15:00:00.000Z")
        NotificationCenter.default.post(name: .NSSystemClockDidChange, object: nil)
        #expect(try await eventually { services.cards.state.dueToday == 3 })

        try clock.set("2026-03-05T14:00:00.000Z")
        await services.becameActive()
        #expect(services.cards.state.dueToday == 2)
    }

    @Test func aRatingSaysWhenTheCardComesBackAndADayItsYearOnlyWhenItIsAnother() throws {
        let deck = try #require(services.cards.window().state.deck)
        let card = try #require(deck.card(Self.first))
        #expect(Rating.allCases.map { "\(CardWords.name($0)) \(CardWords.next($0, of: card, in: deck))" } == [
            "다시 내일", "어려움 내일", "보통 내일", "쉬움 내일",
        ])
        #expect(CardWords.answer(of: card) == "하나")

        let today = try CalendarDate(parsing: "2026-12-30")
        #expect(try ["2026-12-30", "2026-12-31", "2027-01-01", "2026-03-09"].map { CardWords.day(try CalendarDate(parsing: $0), on: today) } == [
            "오늘", "내일", "2027년 1월 1일", "3월 9일",
        ])
    }

    /// The Hub refused a review of the first card, and every screen has read so.
    func refuse(shownIn window: CardsWindowScreen) async throws -> Rejected.Entry {
        try parts.link.betweenPasses {
            let db = try SQLiteConnection(path: directory.appending(path: "store.db").path)
            try db.execute(script: """
                PRAGMA busy_timeout = 5000;
                INSERT INTO mutation_outbox (mutation_id, op, entity, entity_id, body, state, result, answered_at_ms, retries) VALUES (
                    'c39e3daf-17e9-4fbc-9dff-17d9fba3c5e7', 'create', 'recall', 'd4af4eb0-28fa-40cd-8e00-28eafcb4d6f8',
                    '{"mutation_id":"c39e3daf-17e9-4fbc-9dff-17d9fba3c5e7","op":"create","entity":"recall","id":"d4af4eb0-28fa-40cd-8e00-28eafcb4d6f8","data":{"item_id":"\(Self.first)","rating":"good","at":"2026-03-08T00:00:00.000Z"}}',
                    'rejected', '{"mutation_id":"c39e3daf-17e9-4fbc-9dff-17d9fba3c5e7","result":"rejected","reason":"schema"}', 1772668800000, 0
                );
                """)
        }
        services.reload()

        #expect(try await eventually { services.rejected.entries.count == 1 && window.state.deck?.refused == 1 })
        return try #require(services.rejected.entries.first)
    }

    /// The refused review is named by its card, with why; the way there is in "카드 복습".
    @Test func aReviewTheHubRefusedIsNamedInWhatIsToBeChecked() async throws {
        let entry = try await refuse(shownIn: services.cards.window())

        #expect(RejectedView.what(entry) == "카드 복습 기록 · 트리의 뿌리는 몇 개인가?")
        #expect(entry.why == "이 iPad의 시계가 Hub보다 하루 넘게 빨랐습니다. 날짜와 시간을 맞추고 다시 복습하세요.")
        #expect(services.cards.state.dueToday == 3)
    }

    /// No screen is drawn: the count goes whatever the window shows.
    @Test func aRefusedReviewDroppedInWhatIsToBeCheckedLeavesTheCountOfTheCards() async throws {
        let window = services.cards.window()
        let entry = try await refuse(shownIn: window)

        services.rejected.discard(entry)

        #expect(try await eventually { services.rejected.entries.isEmpty })
        #expect(try await eventually { window.state.deck?.refused == 0 })
    }

    func draw(_ window: CardsWindowScreen) throws -> UIWindow {
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let shown = UIWindow(windowScene: scene)
        shown.rootViewController = UIHostingController(rootView: CardsView(
            screen: services.cards, window: window, announcer: services.announcer, jump: { _ in }, toItem: { _ in }, toRejected: {}
        ).environment(\.scenePhase, .active))
        shown.isHidden = false
        return shown
    }

    func change(_ script: String) throws {
        try SQLiteConnection(path: directory.appending(path: "store.db").path).execute(script: "PRAGMA busy_timeout = 5000; \(script)")
    }

    func deleting(_ cards: [String]) -> String {
        "DELETE FROM entity_cache WHERE entity = 'item' AND id IN (\(cards.map { "'\($0)'" }.joined(separator: ",")));"
    }

    /// Rates cards one after another behind a pass, and script changes the store before it takes them.
    func rate(_ cards: [String], in window: CardsWindowScreen, before script: String) async throws {
        let release = await holdTheStore()
        defer { release.signal() }
        for card in cards { try rate(card, .good, in: window) }
        try change(script)
    }

    /// Those that go together are one line, told once though two windows show it; one more is told with the line as it is then.
    @Test func answersWhoseCardsWereDeletedAreOneLineToldOnceAsEachMoreComes() async throws {
        let window = services.cards.window()
        let shown = [try draw(window), try draw(services.cards.window())]
        defer { shown.forEach { $0.isHidden = true } }
        window.start(.init(course: nil, every: false))

        try await rate([Self.first, Self.second], in: window, before: deleting([Self.first, Self.second]))
        #expect(try await eventually { told.texts == ["카드가 지워져서 답 2개를 저장하지 않았습니다."] })
        try await rate([UITestHub.cards[2]], in: window, before: deleting([UITestHub.cards[2]]))
        #expect(try await eventually { told.texts.last == "카드가 지워져서 답 3개를 저장하지 않았습니다." })
        services.cards.forget(services.cards.state.gone)

        #expect(try await eventually { services.cards.state.gone.isEmpty })
        #expect(told.texts.count == 2)
    }

    /// The store failed the first and found the second deleted; stored again, the first is found deleted too and is listed before it.
    @Test func anAnswerFoundDeletedAfterALaterOneIsToldToo() async throws {
        let window = services.cards.window()
        let shown = [try draw(window), try draw(services.cards.window())]
        defer { shown.forEach { $0.isHidden = true } }
        window.start(.init(course: nil, every: false))
        let second = try #require(window.state.deck?.card(Self.second)).front

        try await rate([Self.first, Self.second], in: window, before: """
            CREATE TRIGGER full BEFORE INSERT ON mutation_outbox BEGIN SELECT RAISE(ABORT, 'database or disk is full'); END;
            \(deleting([Self.second]))
            """)
        #expect(try await eventually { told.texts.contains(CardWords.gone([second])) })
        #expect(services.cards.state.failed == 1)
        try change("DROP TRIGGER full; \(deleting([Self.first]))")
        services.cards.storeAgain()

        let both = "카드가 지워져서 답 2개를 저장하지 않았습니다."
        #expect(try await eventually { told.texts.last == both })
        #expect(services.cards.state.gone.map(\.front).last == second)
        services.cards.forget(services.cards.state.gone)
        #expect(try await eventually { services.cards.state.gone.isEmpty })
        #expect(told.texts.count { $0 == both } == 1)
        #expect(told.texts.last == both)
    }

    @Test func aCardDeletedIsNamedInOneLineOfAtMostFortyCharactersOfItsFront() {
        #expect(CardWords.gone(["큐는?"]) == "‘큐는?’ 카드는 지워져서 답을 저장하지 않았습니다.")
        #expect(CardWords.gone(["먼저 나오는 것은?\r\n\r\n1. 스택\n2.  큐\r"]) == "‘먼저 나오는 것은? 1. 스택 2. 큐’ 카드는 지워져서 답을 저장하지 않았습니다.")
        #expect(CardWords.gone([String(repeating: "가\n", count: 21)]).hasPrefix("‘\(String(repeating: "가 ", count: 20))…’"))
        #expect(CardWords.gone([String(repeating: "가", count: 41)]).hasPrefix("‘\(String(repeating: "가", count: 40))…’"))
    }
}
