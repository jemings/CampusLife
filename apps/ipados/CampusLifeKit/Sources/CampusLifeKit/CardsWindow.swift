import Foundation
import Wire

/// What one window of "카드 복습" has of its own (#210 decision 4): the course chosen and the review going on, as Android's
/// CardsModel has them. The card asked about is the review's own: no pull, no midnight and no other window puts another in
/// its place. A press names the card it is on, so one made as another came is none on that.
public final class CardsWindow: @unchecked Sendable {
    /// One review, over the cards of course, or all; id tells its recalls from another's (Recalls.recallID).
    public struct Round: Sendable, Hashable, Codable {
        public let id: String
        public let course: String?
        /// Of every card, those not due too.
        public let every: Bool
        /// The card asked about; nil once there is no other.
        public fileprivate(set) var card: String?
        /// Its front as last shown, to say which it was once it is gone.
        public fileprivate(set) var front: String
        public fileprivate(set) var isRevealed = false
        /// The cards answered, stored or not.
        fileprivate(set) var answered: [String] = []

        /// This review at the first card after the one asked about.
        fileprivate mutating func goOn(in deck: Deck) {
            let next = deck.next(course, every: every, after: card ?? "")
            card = next?.id
            front = next?.front ?? ""
            isRevealed = false
        }
    }

    /// A review pressed for: of the cards due of course, or of all; with every, of those not due too.
    public struct Wanted: Sendable, Hashable {
        public let course: String?
        public let every: Bool

        public init(course: String?, every: Bool) {
            self.course = course
            self.every = every
        }
    }

    /// What stands between a review pressed for and its first card.
    public enum Question: Sendable, Hashable {
        /// Whether to lose the place at the card front to it.
        case quits(front: String, Wanted)
        /// It has no card now.
        case hasNone
        /// The cards are read again: none begins meanwhile.
        case isReadAgain
    }

    /// What a review shows.
    public enum Face: Sendable, Hashable {
        /// The cards are read again: whether the card is gone, or was the last one, is not known.
        case isReadAgain
        case asks(StudyCard)
        /// The card of front is not here; isDeleted when the feed was read to its end without it.
        case isMissing(id: String, front: String, isDeleted: Bool)
        case ended
    }

    public struct State: Sendable, Hashable {
        /// The course chosen to list; nil for all.
        public fileprivate(set) var course: String?
        public fileprivate(set) var round: Round?
        /// Whether round shows, rather than being set aside.
        public fileprivate(set) var isOpen = false
        public fileprivate(set) var question: Question?
        /// The cards for today; nil until they are first read.
        public fileprivate(set) var deck: Deck?

        /// The review open here.
        public var open: Round? { isOpen ? round : nil }

        /// What round shows; nil until the cards are first read.
        public func face(of round: Round) -> Face? {
            guard let deck else { return nil }
            if deck.isReadAgain { return .isReadAgain }
            guard let id = round.card else { return .ended }
            return deck.card(id).map(Face.asks) ?? .isMissing(id: id, front: round.front, isDeleted: deck.isWhole)
        }

        /// How many cards of round the store has an answer of that counts.
        public func stored(of round: Round) -> Int {
            round.answered.count { deck?.card($0)?.counts(Recalls.recallID(round.id, $0)) == true }
        }

        /// How many cards round has left, the one asked about counted.
        public func left(of round: Round) -> Int {
            round.card.map { card in deck?.left(round.course, every: round.every, from: card) ?? 0 } ?? 0
        }

        /// How many cards that round went over are due still, or again.
        public func due(after round: Round) -> Int { deck?.left(round.course, every: false, from: "") ?? 0 }

        /// Why the Hub refused the answer this review gave the card it asks about, which takes another here.
        public func refusal(in round: Round) -> Rejection? {
            guard let card = round.card else { return nil }
            let id = Recalls.recallID(round.id, card)
            return deck?.card(card)?.refused.last { $0.id == id }?.refusal
        }

        /// The text to keep for this window made again; nil when there is nothing to keep.
        public var kept: String? {
            guard course != nil || round != nil else { return nil }
            return try? jsonText(Saved(course: course, round: round, isOpen: isOpen))
        }
    }

    private struct Saved: Codable {
        let course: String?
        let round: Round?
        let isOpen: Bool
    }

    /// Called after each change of state, on the thread that changed it.
    public var changed: (@Sendable () -> Void)?

    private let model: CardsModel
    private let now: @Sendable () -> Instant
    private let lock = NSRecursiveLock()
    private var current = State()

    init(model: CardsModel, now: @escaping @Sendable () -> Instant) {
        self.model = model
        self.now = now
        current.deck = model.state.deck(course: nil)
    }

    public var state: State {
        lock.lock()
        defer { lock.unlock() }
        return current
    }

    /// Lists the cards of course; of all with nil.
    public func choose(_ course: String?) {
        update { state in
            state.course = course
            state.deck = model.state.deck(course: course)
        }
    }

    /// Begins the review wanted, or says what stands in its way: what went on goes on until then.
    public func start(_ wanted: Wanted) {
        update { state in
            if let going = state.round, going.card != nil, state.deck?.isReadAgain == false, state.deck?.next(wanted.course, every: wanted.every) != nil {
                state.question = .quits(front: going.front, wanted)
            } else {
                begin(wanted, &state)
            }
        }
    }

    /// The user gives up the review going on for wanted.
    public func quit(for wanted: Wanted) {
        update { begin(wanted, &$0) }
    }

    /// The user keeps the review going on, or read why none begins; nothing when another question came by now.
    public func end(_ question: Question) {
        update { if $0.question == question { $0.question = nil } }
    }

    private func begin(_ wanted: Wanted, _ state: inout State) {
        state.question = nil
        guard let deck = state.deck else { return }
        if deck.isReadAgain { return state.question = .isReadAgain }
        guard let first = deck.next(wanted.course, every: wanted.every) else { return state.question = .hasNone }
        state.round = Round(id: newID(), course: wanted.course, every: wanted.every, card: first.id, front: first.front)
        state.isOpen = true
    }

    /// Goes on with the review set aside.
    public func resume() {
        update { $0.isOpen = $0.round != nil }
    }

    /// Sets the review open aside, or ends one that has come to its end.
    public func close() {
        update { state in
            state.isOpen = false
            if state.round?.card == nil { state.round = nil }
        }
    }

    public func reveal(_ cardID: String) {
        update { if $0.round?.card == cardID { $0.round?.isRevealed = true } }
    }

    /// Goes on to the next card and stores nothing: a card due stays due.
    public func skip(_ cardID: String) {
        update { state in
            guard state.round?.card == cardID, let deck = state.deck, !deck.isReadAgain else { return }
            state.round?.goOn(in: deck)
        }
    }

    /// Takes the answer to the card asked about, once it was turned, and goes on to the next at once. The device stores it,
    /// whether this window is there still or not.
    public func rate(_ cardID: String, _ rating: Rating) {
        var answer: Recalls.Answer?
        update { state in
            guard let round = state.round, round.card == cardID, round.isRevealed, let deck = state.deck, !deck.isReadAgain,
                  let card = deck.card(cardID)
            else { return }
            answer = Recalls.Answer(round: round.id, cardID: cardID, front: card.front, rating: rating, at: now())
            state.round?.answered.append(cardID)
            state.round?.goOn(in: deck)
        }
        // Out of this window's lock: the model tells every window.
        if let answer { model.take(answer) }
    }

    /// The system made this window again: it goes on from the text it kept.
    public func restore(_ text: String) {
        guard let saved = try? jsonValue(Saved.self, from: text) else { return }
        update { state in
            guard state.course == nil, state.round == nil else { return }
            state.course = saved.course
            state.round = saved.round
            state.isOpen = saved.isOpen && saved.round != nil
            state.deck = model.state.deck(course: saved.course)
            passAnswered(&state)
        }
    }

    /// The model's cards, day or answers changed.
    func take() {
        update { state in
            state.deck = model.state.deck(course: state.course)
            passAnswered(&state)
        }
    }

    /// The card asked about was answered in this review already: the process ended before this window was kept as it went on.
    private func passAnswered(_ state: inout State) {
        guard let deck = state.deck, !deck.isReadAgain, let round = state.round, let id = round.card, let card = deck.card(id),
              card.counts(Recalls.recallID(round.id, id))
        else { return }
        if !round.answered.contains(id) { state.round?.answered.append(id) }
        state.round?.goOn(in: deck)
    }

    private func update(_ change: (inout State) -> Void) {
        lock.lock()
        change(&current)
        let changed = changed
        lock.unlock()
        changed?()
    }
}
