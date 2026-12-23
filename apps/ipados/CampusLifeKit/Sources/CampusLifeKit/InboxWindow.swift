import Foundation
import Wire

/// What one window of the Inbox has of its own (#219 review 9): the accept editor it has open, and what is typed there for
/// the captures to classify. No window changes another's, and neither a pass nor another section takes what the user typed.
@MainActor
public final class InboxWindow {
    /// The editor as it is drawn now.
    public struct Open: Sendable {
        public let editor: AcceptEditor
        /// The card as the Inbox shows it now, or as it was once it is gone from there.
        public let card: Review.Card
        /// The card was decided elsewhere, so what the editor holds goes nowhere.
        public let decided: Bool
    }

    /// The Item to make of a capture, as chosen and typed so far.
    public struct Making: Sendable, Equatable {
        /// nil until something is typed; one cleared to be typed again is empty.
        public fileprivate(set) var typed: String?
        public fileprivate(set) var kind = ItemKind.note

        public init() {}

        public var title: String { typed ?? "" }
    }

    /// Called after each change of what the window has of its own.
    public var changed: (@MainActor () -> Void)?
    /// By the capture's id.
    private var makings: [String: Making] = [:] {
        didSet { changed?() }
    }
    private var editor: AcceptEditor? {
        didSet { changed?() }
    }
    private let model: InboxModel

    init(model: InboxModel) {
        self.model = model
    }

    // MARK: the accept editor

    /// The editor open, until it is closed or its accept is taken. One in which nothing was changed goes once its card
    /// takes no decision.
    public var open: Open? {
        guard let editor else { return nil }
        let decides = model.state.takesAccept(editor.card.id)
        guard decides || editor.saving != .notYet || editor.wasChanged else { return nil }
        return Open(
            editor: editor, card: model.state.shown?.card(editor.card.id) ?? editor.card,
            decided: !decides && editor.saving != .storing
        )
    }

    /// Whether the card edited waits on the store, as for this window or for another.
    public var busy: Bool {
        editor.map { $0.saving == .storing || model.state.pressed.contains($0.card.id) } == true
    }

    /// Opens the accept editor on card.
    public func edit(_ card: Review.Card) {
        editor = AcceptEditor(card: card)
    }

    public func change(_ cell: Cell, _ value: CellValue) { update { $0.change(cell, value) } }

    /// Gives a date cell date, at the time it shows, or at midnight when it shows none ("날짜 고르기").
    public func pick(_ cell: Cell, on date: CalendarDate) { update { $0.pick(cell, on: date) } }

    /// Takes back the change of cell ("되돌리기").
    public func undo(_ cell: Cell) { update { $0.undo(cell) } }

    /// Leaves at once when nothing changed; otherwise asks first.
    public func requestClose() {
        if editor?.isChanged == true { update { $0.asking = true } } else { close() }
    }

    /// The answer "버리기": the changes go and the editor closes.
    public func discard() { close() }

    /// The answer "취소": the editor stays as it is.
    public func keepEditing() { update { $0.asking = false } }

    public func close() { editor = nil }

    /// The editor's sheet is gone from the screen: with its card, if the user did not close it.
    public func dismissed() {
        if open == nil { close() }
    }

    /// The window shows another section: an editor in which nothing was changed does not open again as it comes back.
    public func leave() {
        if editor?.wasChanged == false { close() }
    }

    /// Accepts the card with the editor's changes; the editor closes once the Outbox takes them.
    public func accept() {
        guard let open, !open.decided, !busy else { return }
        var asked = open.editor
        asked.saving = .storing
        editor = asked
        model.accept(asked) { [weak self] ended in self?.ended(asked, ended) }
    }

    /// Closes the editor of asked once its accept is taken, or says that it was not.
    private func ended(_ asked: AcceptEditor, _ ended: InboxModel.Ended) {
        guard editor?.id == asked.id else { return }
        if case .taken = ended { close() } else { update { $0.saving = .failed } }
    }

    private func update(_ change: (inout AcceptEditor) -> Void) {
        guard var changed = editor else { return }
        change(&changed)
        editor = changed
    }

    // MARK: the captures to classify

    public func making(of capture: String) -> Making { makings[capture] ?? Making() }

    /// A text field hands back the title it has as the user only enters it: that types nothing.
    public func type(_ title: String, for capture: String) {
        if making(of: capture).title != title { makings[capture, default: Making()].typed = title }
    }

    public func choose(_ kind: ItemKind, for capture: String) {
        makings[capture, default: Making()].kind = kind
    }

    /// Makes the Item typed for capture; what was typed goes once it is made.
    public func make(_ capture: String) {
        let making = making(of: capture)
        model.make(capture, title: making.title, kind: making.kind) { [weak self] made in
            if made { self?.makings[capture] = nil }
        }
    }

    /// Whether a title is typed for a capture that the Inbox shows, or is being typed again in the one focused.
    public func isTitling(focused: String?) -> Bool {
        model.state.captures.contains { capture in
            guard let typed = makings[capture.id]?.typed else { return false }
            return !typed.isEmpty || capture.id == focused
        }
    }
}
