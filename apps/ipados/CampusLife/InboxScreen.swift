import CampusLifeKit
import Combine
import Foundation
import Wire

/// "Inbox": the Suggestions to decide, the unclassified Captures, and what this device decided (#16 PR8 decision 12, as
/// Android's ui/InboxScreen). The screen hands decisions to Review; a press waits for the Inbox to show its decision
/// before the card takes another, so two presses queue one Mutation. The card being edited is read from the Inbox each
/// time, and the editor goes once that card takes no decision. Of an excerpt the screen keeps only the state of its
/// fetch: what was read stays in Excerpts alone, which drops it at a clear of the copies and past its last 256 asks.
@MainActor
final class InboxScreen: ObservableObject {
    enum Notice: Equatable {
        /// The Outbox took no decision: the card was decided meanwhile, or its Suggestion left the cache.
        case notTaken
        case failed(String)
        /// The Inbox could not be read.
        case unread(String)
    }

    @Published private(set) var shown: Review.Shown?
    /// The cards and captures pressed whose decision the Inbox does not show yet.
    @Published private(set) var pressed: Set<String> = []
    @Published var notice: Notice?
    /// The card the accept editor is open on, by id.
    @Published private(set) var editing: String?
    /// The edited card whose accept the store has not answered yet.
    @Published private(set) var accepting: String?
    /// The edited card whose accept the Outbox did not take: told in the editor, which stays with its changes.
    @Published private(set) var notSent: String?
    /// The refused cards whose "다시 결정" was pressed: they offer their decisions again.
    @Published private(set) var again: Set<String> = []
    /// Of each excerpt asked, the state of its fetch while nothing read of it is kept: coming, large, unavailable.
    @Published private var fetching: [Excerpts.Ask: Excerpt] = [:]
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

    /// The state of one window of its own.
    func window() -> InboxWindow { InboxWindow(inbox: self) }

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
            case .failure(let error): notice = .unread("\(error)")
            }
            then()
        })
    }

    /// Whether card takes a decision now: open or refused, and not pressed while the Inbox does not show it yet.
    func decides(_ card: Review.Card) -> Bool {
        card.decision.isOpen && !pressed.contains(card.id)
    }

    /// Whether card offers its decisions now: an open card does; a refused one only after "다시 결정", as on Android.
    func offersDecisions(_ card: Review.Card) -> Bool {
        guard decides(card) else { return false }
        if case .refused = card.decision { return again.contains(card.id) }
        return true
    }

    /// Whether card offers "다시 결정": refused, and not pressed yet.
    func offersAgain(_ card: Review.Card) -> Bool {
        guard case .refused = card.decision, !pressed.contains(card.id) else { return false }
        return !again.contains(card.id)
    }

    func decideAgain(_ card: Review.Card) {
        again.insert(card.id)
    }

    /// Whether card is accepted as it was proposed from the card itself: only when the proposal as it stands keeps the
    /// contract's rules. Otherwise the editor says why.
    func acceptsAsProposed(_ card: Review.Card) -> Bool {
        guard let form = card.form, case .ok? = try? form.edits([:]) else { return false }
        return true
    }

    /// Whether a piece of evidence opens in "Hub의 자료": a pdf_page only, as on Android.
    static func opens(_ locator: Locator) -> Bool {
        if case .pdfPage = locator { return true }
        return false
    }

    /// Accepts card as it was proposed.
    func accept(_ card: Review.Card) {
        let review = review
        let id = card.id
        press(id, tells: true, { try review.accept(id) }, { _ in })
    }

    func dismiss(_ card: Review.Card) {
        let review = review
        let id = card.id
        press(id, tells: true, { try review.dismiss(id) }, { _ in })
    }

    /// Opens the accept editor on card.
    func edit(_ card: Review.Card) {
        editing = card.id
        notSent = nil
    }

    /// The card the editor shows, as the Inbox shows it now: nil once it takes no decision, unless its own accept is on
    /// its way or was not taken (Android's InboxList).
    var edited: Review.Card? {
        guard let id = editing, let card = shown?.card(id), card.form != nil else { return nil }
        guard card.decision.isOpen || id == accepting || id == notSent else { return nil }
        return card
    }

    /// Whether the edited card waits on the store.
    var busy: Bool {
        guard let id = editing else { return false }
        return id == accepting || pressed.contains(id)
    }

    func closeEditor() {
        editing = nil
        notSent = nil
    }

    /// Accepts the edited card with the edits changes make: the editor closes once the Outbox takes it, and says so
    /// in itself, its changes kept, when the Outbox does not.
    func acceptEdited(_ changes: [Cell: CellValue]) {
        guard let card = edited, !busy else { return }
        let review = review
        let id = card.id
        notSent = nil
        accepting = id
        press(id, tells: false, { try review.accept(id, changes: changes) }, { [weak self] queued in
            guard let self else { return }
            accepting = nil
            if queued { closeEditor() } else { notSent = id }
        })
    }

    /// Makes an Item of kind titled title from capture.
    func make(_ capture: Wire.Capture, title: String, kind: ItemKind) {
        let review = review
        let id = capture.id
        press(id, tells: true, { try review.makeItem(captureID: id, title: title, kind: kind) != nil }, { _ in })
    }

    /// Runs decide for id unless id was pressed and not shown yet; tells says whether a decision not taken is told on
    /// the Inbox (the editor tells its own).
    private func press(
        _ id: String, tells: Bool, _ decide: @escaping @Sendable () throws -> Bool, _ done: @escaping @MainActor (Bool) -> Void
    ) {
        guard !pressed.contains(id) else { return }
        pressed.insert(id)
        work.perform(decide, then: { [weak self] result in
            guard let self else { return }
            switch result {
            case .success(true):
                again.remove(id)
                done(true)
                reload { [weak self] in self?.pressed.remove(id) }
            case .success(false):
                pressed.remove(id)
                if tells { notice = .notTaken }
                done(false)
                reload()
            case .failure(let error):
                pressed.remove(id)
                if tells { notice = .failed("\(error)") }
                done(false)
                reload()
            }
        })
    }

    /// What ask shows now: what Excerpts keeps of it, else the state of its fetch; nil when it is to be asked.
    func excerpt(of ask: Excerpts.Ask) -> Excerpt? {
        reader.kept(ask) ?? fetching[ask]
    }

    /// Evidence came into view: ask is asked when nothing shows of it or it did not come for a reason a retry mends.
    func appeared(_ ask: Excerpts.Ask) {
        if Self.asksAgain(excerpt(of: ask)) { excerpt(ask) }
    }

    static func asksAgain(_ excerpt: Excerpt?) -> Bool {
        switch excerpt {
        case nil: true
        case .unavailable(let reason)?: retries(reason)
        default: false
        }
    }

    /// The reasons "다시 시도" mends, as on Android; the others are mended elsewhere or not at all.
    static func retries(_ reason: MaterialFiles.Reason) -> Bool {
        switch reason {
        case .offline, .damaged, .cleared: true
        default: false
        }
    }

    /// Reads ask off the main thread; large is the user's yes. What is read is kept by Excerpts, not here.
    func excerpt(_ ask: Excerpts.Ask, large: Bool = false) {
        if !large, reader.kept(ask) != nil {
            fetching[ask] = nil
            return
        }
        fetching[ask] = .coming
        let reader = reader
        fetch.perform({ try reader.of(ask, large: large) }, then: { [weak self] result in
            switch result {
            // Kept by Excerpts, unless the copies were cleared while it was read: then it is as gone as they are.
            case .success(.shown), .success(.nothing): self?.fetching[ask] = reader.kept(ask) == nil ? .unavailable(.cleared) : nil
            case .success(let excerpt): self?.fetching[ask] = excerpt
            case .failure: self?.fetching[ask] = .unavailable(.offline)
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

    /// The input a cell is drawn as, by what the cell is, whatever it holds now (Android's CellInput).
    enum Input: Equatable {
        case text
        case longText
        case when
        case flag
        case progress
        case priority
    }

    static func input(_ cell: Cell) -> Input {
        switch cell {
        case .body: .longText
        case .startsAt, .dueAt, .endsAt: .when
        case .allDay: .flag
        case .progress: .progress
        case .priority: .priority
        case .title, .category, .placeText, .url, .dueText, .eligibilityText, .documentsText, .scopeText, .submission: .text
        }
    }

    /// The form's judgement of the changes; nil when a change is not one its cell takes, which the form refuses rather
    /// than judge, so that nothing goes out and closing asks.
    var judged: Edits? {
        try? form.edits(changes)
    }

    /// Whether the accept goes out as the changes stand.
    var sends: Bool {
        if case .ok? = judged { return true }
        return false
    }

    /// Whether the user changed what goes out: a proposal that breaks a rule as it came is no change of theirs.
    var isChanged: Bool {
        guard changes.contains(where: { differs($0, $1) }) else { return false }
        if case .ok(nil)? = judged { return false }
        return true
    }

    /// Whether value is other than what cell opened with. A text field writes back the text it shows as it is entered.
    private func differs(_ cell: Cell, _ value: CellValue) -> Bool {
        let opened = try? form.proposed(cell)
        return value != opened && !(value == .text("") && opened == .empty)
    }

    /// Gives a date cell date, at the time it shows, or at midnight when it shows none ("날짜 고르기").
    func pick(_ cell: Cell, on date: CalendarDate) {
        if case .when(_, let time) = value(cell) {
            changes[cell] = .when(date, time)
        } else {
            changes[cell] = .when(date, .midnight)
        }
    }

    /// Whether a choice cell offers "고르지 않음": only while the proposal gives it no value, where picking it takes the
    /// choice back to none. Where the proposal gives one, picking it would only snap back to the proposal, so the cell
    /// offers its choices alone, as Android's Choices does.
    func offersNone(_ cell: Cell) -> Bool {
        ((try? form.proposed(cell)) ?? .empty) == .empty
    }

    /// Takes back the change of cell ("되돌리기").
    func undo(_ cell: Cell) {
        changes[cell] = nil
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
