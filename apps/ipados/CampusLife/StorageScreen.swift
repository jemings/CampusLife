import CampusLifeKit
import Combine
import Foundation

/// "저장 공간" (#168): how long the originals the Hub holds in a backup stay on this iPad, what "공간 확보" would drop
/// now, and the drop itself once the user has read what goes (D14).
@MainActor
final class StorageScreen: ObservableObject {
    enum Notice: Equatable {
        case freed(LocalCleanup.Dropped)
        case failed(String)
    }

    @Published private(set) var retentionDays: Int
    /// What "공간 확보" would drop now; nil until it is read.
    @Published private(set) var plan: LocalCleanup.Plan?
    /// The plan the user is asked about; nil while they are not.
    @Published private(set) var asked: LocalCleanup.Plan?
    @Published private(set) var notice: Notice?
    /// Whether "공간 확보" waits for a pass to let the store go.
    var waits: Bool { false }

    private let cleanup: LocalCleanup
    private let settings: StorageSettings
    private let freed: @MainActor () -> Void
    /// LocalCleanup holds the gate itself.
    private let work: StoreWork

    /// freed runs once copies went, as their Captures may have gone with them.
    init(
        cleanup: LocalCleanup, settings: StorageSettings, freed: @escaping @MainActor () -> Void,
        run: @escaping @Sendable (@escaping @Sendable () -> Void) -> Void
    ) {
        self.cleanup = cleanup
        self.settings = settings
        self.freed = freed
        work = StoreWork(gate: Ungated(), run: run)
        retentionDays = settings.retentionDays()
    }

    func reload() {
        read { self.plan = $0 }
    }

    func setRetentionDays(_ days: Int) {
        settings.setRetentionDays(days)
        retentionDays = settings.retentionDays()
    }

    /// Reads what "공간 확보" would drop now and asks the user about it; nothing goes yet.
    func ask() {
        read { plan in
            self.plan = plan
            self.asked = plan
            self.notice = nil
        }
    }

    func cancel() {
        asked = nil
    }

    /// The user agreed to plan, the one they were asked about.
    func free(_ plan: LocalCleanup.Plan) {
        asked = nil
        let cleanup = cleanup
        work.perform({ try cleanup.free(plan) }, then: { result in
            switch result {
            case .success(let dropped): self.notice = .freed(dropped)
            case .failure(let error): self.notice = .failed("\(error)")
            }
            self.reload()
            self.freed()
        })
    }

    private func read(_ then: @escaping @MainActor (LocalCleanup.Plan) -> Void) {
        let cleanup = cleanup
        work.perform({ try cleanup.plan() }, then: { result in
            switch result {
            case .success(let plan): then(plan)
            case .failure(let error): self.notice = .failed("\(error)")
            }
        })
    }
}
