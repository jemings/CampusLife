import CampusLifeKit
import Combine
import Foundation

/// The pairing model as the screen observes it: each state it reaches is published on the main actor.
@MainActor
final class PairingScreen: ObservableObject {
    @Published private(set) var state: PairingModel.State
    private let model: PairingModel

    init(model: PairingModel) {
        self.model = model
        state = model.state
        // The screen lasts as long as the app, so holding it here keeps nothing alive that would go.
        model.changed = { state in
            Task { @MainActor in self.state = state }
        }
    }

    func load() { model.load() }

    func scanned(_ text: String) { model.scanned(text) }

    func typed(hubURL: String, code: String) { model.typed(hubURL: hubURL, code: code) }

    func confirmOtherHub() { model.confirmOtherHub() }

    func cancelOtherHub() { model.cancelOtherHub() }

    func rescan() { model.rescan() }

    func reissue() { model.reissue() }
}

/// The last pass the app ran while open, and a way to ask for one.
@MainActor
final class SyncStatus: ObservableObject {
    @Published private(set) var outcome: SyncOutcome?
    @Published private(set) var running = false
    private let schedule: any SyncSchedule

    init(schedule: any SyncSchedule) {
        self.schedule = schedule
    }

    func syncNow() {
        running = true
        schedule.requestSync()
    }

    func ended(_ outcome: SyncOutcome?) {
        self.outcome = outcome
        running = false
    }
}
