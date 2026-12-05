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

    func ended(_ result: Result<SyncOutcome, any Error>) {
        outcome = try? result.get()
        running = false
    }

    var line: String {
        guard let outcome else { return "이번 실행에서는 아직 동기화하지 않았습니다." }
        switch outcome {
        case .synced(let largeWaiting, let deferred):
            return largeWaiting || deferred ? "동기화했습니다. 기다리는 파일이 있습니다." : "동기화했습니다."
        case .notPaired: return "연결된 Hub가 없습니다."
        case .hubNotReached: return "Hub에 닿지 못했습니다."
        case .hubFailed: return "Hub가 오류로 답했습니다."
        case .dormant: return "Hub에서 이 기기를 다시 승인해야 합니다."
        case .unauthorized: return "Hub가 토큰을 받지 않습니다. 새 토큰을 받거나 다시 연결하세요."
        case .revoked: return "Hub가 이 기기를 해지했습니다. 다시 연결하세요."
        case .wrongHub: return "연결한 Hub가 아닌 다른 Hub가 답했습니다."
        case .contractTooOld: return "앱을 새 버전으로 올려야 합니다."
        }
    }
}
