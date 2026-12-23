import CampusLifeKit
import Combine
import Foundation
import Wire

/// One window of the Inbox: the accept editor it has open and what is typed there for the captures to classify, which no
/// other window's change.
@MainActor
final class InboxWindowScreen: ObservableObject {
    private let window: InboxWindow

    init(window: InboxWindow) {
        self.window = window
        window.changed = { [weak self] in self?.objectWillChange.send() }
    }

    var open: InboxWindow.Open? { window.open }

    /// Whether the card edited waits on the store, as for this window or for another.
    var busy: Bool { window.busy }

    func edit(_ card: Review.Card) { window.edit(card) }

    func change(_ cell: Cell, _ value: CellValue) { window.change(cell, value) }

    func pick(_ cell: Cell, on date: CalendarDate) { window.pick(cell, on: date) }

    func undo(_ cell: Cell) { window.undo(cell) }

    func requestClose() { window.requestClose() }

    func discard() { window.discard() }

    func keepEditing() { window.keepEditing() }

    func close() { window.close() }

    /// The editor's sheet is gone from the screen.
    func dismissed() { window.dismissed() }

    /// The window shows another section.
    func leave() { window.leave() }

    /// The window is not in front of the user any more.
    func wentBehind() { window.wentBehind() }

    func accept() { window.accept() }

    func reopen(_ lost: LostAccept) { window.reopen(lost) }

    func drop(_ lost: LostAccept) { window.drop(lost) }

    func making(of capture: String) -> InboxWindow.Making { window.making(of: capture) }

    func type(_ title: String, for capture: String) { window.type(title, for: capture) }

    func choose(_ kind: ItemKind, for capture: String) { window.choose(kind, for: capture) }

    func make(_ capture: String) { window.make(capture) }

    /// The titles typed here for captures that the Inbox does not show any more.
    var strays: [InboxWindow.Stray] { window.strays }

    func dropTitle(of capture: String) { window.dropTitle(of: capture) }

    func isTitling(focused: String?) -> Bool { window.isTitling(focused: focused) }
}
