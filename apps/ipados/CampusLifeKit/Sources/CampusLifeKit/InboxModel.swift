import Foundation
import Wire

/// What every window of the Inbox shows alike: the Inbox as Review shows it, the decisions on their way, and the changed
/// accepts that were not taken once their editor had closed. The device has one; what a window has of its own is in its
/// InboxWindow. It hands decisions to Review; a press waits for the Inbox to show its decision before the card takes
/// another, so two presses queue one Mutation.
@MainActor
public final class InboxModel {
    public enum Notice: Sendable, Equatable {
        /// The Outbox took no decision: the card was decided meanwhile, or its Suggestion left the cache.
        case notTaken
        /// Nothing was made of the Capture: it was classified meanwhile, or left the cache.
        case notMade
        case failed(String)
        /// The Inbox could not be read.
        case unread(String)
    }

    public struct State: Sendable {
        public fileprivate(set) var shown: Review.Shown?
        /// The cards and captures pressed whose decision the Inbox does not show yet.
        public fileprivate(set) var pressed: Set<String> = []
        public fileprivate(set) var notice: Notice?
        /// The refused cards whose "다시 결정" was pressed: they offer their decisions again.
        public fileprivate(set) var again: Set<String> = []
        /// The changed accepts not taken once their editor had closed, in that order: until one is opened again or thrown
        /// away. They go with the app.
        public fileprivate(set) var lost: [LostAccept] = []

        public var cards: [Review.Card] { shown?.cards ?? [] }
        public var captures: [Wire.Capture] { shown?.captures ?? [] }
        public var decided: [Review.Card] { shown?.decided ?? [] }

        /// What waits on the user: the cards that take a decision and the captures, not those on their way.
        public var waiting: Int {
            cards.filter(decides).count + captures.filter { !pressed.contains($0.id) }.count
        }

        /// Whether card takes a decision now: open or refused, and not pressed while the Inbox does not show it yet.
        public func decides(_ card: Review.Card) -> Bool {
            card.decision.isOpen && !pressed.contains(card.id)
        }

        /// Whether card offers its decisions now: an open card does; a refused one only after "다시 결정", as on Android.
        public func offersDecisions(_ card: Review.Card) -> Bool {
            guard decides(card) else { return false }
            if case .refused = card.decision { return again.contains(card.id) }
            return true
        }

        /// Whether card offers "다시 결정": refused, and not pressed yet.
        public func offersAgain(_ card: Review.Card) -> Bool {
            guard case .refused = card.decision, !pressed.contains(card.id) else { return false }
            return !again.contains(card.id)
        }

        /// Whether the Suggestion id takes an accept as the Inbox shows it.
        public func takesAccept(_ id: String) -> Bool {
            shown?.card(id).map { $0.form != nil && $0.decision.isOpen } ?? false
        }
    }

    /// How a press ended.
    enum Ended: Sendable {
        case taken
        case notTaken
        case failed(String)
    }

    public private(set) var state = State() {
        didSet { changed?() }
    }
    /// Called after each change of state.
    public var changed: (@MainActor () -> Void)?

    private let review: Review
    private let work: StoreWork
    /// How many times this process moved to another Hub.
    private var moves = 0

    public init(review: Review, work: StoreWork) {
        self.review = review
        self.work = work
    }

    /// The state of one window of its own.
    public func window() -> InboxWindow { InboxWindow(model: self) }

    /// Reads the Inbox again; then runs once it shows. A read begun before a move shows nothing and is made again: it may end
    /// after one of the new Hub.
    public func reload(then: @escaping @MainActor () -> Void = {}) {
        let (review, moves) = (review, moves)
        work.perform({ try review.shown() }, then: { [weak self] result in
            guard let self else { return }
            guard self.moves == moves else { return reload(then: then) }
            switch result {
            case .success(let shown): state.shown = shown
            // A decision that was not taken is not hidden by the read after it.
            case .failure(let error): if state.notice == nil { state.notice = .unread("\(error)") }
            }
            then()
        })
    }

    /// No card of the Hub before is shown any more, as its evidence opens documents.
    /// The captures open none and may be of this device, so they stay until the Inbox is read again.
    public func hubMoved() {
        moves += 1
        state.shown = state.shown?.withoutCards()
    }

    public func noticeSeen() { state.notice = nil }

    public func decideAgain(_ card: Review.Card) {
        state.again.insert(card.id)
    }

    /// Accepts card as it was proposed.
    public func accept(_ card: Review.Card) {
        let review = review
        let id = card.id
        decide(id) { try review.accept(id) }
    }

    public func dismiss(_ card: Review.Card) {
        let review = review
        let id = card.id
        decide(id) { try review.dismiss(id) }
    }

    private func decide(_ id: String, _ decide: @escaping @Sendable () throws -> Bool) {
        press(id, decide) { [weak self] ended in self?.tell(ended) }
    }

    /// Accepts the card of editor with its changes. ended is told how that went; one not taken that ended says is open
    /// nowhere any more is lost, or only told of when nothing was changed in it.
    func accept(_ editor: AcceptEditor, ended: @escaping @MainActor (Ended) -> Bool) {
        let review = review
        let id = editor.card.id
        let changes = editor.changes
        press(id, { try review.accept(id, changes: changes) }, { [weak self] how in
            guard !ended(how) else { return }
            if case .taken = how { return }
            if editor.isChanged {
                self?.lose(editor)
            } else {
                self?.tell(how)
            }
        })
    }

    /// Keeps the changed accept of editor, which was not taken and is open nowhere any more.
    func lose(_ editor: AcceptEditor) {
        state.lost.append(LostAccept(card: editor.card, changes: editor.changes))
    }

    /// Takes lost from the lost ones, opened again or thrown away: it is over. False when it is none of them, as after
    /// another window did.
    func drop(_ lost: LostAccept) -> Bool {
        guard let index = state.lost.firstIndex(where: { $0.id == lost.id }) else { return false }
        state.lost.remove(at: index)
        return true
    }

    /// Makes an Item of kind titled title from the capture id; then is told whether it was made.
    func make(_ id: String, title: String, kind: ItemKind, then: @escaping @MainActor (Bool) -> Void) {
        let review = review
        press(id, { try review.makeItem(captureID: id, title: title, kind: kind) != nil }, { [weak self] ended in
            if case .notTaken = ended { self?.state.notice = .notMade } else { self?.tell(ended) }
            if case .taken = ended { then(true) } else { then(false) }
        })
    }

    private func tell(_ ended: Ended) {
        switch ended {
        case .taken: break
        case .notTaken: state.notice = .notTaken
        case .failed(let error): state.notice = .failed(error)
        }
    }

    /// Runs decide for id unless id was pressed and not shown yet.
    private func press(_ id: String, _ decide: @escaping @Sendable () throws -> Bool, _ done: @escaping @MainActor (Ended) -> Void) {
        guard !state.pressed.contains(id) else { return }
        state.pressed.insert(id)
        work.perform(decide, then: { [weak self] result in
            guard let self else { return }
            switch result {
            case .success(true):
                state.again.remove(id)
                done(.taken)
                reload { [weak self] in self?.state.pressed.remove(id) }
            case .success(false):
                state.pressed.remove(id)
                done(.notTaken)
                reload()
            case .failure(let error):
                state.pressed.remove(id)
                done(.failed("\(error)"))
                reload()
            }
        })
    }
}

/// A changed accept that was not taken once its editor had closed.
public struct LostAccept: Sendable, Identifiable {
    public let id = newID()
    /// The card as it was edited.
    public let card: Review.Card
    let changes: [Cell: CellValue]
}

extension Review.Card {
    /// Whether it is accepted as it was proposed from the card itself: only when the proposal as it stands keeps the
    /// contract's rules. Otherwise the editor says why.
    public var acceptsAsProposed: Bool {
        guard let form, case .ok? = try? form.edits([:]) else { return false }
        return true
    }
}
