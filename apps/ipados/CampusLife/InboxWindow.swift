import CampusLifeKit
import Combine
import Foundation
import Wire

/// What one window of the Inbox has of its own (#219 review 9): the accept editor it has open, and what is typed there for
/// the captures to classify. No window changes another's, and neither a pass nor another section takes what the user typed.
@MainActor
final class InboxWindow: ObservableObject {
    /// The editor as it is drawn now.
    struct Open {
        let editor: AcceptEditor
        /// The card as the Inbox shows it now, or as it was once it is gone from there.
        let card: Review.Card
        /// The card was decided elsewhere, so what the editor holds goes nowhere.
        let decided: Bool
    }

    /// The Item to make of a capture, as chosen and typed so far.
    struct Making: Equatable {
        /// nil until something is typed; one cleared to be typed again is empty.
        fileprivate(set) var typed: String?
        fileprivate(set) var kind = ItemKind.note

        var title: String { typed ?? "" }
    }

    /// The accept of the editor open waits on the store.
    @Published private(set) var accepting = false
    /// The Outbox did not take the accept: told in the editor, which stays with its changes.
    @Published private(set) var notSent = false
    /// By the capture's id.
    @Published private var makings: [String: Making] = [:]
    @Published private var editor: AcceptEditor?
    private let inbox: InboxScreen

    init(inbox: InboxScreen) {
        self.inbox = inbox
    }

    /// The editor open, until it is closed or its accept is taken. One in which nothing was changed goes once its card
    /// takes no decision.
    var open: Open? {
        guard let editor else { return nil }
        let card = inbox.shown?.card(editor.card.id)
        let decides = card.map { $0.form != nil && $0.decision.isOpen } ?? false
        guard decides || accepting || notSent || editor.wasChanged else { return nil }
        return Open(editor: editor, card: card ?? editor.card, decided: !decides && !accepting)
    }

    /// Whether the card edited waits on the store, as for this window or for another.
    var busy: Bool {
        accepting || editor.map { inbox.pressed.contains($0.card.id) } == true
    }

    /// Opens the accept editor on card.
    func edit(_ card: Review.Card) {
        editor = AcceptEditor(card: card, leave: { [weak self] in self?.close() })
        notSent = false
    }

    func close() {
        editor = nil
        notSent = false
    }

    /// The editor's sheet is gone from the screen: with its card, if the user did not close it.
    func dismissed() {
        if open == nil { close() }
    }

    /// The window shows another section: an editor in which nothing was changed does not open again as it comes back.
    func leave() {
        if editor?.wasChanged == false { close() }
    }

    /// Accepts the card with the editor's changes; the editor closes once the Outbox takes them.
    func accept() {
        guard let open, !open.decided, !busy else { return }
        notSent = false
        accepting = true
        inbox.accept(open.card.id, changes: open.editor.changes) { [weak self] queued in
            guard let self else { return }
            accepting = false
            guard editor === open.editor else { return }
            if queued { close() } else { notSent = true }
        }
    }

    func making(of capture: String) -> Making { makings[capture] ?? Making() }

    /// A text field hands back the title it has as the user only enters it: that types nothing.
    func type(_ title: String, for capture: String) {
        if making(of: capture).title != title { makings[capture, default: Making()].typed = title }
    }

    func choose(_ kind: ItemKind, for capture: String) {
        makings[capture, default: Making()].kind = kind
    }

    /// Makes the Item typed for capture; what was typed goes once it is made.
    func make(_ capture: String) {
        let making = making(of: capture)
        inbox.make(capture, title: making.title, kind: making.kind) { [weak self] made in
            if made { self?.makings[capture] = nil }
        }
    }

    /// Whether a title is typed for a capture that the Inbox shows, or is being typed again in the one focused.
    func isTitling(focused: String?) -> Bool {
        inbox.captures.contains { capture in
            guard let typed = makings[capture.id]?.typed else { return false }
            return !typed.isEmpty || capture.id == focused
        }
    }
}
