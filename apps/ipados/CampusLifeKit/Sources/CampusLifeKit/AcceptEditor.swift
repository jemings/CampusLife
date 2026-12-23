import Foundation
import Wire

/// The accept form open in the editor of one window, and what the user changed in it. Closing it with an unsaved change
/// asks first (#16 PR8a review, decision 6).
public struct AcceptEditor: Sendable, Identifiable {
    /// Of one opened; the same card opened again is another.
    public let id = newID()
    public let card: Review.Card
    public let form: AcceptForm
    public private(set) var changes: [Cell: CellValue] = [:] {
        didSet { if isChanged { wasChanged = true } }
    }
    /// The user changed something here, whether it is as it was again or not.
    public private(set) var wasChanged = false
    /// Whether the changes go is being asked.
    public internal(set) var asking = false
    /// How far its accept is. While it is being stored the form takes no change.
    public internal(set) var saving = AgendaWindow.Saving.notYet
    /// How often it was not taken here: each is one to tell, though the form was never drawn as storing in between.
    public internal(set) var misses = 0

    /// It opened a lost accept again.
    private var wasLost = false
    /// It holds an accept that was not taken, here or before it was opened again, and is not being stored now.
    var hasFailed: Bool { saving == .failed || wasLost && saving == .notYet }

    /// nil for a card that is only dismissed.
    init?(card: Review.Card) {
        guard let form = card.form else { return nil }
        self.card = card
        self.form = form
    }

    /// lost as it was changed, over card, which is its card as the Inbox shows it now, if it does.
    init?(_ lost: LostAccept, over card: Review.Card?) {
        // A card that lost a cell which was changed would leave the change out of sight.
        let now = card.flatMap { card in
            card.form.map { form in lost.changes.keys.allSatisfy(form.cells.contains) } == true ? card : nil
        }
        self.init(card: now ?? lost.card)
        changes = lost.changes
        wasChanged = true
        wasLost = true
    }

    public var allDay: Bool {
        if case .flag(let on)? = changes[.allDay] { return on }
        return form.allDay
    }

    /// What cell shows: the user's value, else what goes out of it unchanged.
    public func value(_ cell: Cell) -> CellValue {
        if let changed = changes[cell], changed != .empty { return changed }
        return (try? form.held(cell, allDay: allDay)) ?? .empty
    }

    /// The input a cell is drawn as, by what the cell is, whatever it holds now (Android's CellInput).
    public enum Input: Sendable, Equatable {
        case text
        case longText
        case when
        case flag
        case progress
        case priority
    }

    public static func input(_ cell: Cell) -> Input {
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
    public var judged: Edits? {
        try? form.edits(changes)
    }

    /// Whether the accept goes out as the changes stand.
    public var sends: Bool {
        if case .ok? = judged { return true }
        return false
    }

    /// Whether the user changed what goes out: a proposal that breaks a rule as it came is no change of theirs. A text
    /// cleared is one, though the proposal's goes out until another is typed.
    public var isChanged: Bool {
        let changed = changes.filter { differs($0, $1) }
        if changed.values.contains(.text("")) { return true }
        if case .ok(nil)? = judged { return false }
        return !changed.isEmpty
    }

    /// Whether value is other than what cell opened with. A text field writes back the text it shows as it is entered.
    private func differs(_ cell: Cell, _ value: CellValue) -> Bool {
        let opened = try? form.proposed(cell)
        return value != opened && !(value == .text("") && opened == .empty)
    }

    /// Whether a choice cell offers "고르지 않음": only while the proposal gives it no value, where picking it takes the
    /// choice back to none. Where the proposal gives one, picking it would only snap back to the proposal, so the cell
    /// offers its choices alone, as Android's Choices does.
    public func offersNone(_ cell: Cell) -> Bool {
        ((try? form.proposed(cell)) ?? .empty) == .empty
    }

    mutating func change(_ cell: Cell, _ value: CellValue) {
        if saving != .storing { changes[cell] = value }
    }

    mutating func pick(_ cell: Cell, on date: CalendarDate) {
        if case .when(_, let time) = value(cell) {
            change(cell, .when(date, time))
        } else {
            change(cell, .when(date, .midnight))
        }
    }

    mutating func undo(_ cell: Cell) {
        if saving != .storing { changes[cell] = nil }
    }
}
