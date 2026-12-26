import CampusLifeKit
import Foundation
import Wire

/// "카드 복습" as every window shows it alike (#210 decision 4): the cards due, and the answers on their way to the store. What
/// a window has of its own is in the CardsWindowScreen it makes here.
@MainActor
final class CardsScreen: ObservableObject {
    @Published private(set) var state: CardsModel.State
    private let model: CardsModel
    private let time: any BackgroundTime
    /// The time asked for while an answer waits to be stored, so leaving the app does not lose it (decision 5).
    private var held: AskedTime?

    init(model: CardsModel, time: any BackgroundTime = SystemBackgroundTime(name: "campuslife.card")) {
        self.model = model
        self.time = time
        state = model.state
        // A press is made on the main thread, and its time is asked for before the app can leave.
        model.changed = { [weak self] in
            if Thread.isMainThread {
                MainActor.assumeIsolated { self?.take() }
            } else {
                Task { @MainActor in self?.take() }
            }
        }
    }

    /// Reads the cards again, as after a pass.
    func reload() { model.reload() }

    /// Reads today again, as the app comes to the front or the clock is set. An answer that still waits asks for time anew,
    /// as the system may have taken back what it gave.
    func lookAgain() {
        held?.end()
        held = nil
        model.lookAgain()
    }

    func storeAgain() { model.storeAgain() }

    func forget(_ gone: [CardsModel.Gone]) { model.forget(gone) }

    func window() -> CardsWindowScreen { CardsWindowScreen(window: model.window()) }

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

/// One window of "카드 복습": the course chosen and the review going on, which stays as the window shows other sections.
@MainActor
final class CardsWindowScreen: ObservableObject {
    @Published private(set) var state: CardsWindow.State
    private let window: CardsWindow

    init(window: CardsWindow) {
        self.window = window
        state = window.state
        // As CardsScreen: a card pressed is gone from the screen in the same turn.
        window.changed = { [weak self] in
            if Thread.isMainThread {
                MainActor.assumeIsolated { self?.take() }
            } else {
                Task { @MainActor in self?.take() }
            }
        }
    }

    /// The system made this window again, with the text it kept of it.
    func restore(_ text: String?) {
        if let text { window.restore(text) }
    }

    func choose(_ course: String?) { window.choose(course) }

    func start(_ wanted: CardsWindow.Wanted) { window.start(wanted) }

    func quit(for wanted: CardsWindow.Wanted) { window.quit(for: wanted) }

    func end(_ question: CardsWindow.Question) { window.end(question) }

    func resume() { window.resume() }

    func close() { window.close() }

    func reveal(_ cardID: String) { window.reveal(cardID) }

    func skip(_ cardID: String) { window.skip(cardID) }

    func rate(_ cardID: String, _ rating: Rating) { window.rate(cardID, rating) }

    private func take() { state = window.state }
}
