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

    /// Leaves at once when nothing changed; otherwise asks first. What is being stored is asked for already: it goes on, and
    /// is lost to be opened again if it is not taken.
    public func requestClose() {
        if editor?.isChanged == true, editor?.saving != .storing { update { $0.asking = true } } else { close() }
    }

    /// The answer "버리기": the changes go and the editor closes. None goes out after it, so one being stored is not
    /// thrown away.
    public func discard() {
        if editor?.saving != .storing { editor = nil }
    }

    /// The answer "취소": the editor stays as it is.
    public func keepEditing() { update { $0.asking = false } }

    /// Closes the editor without asking, as the swipe that ends does. One begun while the accept was being stored may end
    /// after it failed: what was changed is lost then, to be opened again.
    public func close() {
        if let editor, editor.saving == .failed, editor.isChanged { model.lose(editor) }
        editor = nil
    }

    /// The window is not in front of the user any more, and may be closed there: a failed accept is not left to it alone.
    /// One being stored goes on without the editor, and one that failed is lost, to be opened again in any window.
    public func wentBehind() {
        guard let editor else { return }
        if editor.saving == .storing || editor.saving == .failed && editor.isChanged { close() }
    }

    /// The editor's sheet is gone from the screen: with its card, if the user did not close it.
    public func dismissed() {
        if open == nil { close() }
    }

    /// The window shows another section: an editor in which nothing was changed does not open again as it comes back, and
    /// an accept is no more left to the window than when it goes behind.
    public func leave() {
        if editor?.wasChanged == false { close() } else { wentBehind() }
    }

    /// Accepts the card with the editor's changes; the editor closes once the Outbox takes them.
    public func accept() {
        guard let open, !open.decided, !busy else { return }
        var asked = open.editor
        asked.saving = .storing
        asked.asking = false
        editor = asked
        model.accept(asked) { [weak self] ended in self?.ended(asked, ended) ?? false }
    }

    /// Closes the editor of asked once its accept is taken, or says that it was not; false when it is not open here.
    private func ended(_ asked: AcceptEditor, _ ended: InboxModel.Ended) -> Bool {
        guard editor?.id == asked.id else { return false }
        if case .taken = ended {
            close()
        } else {
            update {
                $0.saving = .failed
                $0.misses += 1
            }
        }
        return true
    }

    /// Opens an accept that was not taken once its editor had closed, here or in another window, as it was changed.
    public func reopen(_ lost: LostAccept) {
        guard open == nil, model.drop(lost) else { return }
        editor = AcceptEditor(lost, over: model.state.shown?.card(lost.card.id))
    }

    /// Throws away one that is lost.
    public func drop(_ lost: LostAccept) {
        _ = model.drop(lost)
    }

    private func update(_ change: (inout AcceptEditor) -> Void) {
        guard var changed = editor else { return }
        change(&changed)
        editor = changed
    }

    // MARK: the captures to classify

    public func making(of capture: String) -> Making { makings[capture] ?? Making() }

    /// A text field hands back the title it has as the user only enters it: that types nothing. Nor does anything while the
    /// Item is being made, as it goes with what is typed.
    public func type(_ title: String, for capture: String) {
        if !model.state.pressed.contains(capture), making(of: capture).title != title { makings[capture, default: Making()].typed = title }
    }

    public func choose(_ kind: ItemKind, for capture: String) {
        if !model.state.pressed.contains(capture) { makings[capture, default: Making()].kind = kind }
    }

    /// Makes the Item typed for capture; what was typed goes once it is made.
    public func make(_ capture: String) {
        let making = making(of: capture)
        model.make(capture, title: making.title, kind: making.kind) { [weak self] made in
            if made { self?.makings[capture] = nil }
        }
    }

    /// A title typed for a capture that the Inbox does not show any more.
    public struct Stray: Sendable, Hashable, Identifiable {
        /// The capture's.
        public let id: String
        public let title: String
    }

    /// They stay until the user throws them away, and are back in their captures' rows if the Inbox shows those again.
    public var strays: [Stray] {
        let there = Set(model.state.captures.map(\.id)).union(model.state.pressed)
        return makings.filter { !there.contains($0.key) && !$0.value.title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
            .map { Stray(id: $0.key, title: $0.value.title) }
            .sorted { $0.id < $1.id }
    }

    /// Throws away the title typed for a capture that the Inbox does not show any more.
    public func dropTitle(of capture: String) {
        if strays.contains(where: { $0.id == capture }) { makings[capture] = nil }
    }

    /// Whether a title is typed for a capture that the Inbox shows, or is being typed again in the one focused.
    public func isTitling(focused: String?) -> Bool {
        model.state.captures.contains { capture in
            guard let typed = makings[capture.id]?.typed else { return false }
            return !typed.isEmpty || capture.id == focused
        }
    }
}
