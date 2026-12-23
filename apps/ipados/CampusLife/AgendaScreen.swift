import CampusLifeKit
import Foundation
import Wire

/// "할 일" as every window shows it alike (#176 decision 1): the list, today, and what was not stored. What a window has of
/// its own is in the AgendaWindowScreen it makes here.
@MainActor
final class AgendaScreen: ObservableObject {
    @Published private(set) var state: AgendaModel.State
    private let model: AgendaModel
    private let time: any BackgroundTime
    /// The time asked for while a write waits to be stored, so leaving the app does not stop it at once.
    private var held: AskedTime?

    init(model: AgendaModel, time: any BackgroundTime = SystemBackgroundTime(name: "campuslife.check")) {
        self.model = model
        self.time = time
        state = model.state
        // A press is made on the main thread, and is taken in with it: a window's line is read off both states, and one drawn
        // between them would lack the check just made, or say an older failure in its place.
        model.changed = { [weak self] in
            if Thread.isMainThread {
                MainActor.assumeIsolated { self?.take() }
            } else {
                Task { @MainActor in self?.take() }
            }
        }
    }

    /// Reads the Items again, as after a pass.
    func reload() { model.reload() }

    /// Reads today again, as the app comes to the front or the clock is set. A write that still waits asks for time anew,
    /// as the system may have taken back what it gave.
    func lookAgain() {
        held?.end()
        held = nil
        model.lookAgain()
    }

    func window() -> AgendaWindowScreen { AgendaWindowScreen(window: model.window()) }

    /// Takes the model's state as it is now, not the one a change came with: a later change may have come first.
    private func take() {
        state = model.state
        if !state.isStoring {
            held?.end()
            held = nil
        } else if held == nil {
            held = AskedTime(time)
        }
    }
}

/// One window of "할 일": the Item it has open, what is being edited there, the form of a new Item and the check it may take
/// back, which no other window's change.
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

    /// "할 일" comes on screen in this window.
    func enter() {
        window.enter()
        take()
    }

    func leave() {
        window.leave()
        take()
    }

    /// The list drew line under it. Told while a frame is drawn, as screenReader(isOn:): what it changes comes in a later turn,
    /// as a newer state taken in here would change the line again in that frame, which SwiftUI may leave out.
    func showed(_ line: AgendaWindow.Line?) { window.showed(line) }

    /// It drew that the form kept cannot be read, likewise.
    func showedUnreadable() { window.showedUnreadable() }

    /// The system made this window again: it opens the Item it had open, unless one is open by now.
    func restore(_ itemID: String?) {
        guard state.openItem == nil, let itemID else { return }
        open(itemID)
    }

    func screenReader(isOn: Bool) { window.screenReader(isOn: isOn) }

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

    func setProgress(_ progress: ItemProgress?, of item: AgendaModel.ItemDrawn) {
        window.setProgress(progress, of: item)
        take()
    }

    func startDue(of item: AgendaModel.ItemDrawn) {
        window.startDue(of: item)
        take()
    }

    func pickDue(_ picked: DisplayedMinute) {
        window.pickDue(picked)
        take()
    }

    func moveReminders(_ move: Bool) {
        window.moveReminders(move)
        take()
    }

    /// What saving the due time picked does now.
    var dueChange: ItemEdits.DueChange? { window.dueChange }

    func saveDue() {
        window.saveDue()
        take()
    }

    func startReminder(of item: AgendaModel.ItemDrawn) {
        window.startReminder(of: item)
        take()
    }

    func pickReminder(_ picked: DisplayedMinute) {
        window.pickReminder(picked)
        take()
    }

    func addReminder(to item: AgendaModel.ItemDrawn) {
        window.addReminder(to: item)
        take()
    }

    func removeReminder(_ at: Instant, of item: AgendaModel.ItemDrawn) {
        window.removeReminder(at, of: item)
        take()
    }

    func startNew() {
        window.startNew()
        take()
    }

    func fill(_ change: (inout ItemCreate.Draft) -> Void) {
        window.fill(change)
        take()
    }

    func addNewReminder() {
        window.addNewReminder()
        take()
    }

    func saveNew() {
        window.saveNew()
        take()
    }

    func closeNew() {
        window.closeNew()
        take()
    }

    func reopen(_ lost: NewItem) {
        window.reopen(lost)
        take()
    }

    func drop(_ lost: NewItem) { window.drop(lost) }

    /// The system made this window again: the form it kept as text opens, unless it was stored by then.
    func restore(new text: String?) {
        guard let text else { return }
        window.restore(text)
        take()
    }

    /// Ends what the sheet is open for: an edit, or else the form of a new Item under it.
    func closeSheet() {
        if state.due != nil || state.reminder != nil { cancelEdit() } else { closeNew() }
    }

    /// Ends the edit of the due time or of a reminder, whichever is open.
    func cancelEdit() {
        if state.due != nil { window.cancelDue() } else { window.cancelReminder() }
        take()
    }

    private func take() { state = window.state }
}

/// The way to an Item that waits for a window (#176 decision 3): the app's one, asked for by a tapped notification.
@MainActor
final class ItemRoutes: ObservableObject {
    @Published private(set) var route = ItemRoute()

    func ask(_ itemID: String) { route.ask(itemID) }

    /// The user does not want the Item that waits, or went elsewhere on their own.
    func drop() { route.drop() }

    /// The Item the window that calls opens now, if it is in front, would lose no text by it and none took it before.
    func take(inFront: Bool, over text: UnsavedText) -> String? { route.take(inFront: inFront, over: text) }
}
