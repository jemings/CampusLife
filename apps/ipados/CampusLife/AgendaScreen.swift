import CampusLifeKit
import Foundation

/// "할 일" as every window shows it alike (#176 decision 1): the list, today, and a check that was not stored. What a
/// window has of its own is in the AgendaWindowScreen it makes here.
@MainActor
final class AgendaScreen: ObservableObject {
    @Published private(set) var state: AgendaModel.State
    private let model: AgendaModel

    init(model: AgendaModel) {
        self.model = model
        state = model.state
        model.changed = { [weak self] in
            Task { @MainActor in self?.take() }
        }
    }

    /// Reads the Items again, as after a pass.
    func reload() { model.reload() }

    /// Reads today again, as the app comes to the front or the clock is set.
    func lookAgain() { model.lookAgain() }

    func window() -> AgendaWindowScreen { AgendaWindowScreen(window: model.window()) }

    /// Takes the model's state as it is now, not the one a change came with: a later change may have come first.
    private func take() { state = model.state }
}

/// One window of "할 일": the Item it has open and the check it may take back, which no other window's change.
@MainActor
final class AgendaWindowScreen: ObservableObject {
    @Published private(set) var state: AgendaWindow.State
    private let window: AgendaWindow

    init(window: AgendaWindow) {
        self.window = window
        state = window.state
        window.changed = { [weak self] in
            Task { @MainActor in self?.take() }
        }
    }

    func open(_ itemID: String) {
        window.open(itemID)
        take()
    }

    func close() {
        window.close()
        take()
    }

    func leave() {
        window.leave()
        take()
    }

    func check(_ row: AgendaList.Row) {
        window.check(row)
        take()
    }

    func uncheck(_ row: AgendaList.Row) {
        window.uncheck(row)
        take()
    }

    func undoCheck() {
        window.undoCheck()
        take()
    }

    private func take() { state = window.state }
}

/// The way to an Item that waits for a window (#176 decision 3): the app's one, asked for by a tapped notification.
@MainActor
final class ItemRoutes: ObservableObject {
    @Published private(set) var route = ItemRoute()

    func ask(_ itemID: String) { route.ask(itemID) }

    /// The Item the window that calls opens now, if it is in front and none took it before.
    func take(inFront: Bool) -> String? { route.take(inFront: inFront) }
}
