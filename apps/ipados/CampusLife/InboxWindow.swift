import CampusLifeKit
import Combine
import Foundation
import Wire

/// One window of the Inbox: the accept editor it has open.
@MainActor
final class InboxWindow: ObservableObject {
    /// The editor as it is drawn now.
    struct Open {
        let editor: AcceptEditor
        /// The card as the Inbox shows it now.
        let card: Review.Card
        /// The card was decided elsewhere, so what the editor holds goes nowhere.
        let decided: Bool
    }

    private let inbox: InboxScreen
    private var editor: AcceptEditor?

    init(inbox: InboxScreen) {
        self.inbox = inbox
    }

    var open: Open? {
        guard let card = inbox.edited, let editor, editor.card.id == card.id else { return nil }
        return Open(editor: editor, card: card, decided: false)
    }

    /// The accept of the editor open waits on the store.
    var busy: Bool { inbox.busy }

    /// The Outbox did not take the accept of the editor open.
    var notSent: Bool { inbox.notSent == editor?.card.id }

    /// Opens the accept editor on card.
    func edit(_ card: Review.Card) {
        editor = AcceptEditor(card: card, leave: { [weak self] in self?.close() })
        inbox.edit(card)
    }

    /// The editor is closed.
    func close() { inbox.closeEditor() }

    /// The window shows another section.
    func leave() {}

    /// Accepts the card with the editor's changes.
    func accept() {
        if let editor { inbox.acceptEdited(editor.changes) }
    }
}
