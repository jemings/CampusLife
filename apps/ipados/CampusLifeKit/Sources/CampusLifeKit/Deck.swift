import Wire

/// A flashcard as this iPad has it (#210, Android's cards/Deck.kt): its front, what the answer says, the evidence it rests
/// on, and every recall of it that counts, the Hub's and those this iPad stored.
public struct StudyCard: Sendable, Hashable, Identifiable {
    public let id: String
    public let front: String
    public let explanation: String?
    public let courseID: String?
    public let mcq: Mcq?
    public let evidence: [Locator]
    let recalls: [Recall]
    /// Those of this iPad that the Hub refused: they are none of recalls.
    let refused: [RefusedRecall]
    /// Nil for a card never recalled.
    public let schedule: Srs.Schedule?

    init(
        id: String, front: String, explanation: String? = nil, courseID: String? = nil, mcq: Mcq? = nil, evidence: [Locator] = [],
        recalls: [Recall] = [], refused: [RefusedRecall] = []
    ) throws {
        self.id = id
        self.front = front
        self.explanation = explanation
        self.courseID = courseID
        self.mcq = mcq
        self.evidence = evidence
        self.recalls = recalls
        self.refused = refused
        schedule = try Srs.schedule(recalls)
    }

    public var lapses: Int64 { schedule?.lapses ?? 0 }

    /// A card never recalled is due at once; one whose next day no calendar holds never is.
    func isDue(_ today: CalendarDate) -> Bool {
        guard let schedule else { return true }
        return schedule.nextOn.map { $0 <= today } ?? false
    }

    /// Where rating the card some time today would leave it: at the day's end, after what it was rated earlier in it. waiting
    /// are its recalls on their way to the store.
    func after(_ rating: Rating, today: CalendarDate, waiting: [Recall] = []) throws -> Srs.Schedule? {
        let tomorrow = DisplayedMinute(date: CalendarDate(daysSinceEpoch: today.daysSinceEpoch + 1), time: .midnight)
        guard let turn = tomorrow.instant else { return nil }
        let at = try Instant(millisecondsSinceEpoch: turn.millisecondsSinceEpoch - 1)
        return try Srs.schedule(recalls + waiting + [Recall(id: "", itemID: id, rating: rating, at: at)])
    }

    func counts(_ recallID: String) -> Bool { recalls.contains { $0.id == recallID } }
}

/// One recall of this iPad that the Hub refused.
struct RefusedRecall: Sendable, Hashable {
    let id: String
    let refusal: Rejection
}

/// An exam to come, on day; nil when it has no date yet.
public struct Exam: Sendable, Hashable, Identifiable {
    public let id: String
    public let title: String
    public let courseID: String
    public let day: CalendarDate?
    let lastDay: CalendarDate?

    init(id: String, title: String, courseID: String, day: CalendarDate?, lastDay: CalendarDate? = nil) {
        self.id = id
        self.title = title
        self.courseID = courseID
        self.day = day
        self.lastDay = lastDay ?? day
    }

    fileprivate func isToCome(_ today: CalendarDate) -> Bool { lastDay.map { $0 >= today } ?? true }
}

public struct StudyCourse: Sendable, Hashable, Identifiable {
    public let id: String
    public let title: String
}

/// The cards this iPad has, by id, and what they are chosen and told by, whatever the day.
struct Cards: Sendable, Hashable {
    var cards: [StudyCard]
    var courses: [StudyCourse] = []
    var exams: [Exam] = []
    /// How many recalls of this iPad the Hub refused: they do not count.
    var refused = 0
    var feed = FeedRead.whole
}

/// Cards as "카드 복습" lists them on today in Seoul, of the course chosen or, with none, of all.
public struct Deck: Sendable, Hashable {
    public struct Upcoming: Sendable, Hashable, Identifiable {
        public let exam: Exam
        /// How many cards its course has.
        public let count: Int

        public var id: String { exam.id }
    }

    public let today: CalendarDate
    /// The courses that have a card or an exam to come, by title.
    public let courses: [StudyCourse]
    /// The course listed; nil for all, as when the one chosen is not here any more.
    public let course: String?
    /// How many cards are listed, due or not.
    public let size: Int
    /// The cards to review today, the longest due first and those never recalled last. One whose answer is on its way to the
    /// store is not among them: it was asked already.
    public let due: [StudyCard]
    /// When the next card is due; nil when none has a day to come.
    public let nextOn: CalendarDate?
    /// The cards got wrong, the most often first.
    public let wrong: [StudyCard]
    /// The exams of today or later, the first first, then those without a date.
    public let exams: [Upcoming]

    private let held: Cards
    private let places: [String: Int]
    /// The recalls on their way to the store, by card.
    private let waiting: [String: [Recall]]

    init(_ held: Cards, today: CalendarDate, course chosen: String? = nil, waiting: [Recall] = []) {
        self.held = held
        self.today = today
        let waiting = Dictionary(grouping: waiting, by: \.itemID)
        self.waiting = waiting
        places = Dictionary(uniqueKeysWithValues: held.cards.enumerated().map { ($1.id, $0) })
        let counts = Dictionary(grouping: held.cards.compactMap(\.courseID)) { $0 }.mapValues(\.count)
        let toCome = held.exams.filter { $0.isToCome(today) }
        let examined = Set(toCome.map(\.courseID))
        courses = held.courses.filter { counts[$0.id] != nil || examined.contains($0.id) }.sorted { ($0.title, $0.id) < ($1.title, $1.id) }
        let course = courses.contains { $0.id == chosen } ? chosen : nil
        self.course = course
        let listed = course == nil ? held.cards : held.cards.filter { $0.courseID == course }
        size = listed.count
        due = listed.filter { waiting[$0.id] == nil && $0.isDue(today) }.sorted { Self.order($0) < Self.order($1) }
        nextOn = listed.compactMap { $0.schedule?.nextOn }.filter { $0 > today }.min()
        wrong = listed.filter { $0.lapses > 0 }.sorted { (-$0.lapses, $0.front, $0.id) < (-$1.lapses, $1.front, $1.id) }
        exams = toCome.filter { course == nil || $0.courseID == course }
            .sorted { ($0.day?.daysSinceEpoch ?? .max, $0.id) < ($1.day?.daysSinceEpoch ?? .max, $1.id) }
            .map { Upcoming(exam: $0, count: counts[$0.courseID] ?? 0) }
    }

    private static func order(_ card: StudyCard) -> (Int, String) { (card.schedule?.nextOn?.daysSinceEpoch ?? .max, card.id) }

    /// How many recalls of this iPad the Hub refused: they do not count.
    public var refused: Int { held.refused }

    /// The cards are read again from the feed's start, as after an epoch change (D24): one missing may still come.
    public var isReadAgain: Bool { held.feed == .again }

    /// The feed was read to its end: a card missing is gone.
    public var isWhole: Bool { held.feed == .whole }

    /// How many cards the store has as due today, of every course, one whose answer is not stored yet among them; none while
    /// they are read again, as the count would be wrong.
    var dueInAll: Int { isReadAgain ? 0 : held.cards.count { $0.isDue(today) } }

    public func card(_ id: String) -> StudyCard? { places[id].map { held.cards[$0] } }

    public func courseTitle(_ id: String?) -> String? { held.courses.first { $0.id == id }?.title }

    /// Where rating card today would leave it; nil when no calendar holds the day's end.
    public func after(_ rating: Rating, of card: StudyCard) -> Srs.Schedule? {
        try? card.after(rating, today: today, waiting: waiting[card.id] ?? [])
    }

    /// The first card of a review past the card after, of course when one is given, and unless every is asked for due today.
    /// A review goes in the order of the ids, which no rating or edit moves, as the Hub's does.
    func next(_ course: String?, every: Bool, after: String = "") -> StudyCard? {
        held.cards.first { $0.id > after && isAsked($0, course, every) }
    }

    /// How many cards a review has left from from on, that one counted.
    func left(_ course: String?, every: Bool, from: String) -> Int {
        held.cards.count { $0.id == from || ($0.id > from && isAsked($0, course, every)) }
    }

    private func isAsked(_ card: StudyCard, _ course: String?, _ every: Bool) -> Bool {
        (course == nil || card.courseID == course) && (every || (waiting[card.id] == nil && card.isDue(today)))
    }
}
