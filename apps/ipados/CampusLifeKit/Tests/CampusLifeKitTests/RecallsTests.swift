import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// The recalls this iPad makes and those of the Hub, and the one schedule they give a card (#66 decisions 2, 4 and 6), case for
/// case with Android's RecallsTest; and what #210 adds: a recall of a card not read back yet, and "확인 필요".
final class RecallsTests {
    static let round = "7a1d6f0e-3c2b-4e5f-9a7b-1c2d3e4f5a61"
    static let otherRound = "7a1d6f0e-3c2b-4e5f-9a7b-1c2d3e4f5a62"
    static let blob = String(repeating: "ab", count: 32)
    static let one = CardRows.id(1)

    let rig: CardsRig
    let now: Instant
    private var wrote = Count()
    private let recalls: Recalls

    final class Count: @unchecked Sendable { var value = 0 }

    init() throws {
        rig = try CardsRig([CardRows.card(1, "스택은?")])
        now = rig.store.clock.now
        let wrote = wrote
        recalls = Recalls(db: rig.store.db, feed: rig.store.sync.feed) { wrote.value += 1 }
    }

    @Test func aRatingIsOneCreateOfARecallInTheOutboxAndCountsAtOnceWithNoHub() throws {
        #expect(try card().schedule == nil)

        #expect(try record(Self.round, 1, .good) == .stored)

        let row = try #require(try rig.pending().first)
        #expect(try rig.pending().count == 1)
        #expect(try CardsRig.data(row) == RecallData(itemID: Self.one, rating: .good, at: now))
        #expect(row.entityID.wholeMatch(of: #/[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}/#) != nil)
        #expect(wrote.value == 1)
        #expect(try card().recalls.map(\.id) == [row.entityID])
        #expect(try card().schedule?.nextOn == day("2026-03-05"))
    }

    @Test func aCardRatedTwiceInOneReviewCountsOnceByTheFirstAndAgainInAnother() throws {
        #expect(try record(Self.round, 1, .again) == .stored)
        #expect(try record(Self.round, 1, .again, later: 200) == .already)
        #expect(try card().lapses == 1)

        #expect(try record(Self.otherRound, 1, .again, later: 60_000) == .stored)
        #expect(try card().lapses == 2)
        #expect(wrote.value == 2)
    }

    @Test func twoPressesAtOneMomentOnTwoThreadsCountOnce() throws {
        let gate = rig.gate, recalls = recalls, answer = answer(Self.round, 1, .again)
        let both = Both()
        DispatchQueue.concurrentPerform(iterations: 2) { _ in
            gate.betweenPassesQuietly { both.add(recalls.record([answer]).map { try? $0.get() }) }
        }

        #expect(Set(both.all) == [.stored, .already])
        #expect(try rig.pending().count == 1)
    }

    @Test func aRecallTheHubSendsBackCountsOnceWithThisIPadsOwnAndOneFromAnotherDeviceWithIt() throws {
        _ = try record(Self.round, 1, .good)
        let own = try #require(try rig.pending().first)
        try rig.answer(.applied)
        #expect(try card().recalls.count == 1)

        try rig.pull([
            CardRows.recall(own.entityID, card: 1, "good", "2026-03-04T01:00:00.000Z"),
            CardRows.recall(50, card: 1, "again", "2026-03-01T01:00:00.000Z"),
        ])

        #expect(try rig.store.state(of: own.mutationID) == .settled)
        #expect(Set(try card().recalls.map(\.id)) == [own.entityID, CardRows.id(50)])
        #expect(try card().schedule?.lapses == 1)
        #expect(try card().schedule?.reps == 1)
        // The Hub gave the card back to an iPad that already counted that press: it still counts it once.
        #expect(try record(Self.round, 1, .again) == .already)
    }

    @Test func aCardDeletedPurgedOrNeverHereTakesNoRatingAndNothingIsQueued() throws {
        try rig.pull([CardRows.purged(1), CardRows.card(2, "큐는?", deleted: true)])

        for gone in 1...3 { #expect(try record(Self.round, gone, .good) == .gone) }

        #expect(try rig.pending().isEmpty)
        #expect(wrote.value == 0)
        #expect(try recalls.cards().cards.isEmpty)
    }

    /// "is told by its reason, and is forgotten once read": both in "확인 필요" here (#210 decision 8).
    @Test func aRecallTheHubRefusedDoesNotCountIsToldByItsReasonAndIsForgottenOnceRead() throws {
        try rig.pull([CardRows.card(2, "큐는?")])
        _ = try record(Self.round, 1, .good)
        _ = try record(Self.round, 2, .good)
        let sent = try rig.pending()
        try rig.store.sync.onResults(zip(sent, [RejectReason.schema, .linkTargetMissing]).map {
            MutationResult(mutationID: $0.mutationID, result: .rejected, reason: $1)
        })

        let cards = try recalls.cards()
        #expect(cards.cards.map(\.recalls.count) == [0, 0])
        #expect(cards.cards.allSatisfy { $0.schedule == nil })
        #expect(cards.refused == 2)

        let rejected = Rejected(db: rig.store.db, ink: rig.store.ink)
        let shown = try rejected.shown().sorted { $0.seq < $1.seq }
        #expect(shown.map(\.card) == ["스택은?", "큐는?"])
        #expect(shown.map(\.why) == [
            "이 iPad의 시계가 Hub보다 하루 넘게 빨랐습니다. 날짜와 시간을 맞추고 다시 복습하세요.", "그 카드가 Hub에서 지워졌습니다.",
        ])
        #expect(try rejected.discard(shown[0]) == .dropped)
        #expect(try recalls.cards().refused == 1)
    }

    @Test func aRecallTheHubTookAndHasNotSentBackYetStaysAndTakesNoOther() throws {
        _ = try record(Self.round, 1, .good)
        let own = try #require(try rig.pending().first)
        try rig.answer(.applied)

        #expect(try record(Self.round, 1, .again) == .already)

        #expect(try rig.store.state(of: own.mutationID) == .acked)
        #expect(try rig.pending().isEmpty)
    }

    /// One recall of an id is kept: moved to another Hub, the refused one would be sent again beside the one in its place.
    @Test func aCardWhoseRecallTheHubRefusedIsRatedAgainInTheSameReviewInThePlaceOfTheOneRefused() throws {
        _ = try record(Self.round, 1, .again, later: 2 * 86_400_000)
        let refused = try #require(try rig.pending().first)
        try rig.answer(.rejected, .schema)

        #expect(try record(Self.round, 1, .good) == .stored)

        let again = try #require(try rig.pending().first)
        #expect(again.entityID == refused.entityID)
        #expect(again.mutationID != refused.mutationID, "the Hub answers a Mutation it refused as it did")
        #expect(try CardsRig.data(again) == RecallData(itemID: Self.one, rating: .good, at: now))
        #expect(try rig.store.db.outboxRows(entity: "recall").count == 1)
        #expect(try recalls.cards().refused == 0)
        #expect(try card().schedule?.reps == 1)
        #expect(try card().lapses == 0)
        #expect(try record(Self.round, 1, .again) == .already)
    }

    /// D24: the cache goes, and what this iPad made goes to the restored Hub again; the card's day does not move meanwhile.
    @Test func afterTheHubsEpochChangedARecallIsSentAgainAndCountsOnceItsCardIsHere() throws {
        _ = try record(Self.round, 1, .good)
        let own = try #require(try rig.pending().first)
        try rig.answer(.applied)
        try rig.pull([])

        try rig.store.sync.epochChanged(StoreFixture.epoch2)

        #expect(try recalls.cards() == Cards(cards: [], feed: .again))
        #expect(try rig.pending().map(\.mutationID) == [own.mutationID])
        #expect(try rig.pending().map(\.body) == [own.body])
        try rig.pull([CardRows.card(1, "스택은?")])
        #expect(try recalls.cards().feed == .whole)
        #expect(try card().schedule?.nextOn == day("2026-03-05"))
    }

    /// The card was on screen as the user answered; whether the Hub still has it is the Hub's to say.
    @Test func whileTheCardsAreReadAgainAnAnswerToOneNotHereYetIsQueued() throws {
        try rig.store.sync.epochChanged(StoreFixture.epoch2)

        #expect(try record(Self.round, 1, .good) == .stored)
        #expect(try recalls.cards().cards.isEmpty)

        try rig.pull([CardRows.card(1, "스택은?")])
        #expect(try card().schedule?.nextOn == day("2026-03-05"))
    }

    /// The process ended as the feed was read again, and the next one has not reached the Hub.
    @Test func anEmptyCacheThatWasNeverReadIsReadAgainInTheNextProcessToo() throws {
        try rig.store.sync.epochChanged(StoreFixture.epoch2)
        try rig.startAgain()

        #expect(rig.store.sync.feed.read == .unknown)
        #expect(try rig.recalls.cards().feed == .again)
    }

    /// Half the rows may be from before: no card is said to be gone by them, nor the feed to be here whole.
    @Test func whatIsReadAsTheFeedChangesIsReadAgain() {
        let feed = Feed()
        for (before, during) in [(FeedRead.whole, FeedRead.again), (.again, .whole)] {
            feed.set(before)
            #expect(feed.over { feed.set(during) }.1 == .again)
            #expect(feed.over {}.1 == during)
        }
    }

    @Test func aCardIsReadWithItsAnswerItsEvidenceAndItsCourseAndFieldsThatDoNotReadLeaveOutThemselvesAlone() throws {
        let page: JSONValue = .object(["v": .integer(1), "kind": .string("pdf_page"), "blob": .string(Self.blob), "page": .integer(3)])
        let refs: JSONValue = .array([
            .object(["key": .string("1"), "locators": .array([page, .object(["v": .integer(1), "kind": .string("pdf_page")])])]),
            .object(["key": .string("2")]),
        ])
        func mcq(_ choices: JSONValue, _ answer: Int64) -> JSONValue { .object(["choices": choices, "answer": .integer(answer)]) }
        let choices = JSONValue.array([.string("FIFO"), .string("LIFO")])
        try rig.pull([
            CardRows.course(10, "자료구조"),
            CardRows.card(1, "스택은?", course: 10, explanation: "마지막에 넣은 것", fields: ["mcq": mcq(choices, 1), "refs": refs]),
            CardRows.card(2, "큐는?", explanation: " \n", fields: ["mcq": mcq(choices, 2)]),
            CardRows.card(3, "트리는?", fields: ["mcq": mcq(.string("FIFO"), 0)]),
        ])

        let read = try recalls.cards()

        let card = try #require(read.cards.first)
        #expect(card.explanation == "마지막에 넣은 것")
        #expect(card.mcq.map { $0.choices[Int($0.answer)] } == "LIFO")
        #expect(card.courseID == CardRows.ds)
        #expect(card.evidence == [.pdfPage(blob: Self.blob, page: 3, box: nil)])
        #expect(read.cards.map(\.id) == [CardRows.id(1), CardRows.id(2)])
        #expect(read.cards.last?.mcq == nil, "an answer past its choices is none")
        #expect(read.cards.last?.explanation == nil)
    }

    @Test func anExamIsOnTheDaysTheAgendaGivesIt() throws {
        // 23:30 in Seoul, and one without a date.
        try rig.pull([CardRows.exam(20, "중간", course: 10, startsAt: "2026-04-20T14:30:00.000Z"), CardRows.exam(21, "기말", course: 10)])

        #expect(try recalls.cards().exams == [
            Exam(id: CardRows.id(20), title: "중간", courseID: CardRows.ds, day: day("2026-04-20")),
            Exam(id: CardRows.id(21), title: "기말", courseID: CardRows.ds, day: nil),
        ])
    }

    @Test func theIDOfARecallIsOfItsReviewAndItsCard() {
        #expect(Recalls.recallID(Self.round, Self.one) == Recalls.recallID(Self.round, Self.one))
        #expect(Recalls.recallID(Self.round, Self.one) != Recalls.recallID(Self.otherRound, Self.one))
        #expect(Recalls.recallID(Self.round, Self.one) != Recalls.recallID(Self.round, CardRows.id(2)))
    }

    /// Prints what a read of many cards costs, which each answer and each pass asks for on a queue of its own.
    @Test func manyCardsAreReadWhileThePassWaitsForTheHub() throws {
        try rig.pull((1...2000).map { CardRows.card($0, "앞면 \($0)", course: 10 + $0 % 5) })
        try rig.pull((1...20_000).map {
            CardRows.recall(100_000 + $0, card: 1 + $0 % 2000, $0 % 7 == 0 ? "again" : "good", "2026-02-\($0 % 18 + 10)T01:00:00.000Z")
        })
        rig.gate.hold()
        let from = ContinuousClock.now
        let cards = try recalls.cards()
        let read = ContinuousClock.now
        let deck = Deck(cards, today: day("2026-03-04"))
        print("RecallsTests: 2000 cards and 20000 recalls read in \(read - from), listed in \(ContinuousClock.now - read)")
        rig.gate.release()
        #expect(deck.size == 2000)
    }

    private final class Both: @unchecked Sendable {
        private let lock = NSLock()
        private(set) var all: [Recalls.Recorded] = []

        func add(_ recorded: [Recalls.Recorded?]) {
            lock.lock()
            all += recorded.compactMap { $0 }
            lock.unlock()
        }
    }

    private func answer(_ round: String, _ at: Int, _ rating: Rating, later milliseconds: Int64 = 0) -> Recalls.Answer {
        let at_ = (try? Instant(millisecondsSinceEpoch: now.millisecondsSinceEpoch + milliseconds)) ?? now
        return Recalls.Answer(round: round, cardID: CardRows.id(at), front: "", rating: rating, at: at_)
    }

    private func record(_ round: String, _ at: Int, _ rating: Rating, later milliseconds: Int64 = 0) throws -> Recalls.Recorded {
        try #require(recalls.record([answer(round, at, rating, later: milliseconds)]).first).get()
    }

    private func card() throws -> StudyCard { try #require(try recalls.cards().cards.first { $0.id == Self.one }) }
}

extension AgendaModelTests.HeldGate {
    fileprivate func betweenPassesQuietly(_ body: () -> Void) { try? betweenPasses(body) }
}
