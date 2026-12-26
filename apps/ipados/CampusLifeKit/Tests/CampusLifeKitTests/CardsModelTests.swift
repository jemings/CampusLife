import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// A review as it goes: each press counts once, and the card asked about is the review's own (#66 decisions 4 and 8), case for
/// case with Android's CardsModelTest; and what is this iPad's own (#210): an answer goes on at once and is stored behind the
/// pass that holds the store, and each window has its own review.
final class CardsModelTests {
    typealias R = CardRows

    static let earlier = "2026-03-04T00:30:00.000Z"

    let rig: CardsRig
    var window: CardsWindow { rig.window }
    var model: CardsModel { rig.model }

    init() throws {
        rig = try CardsRig([
            R.course(10, "자료구조"), R.course(11, "선형대수"),
            R.card(1, "스택은?", course: 10), R.card(2, "큐는?", course: 10), R.card(3, "기저는?", course: 11),
        ])
    }

    // MARK: as on Android

    @Test func aReviewAsksEachCardDueOnceInOneOrderAndEndsWithHowManyWereRated() throws {
        begin()
        #expect(try rig.round.card == R.id(1))
        #expect(try rig.round.front == "스택은?")
        #expect(try !rig.round.isRevealed)
        #expect(window.state.left(of: try rig.round) == 3)

        try rate(1, .good)
        #expect(try rig.round.card == R.id(2))
        #expect(try !rig.round.isRevealed)
        #expect(window.state.stored(of: try rig.round) == 1)
        window.skip(R.id(2))
        try rate(3, .again)

        #expect(try rig.round.card == nil)
        #expect(window.state.stored(of: try rig.round) == 2)
        let now = rig.store.clock.now
        #expect(try rig.recorded() == [RecallData(itemID: R.id(1), rating: .good, at: now), RecallData(itemID: R.id(3), rating: .again, at: now)])
        // The one skipped is due still, and those rated are not by the time the end is told.
        #expect(try rig.deck.due.map(\.id) == [R.id(2)])
        #expect(window.state.due(after: try rig.round) == 1)
    }

    @Test func aCardIsRatedOnlyOnceItWasTurnedAndAPressOnACardThatIsGoneByIsNoneOnTheNext() throws {
        begin()
        window.rate(R.id(1), .good)
        #expect(try rig.round.card == R.id(1))
        try rate(1, .good)

        window.rate(R.id(1), .good)
        window.reveal(R.id(1))
        window.skip(R.id(1))
        rig.settle()

        #expect(try rig.round.card == R.id(2))
        #expect(try !rig.round.isRevealed)
        #expect(try rig.recorded().count == 1)
    }

    @Test func pressedTwiceBeforeTheStoreAnswersCountsOnce() throws {
        begin()
        rig.gate.hold()
        try rig.rate(1, .again)
        window.rate(R.id(1), .easy)
        window.skip(R.id(1))
        #expect(try rig.round.card == R.id(2))
        rig.gate.release()
        rig.settle()

        #expect(try rig.recorded().map(\.rating) == [.again])
        #expect(window.state.stored(of: try rig.round) == 1)
    }

    /// The review went on by then, so the answer is kept here to be stored again.
    @Test func aFullDiskIsToldAndTheAnswerIsStoredOnceThereIsRoom() throws {
        begin()
        try rig.fillTheDisk()
        try rate(1, .hard)
        #expect(model.state.failed == 1)
        #expect(!model.state.isStoring)
        #expect(window.state.stored(of: try rig.round) == 0)
        #expect(try rig.recorded().isEmpty)
        #expect(try rig.deck.due.map(\.id) == [R.id(1), R.id(2), R.id(3)], "it is due still")

        try rig.freeTheDisk()
        model.storeAgain()
        rig.settle()

        #expect(model.state.failed == 0)
        #expect(window.state.stored(of: try rig.round) == 1)
        #expect(try rig.recorded() == [RecallData(itemID: R.id(1), rating: .hard, at: rig.store.clock.now)])
    }

    @Test func aCardDeletedOrPurgedAsItIsAskedAboutTakesNoRatingAndTheReviewGoesOnPastIt() throws {
        begin()
        window.reveal(R.id(1))
        try rig.pull([R.card(1, "스택은?", course: 10, deleted: true), R.purged(2)])
        window.rate(R.id(1), .good)
        rig.settle()

        #expect(try rig.round.card == R.id(1))
        #expect(try rig.round.front == "스택은?")
        #expect(try face() == .isMissing(id: R.id(1), front: "스택은?", isDeleted: true))
        #expect(try rig.recorded().isEmpty)
        window.skip(R.id(1))

        #expect(try rig.round.card == R.id(3))
        try rate(3, .good)
        #expect(window.state.stored(of: try rig.round) == 1)
    }

    /// A pull that brings a card before it, a recall of it from another device, an edit of it, and midnight.
    @Test func nothingThatComesMeanwhilePutsAnotherCardUnderTheFinger() throws {
        begin()
        try rate(1, .good)
        window.reveal(R.id(2))
        try rig.pull([R.card(0, "새 카드", course: 10), R.card(2, "큐란?", course: 10), R.recall(50, card: 2, "good", Self.earlier)])
        #expect(try rig.card(2).schedule != nil)
        #expect(try rig.card(2).front == "큐란?")
        #expect(try rig.round.card == R.id(2))
        #expect(try rig.round.isRevealed)

        try rig.store.clock.advance(days: 1)
        model.lookAgain()
        #expect(try rig.deck.today == day("2026-03-05"))
        #expect(try rig.round.card == R.id(2))
        #expect(try rig.round.isRevealed)
        try rate(2, .good)

        #expect(try rig.round.card == R.id(3))
        #expect(try rig.card(2).recalls.count == 2)
        #expect(try rig.card(2).schedule?.nextOn == day("2026-03-11"))
    }

    @Test func theCardsDueTurnWithTheDayInSeoul() throws {
        try rig.pull([R.recall(50, card: 1, "good", Self.earlier)])
        #expect(try rig.deck.due.map(\.id) == [R.id(2), R.id(3)])
        #expect(model.state.dueToday == 2)

        // 23:59:59 and then midnight in Seoul.
        try rig.store.clock.advance(milliseconds: 14 * 3_600_000 - 1000)
        rig.timer.advance(by: 14 * 3_600_000 - 1000)
        #expect(try rig.deck.today == day("2026-03-04"))
        try rig.store.clock.advance(milliseconds: 1000)
        rig.timer.advance(by: 1000)

        #expect(try rig.deck.today == day("2026-03-05"))
        #expect(try rig.deck.due.map(\.id) == [R.id(1), R.id(2), R.id(3)])
        #expect(model.state.dueToday == 3)
    }

    @Test func beforeAnExamEveryCardOfTheCourseIsAskedAPassBeforeItsDayMovesNothingAndAgainDoes() throws {
        try rig.pull([R.recall(50, card: 1, "good", Self.earlier), R.recall(51, card: 2, "good", Self.earlier)])
        window.start(.init(course: R.ds, every: false))
        #expect(window.state.round == nil, "none of the course is due")
        #expect(window.state.question == .hasNone)

        window.start(.init(course: R.ds, every: true))
        #expect(window.state.question == nil)
        try rate(1, .easy)
        try rate(2, .again)

        #expect(try rig.round.card == nil)
        #expect(try rig.card(1).schedule?.nextOn == day("2026-03-05"))
        #expect(try rig.card(1).schedule?.reps == 1)
        #expect(try rig.card(2).schedule?.reps == 0)
        #expect(try rig.card(2).lapses == 1)
    }

    @Test func aCourseChosenListsAndReviewsItsOwn() throws {
        window.choose(R.la)
        #expect(try rig.deck.course == R.la)
        #expect(try rig.deck.due.map(\.id) == [R.id(3)])

        window.start(.init(course: R.la, every: false))
        try rate(3, .good)

        #expect(try rig.round.card == nil)
    }

    @Test func aReviewSetAsideGoesOnWhereItWasAndOneAtItsEndIsOver() throws {
        begin()
        try rate(1, .good)
        window.reveal(R.id(2))
        let before = try rig.round

        window.close()
        #expect(window.state.open == nil)
        #expect(window.state.round == before)
        window.resume()
        #expect(window.state.open == before)
        window.skip(R.id(2))
        window.skip(R.id(3))
        window.close()

        #expect(window.state.round == nil)
        #expect(window.state.kept == nil)
    }

    @Test func whatAProcessLeavesBehindComesBackAsItWas() throws {
        window.choose(R.ds)
        window.start(.init(course: R.ds, every: true))
        try rate(1, .good)
        window.reveal(R.id(2))
        let before = window.state
        let kept = try #require(before.kept)

        try rig.startAgain(kept)

        #expect(window.state.course == before.course)
        #expect(window.state.open == before.open)
        #expect(window.state.stored(of: try rig.round) == 1)
        try rig.startAgain("{")
        #expect(window.state.round == nil)
    }

    /// The process ended after the store took the rating and before the window was kept as it went on.
    @Test func aCardWhoseRatingWasStoredAsTheProcessEndedIsNotAskedAgain() throws {
        begin()
        window.reveal(R.id(1))
        let kept = try #require(window.state.kept)
        window.rate(R.id(1), .again)
        rig.settle()

        try rig.startAgain(kept)

        #expect(try rig.round.card == R.id(2))
        #expect(try !rig.round.isRevealed)
        #expect(window.state.stored(of: try rig.round) == 1)
        #expect(try rig.recorded().count == 1)
    }

    /// The iPad's clock was ahead, and a pass brought the Hub's refusal before the app was opened again (D41).
    @Test func aCardWhoseRatingTheHubRefusedAfterTheProcessEndedTakesAnotherAndOnlyThenDoesTheReviewGoOn() throws {
        begin()
        window.reveal(R.id(1))
        let kept = try #require(window.state.kept)
        window.rate(R.id(1), .again)
        rig.settle()
        let refused = try #require(try rig.pending().first)
        try rig.answer(.rejected, .schema)

        try rig.startAgain(kept)
        #expect(try rig.round.card == R.id(1))
        #expect(window.state.refusal(in: try rig.round) == .reason(.schema))
        #expect(try rig.deck.refused == 1)
        #expect(try rig.card(1).schedule == nil)
        try rate(1, .good)

        #expect(try rig.recorded().map(\.rating) == [.good])
        #expect(try rig.pending().first?.entityID == refused.entityID)
        #expect(try rig.deck.refused == 0)
        #expect(try rig.round.card == R.id(2))
        #expect(window.state.stored(of: try rig.round) == 1)
    }

    /// D24: the cache is emptied under a review; the card asked about is neither gone nor passed over, and no end is told.
    @Test func whileTheCardsAreReadAgainAReviewWaitsAndGoesOnOnceTheyAreHere() throws {
        begin()
        try rate(1, .good)
        window.reveal(R.id(2))
        let before = try rig.round

        try rig.store.sync.epochChanged(StoreFixture.epoch2)
        rig.read()
        #expect(try face() == .isReadAgain)
        #expect(model.state.dueToday == 0)
        window.rate(R.id(2), .good)
        window.skip(R.id(2))
        #expect(try rig.round == before)
        window.start(.init(course: nil, every: false))
        #expect(window.state.question == .isReadAgain)
        window.end(.isReadAgain)
        #expect(window.state.question == nil)
        #expect(try rig.round == before, "none begins meanwhile")

        try rig.pull([R.card(1, "스택은?")], hasMore: true)
        #expect(try rig.deck.isReadAgain)
        #expect(model.state.dueToday == 0)
        window.skip(R.id(2))
        #expect(try rig.round == before)

        try rig.page([R.card(2, "큐는?"), R.card(3, "기저는?")])
        rig.read()
        #expect(try !rig.deck.isReadAgain)
        #expect(model.state.dueToday == 2)
        #expect(try rig.round == before)
        #expect(try face() == .asks(try rig.card(2)))

        try rate(2, .good)
        #expect(try rig.round.card == R.id(3))
        #expect(window.state.stored(of: try rig.round) == 2)
        #expect(try rig.card(1).schedule?.nextOn == day("2026-03-05"), "what was rated before counts still")
    }

    /// A review at its end says so of cards that may come yet no more than one under way does.
    @Test func aReviewAtItsEndTellsNoEndWhileTheCardsAreReadAgain() throws {
        begin()
        for card in 1...3 { try rate(card, .good) }
        #expect(try face() == .ended)
        #expect(window.state.stored(of: try rig.round) == 3)

        try rig.store.sync.epochChanged(StoreFixture.epoch2)
        rig.read()

        #expect(try face() == .isReadAgain)
    }

    @Test func eachReviewIsItsOwnSoACardIsRatedOnceInEach() throws {
        begin()
        let first = try rig.round.id
        try rate(1, .again)
        window.start(.init(course: R.ds, every: true))
        #expect(window.state.question == .quits(front: "큐는?", .init(course: R.ds, every: true)))
        #expect(try rig.round.id == first)
        window.end(.quits(front: "큐는?", .init(course: R.ds, every: true)))
        #expect(window.state.question == nil)
        #expect(try rig.round.id == first)
        window.start(.init(course: R.ds, every: true))
        window.quit(for: .init(course: R.ds, every: true))
        #expect(window.state.question == nil)

        #expect(try rig.round.id != first)
        try rate(1, .again)

        #expect(try rig.card(1).recalls.count == 2)
        #expect(try rig.card(1).lapses == 2)
    }

    @Test func anIPadMoreThanADayAheadOfTheHubIsToldOfUntilItsClockIsSetRight() throws {
        #expect(!model.state.isDeviceAhead)
        rig.hub.hear(try Instant(parsing: "2026-03-02T01:00:00.000Z"))
        #expect(model.state.isDeviceAhead)

        try rig.store.clock.advance(days: -2)
        model.lookAgain()

        #expect(!model.state.isDeviceAhead)
    }

    // MARK: answers behind a pass (#210 decision 5)

    @Test func whileAPassHoldsTheStoreEachAnswerGoesOnAtOnceAndNoneIsSaidToBeStored() throws {
        begin()
        rig.gate.hold()
        try rig.rate(1, .good)
        try rig.rate(2, .again)
        try rig.rate(3, .easy)
        rig.read()

        #expect(try rig.round.card == nil)
        #expect(window.state.stored(of: try rig.round) == 0)
        #expect(model.state.isStoring)
        #expect(model.state.storing == 3)
        #expect(try rig.pending().isEmpty)
        #expect(try rig.deck.due.isEmpty, "each was asked already")
        #expect(model.state.dueToday == 3, "none is stored")
        #expect(try (1...3).allSatisfy { try rig.card($0).schedule == nil })

        // What another device wrote shows meanwhile.
        try rig.pull([R.card(4, "새 카드")])
        #expect(try rig.deck.due.map(\.id) == [R.id(4)])

        let asked = rig.gate.came
        rig.gate.release()
        rig.settle()

        #expect(try rig.recorded().map(\.itemID) == [R.id(1), R.id(2), R.id(3)])
        #expect(try rig.recorded().map(\.rating) == [.good, .again, .easy])
        #expect(window.state.stored(of: try rig.round) == 3)
        #expect(model.state.storing == 0)
        #expect(!model.state.isStoring)
        #expect(model.state.dueToday == 1)
        // The next pass may hold the store for as long again.
        #expect(rig.gate.came - asked <= 1)
    }

    /// The store has it, and the cards as shown have not: it is neither asked again nor said to be due no more.
    @Test func anAnswerStoredAndNotReadBackYetIsOnItsWayStill() throws {
        begin()
        try rig.pull([R.recall(50, card: 2, "good", Self.earlier)])
        try rig.store.db.connection.execute(script: "UPDATE entity_cache SET data = '{' WHERE id = '\(R.id(3))'")
        try rate(1, .good)

        #expect(model.state.unread != nil)
        #expect(try rig.pending().count == 1)
        #expect(model.state.storing == 1)
        #expect(!model.state.isStoring)
        #expect(try rig.deck.due.map(\.id) == [R.id(3)])
        #expect(window.state.stored(of: try rig.round) == 0)

        try rig.pull([R.card(3, "기저는?", course: 11)])
        #expect(model.state.unread == nil)
        #expect(model.state.storing == 0)
        #expect(window.state.stored(of: try rig.round) == 1)
    }

    /// It has a next day from the review before, whether this answer is stored or not.
    @Test func anAnswerThatWaitsIsNotCountedAsStoredThoughItsCardWasReviewedBefore() throws {
        try rig.pull([R.recall(50, card: 1, "good", "2026-03-01T00:30:00.000Z")])
        begin()
        rig.gate.hold()
        try rig.rate(1, .good)
        rig.read()
        #expect(try rig.card(1).schedule != nil)
        #expect(window.state.stored(of: try rig.round) == 0)

        rig.gate.release()
        rig.settle()
        #expect(window.state.stored(of: try rig.round) == 1)
    }

    /// The limit decision 5 writes down: the answer is lost, and nothing says otherwise.
    @Test func anAnswerNotStoredAsTheProcessEndsIsLostAndItsCardIsDueAgain() throws {
        begin()
        rig.gate.hold()
        try rig.rate(1, .good)
        let kept = try #require(window.state.kept)

        try rig.startAgain(kept)

        #expect(try rig.recorded().isEmpty)
        #expect(try rig.round.card == R.id(2))
        #expect(window.state.stored(of: try rig.round) == 0)
        #expect(try rig.deck.due.map(\.id) == [R.id(1), R.id(2), R.id(3)])
        window.skip(R.id(2))
        window.skip(R.id(3))
        #expect(window.state.due(after: try rig.round) == 3)
    }

    /// SwiftUI lets go of a window's object as soon as it is off the screen.
    @Test func anAnswerIsStoredThoughItsWindowAndTheModelAreLetGoOfRightAfterThePress() throws {
        let clock = rig.store.clock
        let writes = OrderedStoreWork(gate: rig.gate), reads = OrderedStoreWork(gate: Ungated())
        var model: CardsModel? = CardsModel(data: rig.recalls, writes: writes, reads: reads, hub: rig.hub, now: { clock.now }, timer: rig.timer)
        model?.reload()
        reads.idle()
        var window = model?.window()
        window?.start(.init(course: nil, every: false))
        rig.gate.hold()
        try rig.rate(1, .good, in: try #require(window))
        weak let isThere = window
        window = nil
        model = nil
        #expect(isThere == nil)

        rig.gate.release()
        writes.idle()

        #expect(try rig.recorded().map(\.itemID) == [R.id(1)])
    }

    /// What the user read of goes, and one that came since stays.
    @Test func anAnswerWhoseCardWasDeletedBeforeItWasStoredIsSaidNotToBe() throws {
        begin()
        rig.gate.hold()
        try rig.rate(1, .good)
        try rig.rate(2, .good)
        try rig.pull([R.card(1, "스택은?", course: 10, deleted: true), R.card(2, "큐는?", course: 10, deleted: true)])
        rig.gate.release()
        rig.settle()

        #expect(try rig.recorded().isEmpty)
        let read = model.state.gone
        #expect(read.map(\.front) == ["스택은?", "큐는?"])
        #expect(model.state.storing == 0)
        #expect(window.state.stored(of: try rig.round) == 0)

        rig.gate.hold()
        try rig.rate(3, .good)
        try rig.pull([R.card(3, "기저는?", course: 11, deleted: true)])
        rig.gate.release()
        rig.settle()
        model.forget(read)
        #expect(model.state.gone.map(\.front) == ["기저는?"])
        model.forget(model.state.gone)
        #expect(model.state.gone.isEmpty)
    }

    /// "다시 저장" would do nothing for it.
    @Test func anAnswerWhoseCardIsGoneIsNotCountedAsFailedToo() throws {
        begin()
        rig.gate.hold()
        try rig.rate(1, .good)
        try rig.pull([R.card(1, "스택은?", course: 10, deleted: true)])
        rig.gate.release()
        rig.settle()

        #expect(model.state.gone.count == 1)
        #expect(model.state.failed == 0)
    }

    @Test func anAnswerTheStoreFailsTakesNoOtherOfItsHoldWithIt() throws {
        begin()
        let first = Recalls.recallID(try rig.round.id, R.id(1))
        try rig.store.db.connection.execute(script: """
            CREATE TRIGGER one BEFORE INSERT ON mutation_outbox WHEN NEW.entity_id = '\(first)' BEGIN SELECT RAISE(ABORT, 'full'); END;
            """)
        rig.gate.hold()
        try rig.rate(1, .good)
        try rig.rate(2, .good)
        rig.gate.release()
        rig.settle()

        #expect(model.state.failed == 1)
        #expect(try rig.recorded().map(\.itemID) == [R.id(2)])
    }

    /// The pass that held the store was cut off as it read the feed again.
    @Test func anAnswerThatWaitedWhileTheCardsWereEmptiedIsStoredAndCountsOnceItsCardIsBack() throws {
        begin()
        rig.gate.hold()
        try rig.rate(1, .good)
        try rig.store.sync.epochChanged(StoreFixture.epoch2)
        rig.gate.release()
        rig.settle()
        #expect(try rig.recorded().map(\.itemID) == [R.id(1)])
        #expect(model.state.gone.isEmpty)

        try rig.pull([R.card(1, "스택은?"), R.card(2, "큐는?"), R.card(3, "기저는?")])

        #expect(window.state.stored(of: try rig.round) == 1)
        #expect(try rig.deck.due.map(\.id) == [R.id(2), R.id(3)])
    }

    /// A window made again at the card asks about it in the same review: one counts, by the later answer.
    @Test func aNewAnswerInTheSameReviewTakesThePlaceOfOneTheStoreFailed() throws {
        begin()
        let kept = try #require(window.state.kept)
        try rig.fillTheDisk()
        try rate(1, .hard)
        try rate(2, .hard)
        let again = model.window()
        again.restore(kept)
        #expect(again.state.round?.id == (try rig.round.id))
        try rig.rate(1, .good, in: again)
        rig.settle()
        #expect(model.state.failed == 2)

        try rig.freeTheDisk()
        model.storeAgain()
        rig.settle()

        #expect(try rig.recorded().map(\.itemID) == [R.id(2), R.id(1)])
        #expect(try rig.recorded().map(\.rating) == [.hard, .good])
    }

    /// Stored, both would count: the store's failure does not make one of them less.
    @Test func anAnswerTheStoreFailedStaysThoughAnotherReviewAnswersItsCard() throws {
        let second = model.window()
        for window in [window, second] { window.start(.init(course: nil, every: false)) }
        try rig.fillTheDisk()
        try rate(1, .again)
        #expect(model.state.failed == 1)
        try rig.rate(1, .good, in: second)
        rig.settle()
        #expect(model.state.failed == 2)

        try rig.freeTheDisk()
        model.storeAgain()
        rig.settle()

        #expect(try rig.recorded().map(\.rating) == [.again, .good])
        #expect(try rig.card(1).lapses == 1)
        #expect(model.state.failed == 0)
    }

    /// CardsView tells VoiceOver of a failure by this count.
    @Test func eachFailureOfTheStoreIsToldApart() throws {
        begin()
        try rig.fillTheDisk()
        try rate(1, .good)
        #expect(model.state.failures == 1)
        model.storeAgain()
        rig.settle()
        #expect(model.state.failures == 2)
    }

    /// The answer is stored after the cards were read and before that read lands: the read does not have it.
    @Test func anAnswerStoredWhileTheCardsWereReadIsOnItsWayUntilTheNextRead() throws {
        let clock = rig.store.clock, afterwards = AfterwardsGate()
        let writes = OrderedStoreWork(gate: rig.gate), reads = OrderedStoreWork(gate: afterwards)
        let model = CardsModel(data: rig.recalls, writes: writes, reads: reads, hub: rig.hub, now: { clock.now }, timer: rig.timer)
        model.reload()
        reads.idle()
        let window = model.window()
        window.start(.init(course: nil, every: false))
        let isRead = DispatchSemaphore(value: 0), lands = DispatchSemaphore(value: 0)
        afterwards.once {
            isRead.signal()
            lands.wait()
        }
        model.reload()
        isRead.wait()
        try rig.rate(1, .good, in: window)
        writes.idle()
        #expect(model.state.storing == 1)

        // The first read lands, and the one the write asked for is held.
        let isReadAgain = DispatchSemaphore(value: 0), landsAgain = DispatchSemaphore(value: 0)
        afterwards.once {
            isReadAgain.signal()
            landsAgain.wait()
        }
        lands.signal()
        isReadAgain.wait()
        #expect(model.state.storing == 1)
        #expect(window.state.deck?.due.map(\.id) == [R.id(2), R.id(3)])
        landsAgain.signal()
        reads.idle()

        #expect(model.state.storing == 0)
        #expect(window.state.stored(of: try #require(window.state.round)) == 1)
    }

    /// The model as the app makes it.
    @Test func theModelTheAppMakesReadsTheCardsWhileAPassHoldsTheStore() async throws {
        rig.gate.hold()
        defer { rig.gate.release() }
        let clock = rig.store.clock
        let model = CardsModel(data: rig.recalls, gate: rig.gate, hub: rig.hub, now: { clock.now }, timer: rig.timer)
        model.reload()
        for _ in 0..<100 where model.state.dueToday != 3 { try await Task.sleep(for: .milliseconds(20)) }
        #expect(model.state.dueToday == 3)
    }

    /// Each time the app comes to the front would leave one more timer behind.
    @Test func theTurnOfTheDayIsLookedAtOnceHoweverOftenTheClockWas() throws {
        for _ in 0..<3 { model.lookAgain() }
        let changes = Changes()
        model.changed = { changes.count += 1 }

        // Midnight in Seoul.
        try rig.store.clock.advance(milliseconds: 14 * 3_600_000)
        rig.timer.advance(by: 14 * 3_600_000)

        #expect(try rig.deck.today == day("2026-03-05"))
        #expect(changes.count == 1)
    }

    // MARK: what is asked before a review

    @Test func aReviewOfNoCardIsNotAskedToTakeThePlaceOfTheOneGoingOn() throws {
        try rig.pull([R.recall(50, card: 3, "good", Self.earlier)])
        begin()
        let before = try rig.round

        window.start(.init(course: R.la, every: false))

        #expect(window.state.question == .hasNone)
        #expect(try rig.round == before)
    }

    @Test func anAlertThatClosesLeavesTheQuestionThatCameSince() throws {
        window.start(.init(course: "none", every: true))
        #expect(window.state.question == .hasNone)
        window.end(.isReadAgain)
        #expect(window.state.question == .hasNone)
        window.end(.hasNone)
        #expect(window.state.question == nil)
    }

    // MARK: the feed read from its start (decision 7)

    /// The process ended before the first page; the next one reads it page by page.
    @Test func aFeedReadFromItsStartByTheNextProcessIsReadAgainUntilItsLastPage() throws {
        begin()
        let kept = try #require(window.state.kept)
        try rig.store.sync.epochChanged(StoreFixture.epoch2)
        try rig.startAgain(kept)
        try rig.pull([R.card(1, "스택은?")], hasMore: true)

        #expect(model.state.dueToday == 0)
        window.skip(R.id(1))
        #expect(try face() == .isReadAgain)

        try rig.page([R.card(2, "큐는?")])
        rig.read()
        #expect(model.state.dueToday == 2)
    }

    /// The process ended after it stored the answer and before the window was kept as it went on, and the Hub was restored since.
    @Test func aReviewRestoredAtACardAnsweredDoesNotEndByTheFirstPageOfTheCardsReadAgain() throws {
        begin()
        let kept = try #require(window.state.kept)
        try rate(1, .good)
        try rig.store.sync.epochChanged(StoreFixture.epoch2)
        try rig.startAgain(kept)
        try rig.pull([R.card(1, "스택은?")], hasMore: true)
        #expect(try rig.round.card == R.id(1))

        try rig.page([R.card(2, "큐는?"), R.card(3, "기저는?")])
        rig.read()
        #expect(try rig.round.card == R.id(2))
    }

    /// The process ended after the first page: the next one does not know that the rest may bring the card still.
    @Test func aCardMissingBeforeTheFeedWasReadToItsEndInThisProcessIsNotSaidToBeDeleted() throws {
        begin()
        let kept = try #require(window.state.kept)
        try rig.store.sync.epochChanged(StoreFixture.epoch2)
        try rig.pull([R.card(2, "큐는?")], hasMore: true)
        try rig.startAgain(kept)

        #expect(try face() == .isMissing(id: R.id(1), front: "스택은?", isDeleted: false))
    }

    @Test func afterTheHubIsChangedACardIsNotSaidToBeDeleted() throws {
        begin()
        try rig.store.sync.changeHub()
        model.reload()
        rig.read()

        #expect(try face() == .isReadAgain)
    }

    // MARK: two windows (#210 decision 4)

    @Test func eachWindowHasItsOwnCourseAndReviewAndSharesWhatWasAnswered() throws {
        let second = model.window()
        window.choose(R.ds)
        #expect(second.state.course == nil)
        begin()
        second.start(.init(course: nil, every: false))
        #expect(try rig.round.id != second.state.round?.id)

        try rig.rate(1, .good)
        rig.settle()
        // The card under the finger there stays, and an answer to it is another review's.
        #expect(second.state.round?.card == R.id(1))
        #expect(second.state.deck?.due.map(\.id) == [R.id(2), R.id(3)])
        try rig.rate(1, .again, in: second)
        rig.settle()
        #expect(try rig.card(1).recalls.count == 2)
        second.close()
        #expect(window.state.open?.card == R.id(2))

        window.skip(R.id(2))
        window.close()
        window.start(.init(course: nil, every: false))
        window.quit(for: .init(course: nil, every: false))
        #expect(try rig.round.card == R.id(2), "one answered in another window is due no more")
    }

    private final class Changes: @unchecked Sendable { var count = 0 }

    /// A gate that is always open, and once does what the test says after what it let through is done.
    private final class AfterwardsGate: StoreGate, @unchecked Sendable {
        private let lock = NSLock()
        private var next: (() -> Void)?

        func once(_ next: @escaping () -> Void) { lock.withLock { self.next = next } }

        func betweenPasses<T>(_ body: () throws -> T) throws -> T {
            let done = try body()
            let next = lock.withLock {
                defer { self.next = nil }
                return self.next
            }
            next?()
            return done
        }
    }

    private func face() throws -> CardsWindow.Face { try #require(window.state.face(of: try rig.round)) }

    private func begin() { window.start(.init(course: nil, every: false)) }

    /// Turns the card numbered at and rates it, and waits for the store.
    private func rate(_ at: Int, _ rating: Rating) throws {
        try rig.rate(at, rating)
        rig.settle()
    }
}

/// Reviews against a pass that waits for the Hub, with the device's own link (#210 decision 5).
@Suite(.serialized) final class CardsBesideAPassTests {
    typealias R = CardRows

    let rig: LinkRig
    let model: CardsModel
    let window: CardsWindow
    let writes: OrderedStoreWork
    let reads = OrderedStoreWork(gate: Ungated())

    init() throws {
        let rig = try LinkRig()
        self.rig = rig
        for card in 1...3 { rig.first.write("item", R.id(card), try #require(R.card(card, "카드 \(card)").data)) }
        _ = try rig.link.pair(hubURL: LinkRig.first, secret: FakeHub.secret, expectedHubID: FakeHub.hubID, deviceName: "test")
        _ = try rig.link.sync(allowLarge: true)
        let clock = rig.store.clock
        writes = OrderedStoreWork(gate: rig.link)
        let link = rig.link!
        model = CardsModel(
            data: Recalls(db: rig.db, feed: rig.sync.feed, wrote: { link.wrote() }), writes: writes, reads: reads,
            hub: HubClock(now: { clock.now }, elapsedMs: { 0 }), now: { clock.now }, timer: ManualTimer()
        )
        window = model.window()
        model.reload()
        reads.idle()
    }

    /// The Hub answers nothing for as long as the test says; then it is not reached at all; then it is, twice over.
    @Test func aReviewGoesOnWhileTheHubDoesNotAnswerAndEachAnswerReachesItOnce() throws {
        let asked = DispatchSemaphore(value: 0), answers = DispatchSemaphore(value: 0), ended = DispatchSemaphore(value: 0)
        rig.first.once({ $0.path == "/v1/changes" }) { _ in
            asked.signal()
            answers.wait()
            throw FakeHub.ConnectionCut()
        }
        let link = rig.link!
        nonisolated(unsafe) let passing = link
        Thread.detachNewThread {
            _ = try? passing.sync(allowLarge: true)
            ended.signal()
        }
        asked.wait()

        let from = ContinuousClock.now
        window.start(.init(course: nil, every: false))
        try answer(1, .good)
        try answer(2, .again)
        #expect(ContinuousClock.now - from < .seconds(1))
        #expect(model.state.storing == 2)
        #expect(window.state.stored(of: try #require(window.state.round)) == 0)
        answers.signal()
        ended.wait()
        settle()
        #expect(window.state.stored(of: try #require(window.state.round)) == 2)
        #expect(rig.schedule.asked.syncs > 0)

        rig.first.once({ _ in true }, FakeHub.cut)
        #expect(try link.sync(allowLarge: true) == .hubNotReached)
        try answer(3, .easy)
        settle()

        // The Hub takes them, and its answer is lost on the way.
        let hub = rig.first
        rig.first.once({ $0.path == "/v1/mutations" }) { request in
            _ = try hub.send(request)
            throw FakeHub.ConnectionCut()
        }
        #expect(try link.sync(allowLarge: true) == .hubNotReached)
        #expect(try link.sync(allowLarge: true) == .synced())
        #expect(try link.sync(allowLarge: true) == .synced())

        let round = try #require(window.state.round)
        for (card, rating) in [(1, "good"), (2, "again"), (3, "easy")] {
            #expect(hub.row("recall", Recalls.recallID(round.id, R.id(card)))?["rating"] == .string(rating))
        }
        #expect(try rig.db.cachedRows(entity: "recall").count == 3)
        #expect(try rig.db.outboxRows(entity: "recall").allSatisfy { $0.state == TransferState.settled.column })
    }

    private func answer(_ card: Int, _ rating: Rating) throws {
        try #require(window.state.round?.card == R.id(card))
        window.reveal(R.id(card))
        window.rate(R.id(card), rating)
    }

    private func settle() {
        writes.idle()
        reads.idle()
    }
}
