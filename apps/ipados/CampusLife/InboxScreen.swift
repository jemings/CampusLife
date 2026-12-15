import CampusLifeKit
import Combine
import Foundation
import Wire

/// Work that needs no hold on the store, such as fetching an excerpt's body.
struct Ungated: StoreGate {
    func betweenPasses<T>(_ body: () throws -> T) throws -> T {
        try body()
    }
}

/// "Inbox": the Suggestions to decide, the unclassified Captures, and what this device decided (#16 PR8 decision 12, as
/// Android's ui/InboxScreen). The screen hands decisions to Review; a press waits for the Inbox to show its decision
/// before the card takes another, so two presses queue one Mutation.
@MainActor
final class InboxScreen: ObservableObject {
    enum Notice: Equatable {
        /// The Outbox took no decision: the card was decided meanwhile, or its Suggestion left the cache.
        case notTaken
        case failed(String)
    }

    @Published private(set) var shown: Review.Shown?
    /// The cards and captures pressed whose decision the Inbox does not show yet.
    @Published private(set) var pressed: Set<String> = []
    @Published var notice: Notice?
    @Published private(set) var excerpts: [Excerpts.Ask: Excerpt] = [:]
    private let review: Review
    private let reader: Excerpts
    private let work: StoreWork
    private let fetch: StoreWork

    init(review: Review, excerpts: Excerpts, work: StoreWork, fetch: StoreWork) {
        self.review = review
        reader = excerpts
        self.work = work
        self.fetch = fetch
    }

    var cards: [Review.Card] { shown?.cards ?? [] }
    var captures: [Wire.Capture] { shown?.captures ?? [] }
    var decided: [Review.Card] { shown?.decided ?? [] }

    /// What waits on the user: the cards that take a decision and the captures, not those on their way.
    var waiting: Int {
        cards.filter { $0.decision.isOpen && !pressed.contains($0.id) }.count
            + captures.filter { !pressed.contains($0.id) }.count
    }

    /// Reads the Inbox again; then runs once it shows.
    func reload(then: @escaping @MainActor () -> Void = {}) {
        let review = review
        work.perform({ try review.shown() }, then: { [weak self] result in
            guard let self else { return }
            switch result {
            case .success(let shown): self.shown = shown
            case .failure(let error): notice = .failed("\(error)")
            }
            then()
        })
    }

    /// Whether card takes a decision now: open or refused, and not pressed while the Inbox does not show it yet.
    func decides(_ card: Review.Card) -> Bool {
        card.decision.isOpen && !pressed.contains(card.id)
    }

    /// Whether card is accepted as it was proposed from the card itself: only when the proposal as it stands keeps the
    /// contract's rules. Otherwise the editor says why.
    func acceptsAsProposed(_ card: Review.Card) -> Bool {
        guard let form = card.form, case .ok? = try? form.edits([:]) else { return false }
        return true
    }

    /// Whether a piece of evidence opens in "Hub의 자료": a pdf_page only, as on Android.
    static func opens(_ locator: Locator) -> Bool {
        switch locator {
        case .pdfPage, .docPath: return true
        default: return false
        }
    }

    /// Accepts card with the edits changes make; done hears whether it was queued.
    func accept(_ card: Review.Card, changes: [Cell: CellValue] = [:], done: @escaping @MainActor (Bool) -> Void = { _ in }) {
        let review = review
        let id = card.id
        press(id, { try review.accept(id, changes: changes) }, done)
    }

    func dismiss(_ card: Review.Card) {
        let review = review
        let id = card.id
        press(id, { try review.dismiss(id) }, { _ in })
    }

    /// Makes an Item of kind titled title from capture.
    func make(_ capture: Wire.Capture, title: String, kind: ItemKind) {
        let review = review
        let id = capture.id
        press(id, { try review.makeItem(captureID: id, title: title, kind: kind) != nil }, { _ in })
    }

    private func press(_ id: String, _ decide: @escaping @Sendable () throws -> Bool, _ done: @escaping @MainActor (Bool) -> Void) {
        guard !pressed.contains(id) else { return }
        pressed.insert(id)
        work.perform(decide, then: { [weak self] result in
            guard let self else { return }
            switch result {
            case .success(true):
                done(true)
                reload { [weak self] in self?.pressed.remove(id) }
            case .success(false):
                pressed.remove(id)
                notice = .notTaken
                done(false)
                reload()
            case .failure(let error):
                pressed.remove(id)
                notice = .failed("\(error)")
                done(false)
                reload()
            }
        })
    }

    /// The excerpt of ask: what was read of it, else read now off the main thread; large is the user's yes.
    func excerpt(_ ask: Excerpts.Ask, large: Bool = false) {
        if !large, let kept = reader.kept(ask) {
            excerpts[ask] = kept
            return
        }
        excerpts[ask] = .coming
        let reader = reader
        fetch.perform({ try reader.of(ask, large: large) }, then: { [weak self] result in
            switch result {
            case .success(let excerpt): self?.excerpts[ask] = excerpt
            case .failure: self?.excerpts[ask] = .unavailable(.offline)
            }
        })
    }
}

/// The accept form open in the editor, and the ways out of it: closing with an unsaved change asks first (#16 PR8a
/// review, decision 6).
@MainActor
final class AcceptEditor: ObservableObject {
    let card: Review.Card
    let form: AcceptForm
    @Published var changes: [Cell: CellValue] = [:]
    @Published private(set) var asking = false
    private let leave: () -> Void

    init?(card: Review.Card, leave: @escaping () -> Void) {
        guard let form = card.form else { return nil }
        self.card = card
        self.form = form
        self.leave = leave
    }

    var allDay: Bool {
        if case .flag(let on)? = changes[.allDay] { return on }
        return form.allDay
    }

    /// What cell shows: the user's value, else what goes out of it unchanged.
    func value(_ cell: Cell) -> CellValue {
        if let changed = changes[cell], changed != .empty { return changed }
        return (try? form.held(cell, allDay: allDay)) ?? .empty
    }

    var judged: Edits {
        (try? form.edits(changes)) ?? .ok(nil)
    }

    /// Whether what goes out differs from the proposal.
    var isChanged: Bool {
        if case .ok(nil) = judged { return false }
        return true
    }

    /// Leaves at once when nothing changed; otherwise asks first.
    func requestClose() {
        if isChanged { asking = true } else { leave() }
    }

    /// The answer "버리기": the changes go and the editor closes.
    func discard() {
        asking = false
        leave()
    }

    /// The answer "취소": the editor stays as it is.
    func keepEditing() {
        asking = false
    }
}
