import Testing
import Wire

@testable import CampusLifeKit

/// What is due, in what order a review goes, and what each answer does to a card's next day (#66 decisions 4 and 8), case for
/// case with Android's DeckTest; and what an answer on its way to the store changes (#210 decision 5).
final class DeckTests {
    static let ds = "course ds"
    static let la = "course la"
    static let today = day("2026-03-04")

    private var recalls = 0

    @Test func aCardIsDueFromTheDayItsRecallsSayOneNeverRecalledAtOnceAndOneWithNoDayToComeNever() throws {
        let good = try card("a", [try good("2026-03-02T01:00:00.000Z")])
        #expect(good.schedule?.nextOn == day("2026-03-03"))

        #expect(!good.isDue(day("2026-03-02")))
        #expect(good.isDue(day("2026-03-03")))
        #expect(good.isDue(day("2026-03-09")))
        #expect(try card("b").isDue(Self.today))
        let never = try card("c", [try self.good("9999-12-31T14:00:00.000Z")])
        #expect(never.schedule != nil)
        #expect(never.schedule?.nextOn == nil)
        #expect(!never.isDue(day("9999-12-31")))
    }

    /// 23:59 and 00:01 in Seoul are both 14 to 16 o'clock UTC of one day.
    @Test func theDayOfARecallIsSeouls() throws {
        #expect(try card("a", [try good("2026-03-02T14:59:00.000Z")]).schedule?.nextOn == day("2026-03-03"))
        #expect(try card("a", [try good("2026-03-02T15:01:00.000Z")]).schedule?.nextOn == day("2026-03-04"))
    }

    @Test func whatEachAnswerDoesIsAsItsRecallWouldBeCountedAndAPassBeforeTheDayMovesNothing() throws {
        // Due on 3/2 again, after a first pass on 3/1: the second pass goes 6 days.
        let due = try card("a", [try good("2026-03-01T01:00:00.000Z")])
        let days = try Rating.allCases.map { try due.after($0, today: day("2026-03-02"))?.nextOn }
        #expect(days == [day("2026-03-03"), day("2026-03-08"), day("2026-03-08"), day("2026-03-08")])

        let early = try card("a", [try good("2026-03-01T01:00:00.000Z"), try good("2026-03-02T01:00:00.000Z")])
        for pass in [Rating.hard, .good, .easy] { #expect(try early.after(pass, today: day("2026-03-05")) == early.schedule) }
        #expect(try early.after(.again, today: day("2026-03-05"))?.nextOn == day("2026-03-06"))
    }

    @Test func theDueAreListedTheLongestDueFirstAndTheNewLastAndTheWrongTheMostOftenFirst() throws {
        let deck = Deck(Cards(cards: [
            try card("a"),
            try card("b", [try again("2026-03-02T01:00:00.000Z")]),
            try card("c", [try again("2026-03-01T01:00:00.000Z"), try again("2026-03-01T02:00:00.000Z")]),
            try card("d", [try good("2026-03-04T00:00:00.000Z")]),
        ]), today: Self.today)

        #expect(deck.due.map(\.id) == ["c", "b", "a"])
        #expect(deck.wrong.map(\.id) == ["c", "b"])
        #expect(deck.wrong.map(\.lapses) == [2, 1])
        #expect(deck.nextOn == day("2026-03-05"))
        #expect(deck.dueInAll == 3)
    }

    @Test func aReviewGoesByIDOverTheDueOrOverEveryCardOfACourseOrOfAll() throws {
        let deck = Deck(Cards(cards: [
            try card("a", course: Self.ds), try card("b", [try good("2026-03-04T00:00:00.000Z")], course: Self.ds),
            try card("c", course: Self.la), try card("d", course: Self.ds),
        ]), today: Self.today)

        #expect(walk(deck, nil, every: false) == ["a", "c", "d"])
        #expect(walk(deck, Self.ds, every: false) == ["a", "d"])
        #expect(walk(deck, Self.ds, every: true) == ["a", "b", "d"])
        #expect(deck.left(Self.ds, every: true, from: "a") == 3)
        #expect(deck.left(Self.ds, every: false, from: "d") == 1)
        // The one asked about counts though it is not due any more, as after midnight or another device's review.
        #expect(deck.left(Self.ds, every: false, from: "b") == 2)
    }

    @Test func aCourseListsItsOwnAndOneThatIsGoneListsAll() throws {
        let cards = [try card("a", course: Self.ds), try card("b", course: Self.la)]
        let courses = [
            StudyCourse(id: Self.la, title: "선형대수"), StudyCourse(id: Self.ds, title: "자료구조"), StudyCourse(id: "none", title: "카드 없는 과목"),
        ]

        let chosen = Deck(Cards(cards: cards, courses: courses), today: Self.today, course: Self.ds)
        #expect(chosen.due.map(\.id) == ["a"])
        #expect(chosen.dueInAll == 2)
        #expect(chosen.courses.map(\.title) == ["선형대수", "자료구조"])

        let gone = Deck(Cards(cards: cards, courses: Array(courses.prefix(1))), today: Self.today, course: Self.ds)
        #expect(gone.course == nil)
        #expect(gone.due.map(\.id) == ["a", "b"])
    }

    @Test func theExamsOfTodayAndLaterAreListedByDayThoseWithoutOneLastAndPastOnesNot() throws {
        let yesterday = day("2026-03-03")
        let exams = [
            Exam(id: "undated", title: "기말", courseID: Self.ds, day: nil),
            Exam(id: "later", title: "중간", courseID: Self.la, day: day("2026-04-20")),
            Exam(id: "today", title: "퀴즈", courseID: Self.ds, day: Self.today),
            Exam(id: "going", title: "실기", courseID: Self.ds, day: yesterday, lastDay: Self.today),
            Exam(id: "past", title: "지난 퀴즈", courseID: Self.ds, day: yesterday),
        ]
        let cards = [try card("a", course: Self.ds), try card("b", [try good("2026-03-04T00:00:00.000Z")], course: Self.ds)]

        let deck = Deck(Cards(cards: cards, exams: exams), today: Self.today)

        #expect(deck.exams.map(\.id) == ["going", "today", "later", "undated"])
        #expect(deck.exams.map(\.count) == [2, 2, 0, 2])
    }

    @Test func whileTheCardsAreReadAgainNoneIsCountedAsDue() throws {
        let deck = Deck(Cards(cards: [try card("a")], feed: .again), today: Self.today)

        #expect(deck.isReadAgain)
        #expect(deck.dueInAll == 0)
    }

    /// It was asked already, and the count of what the store has as due does not say that it is stored.
    @Test func aCardWhoseAnswerIsOnItsWayToTheStoreIsNotAskedAgainAndCountsAsDue() throws {
        let deck = Deck(Cards(cards: [try card("a"), try card("b")]), today: Self.today, waiting: [
            Recall(id: "r", itemID: "a", rating: .again, at: try Instant(parsing: "2026-03-04T01:00:00.000Z")),
        ])

        #expect(deck.due.map(\.id) == ["b"])
        #expect(walk(deck, nil, every: false) == ["b"])
        #expect(walk(deck, nil, every: true) == ["a", "b"])
        #expect(deck.dueInAll == 2)
        #expect(deck.card("a")?.schedule == nil)
        #expect(deck.after(.good, of: try #require(deck.card("a")))?.lapses == 1)
    }

    private func walk(_ deck: Deck, _ course: String?, every: Bool) -> [String] {
        var found: [String] = []
        while let next = deck.next(course, every: every, after: found.last ?? "") { found.append(next.id) }
        return found
    }

    private func card(_ id: String, _ recalls: [Recall] = [], course: String? = nil) throws -> StudyCard {
        try StudyCard(id: id, front: "front of \(id)", courseID: course, recalls: recalls)
    }

    private func good(_ at: String) throws -> Recall { try recall(.good, at) }

    private func again(_ at: String) throws -> Recall { try recall(.again, at) }

    private func recall(_ rating: Rating, _ at: String) throws -> Recall {
        recalls += 1
        return Recall(id: "recall \(recalls)", itemID: "", rating: rating, at: try Instant(parsing: at))
    }
}

func day(_ text: String) -> CalendarDate {
    guard let day = try? CalendarDate(parsing: text) else { preconditionFailure("\(text) is no date") }
    return day
}
