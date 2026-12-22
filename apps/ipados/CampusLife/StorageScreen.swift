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

    /// Where "공간 확보" stands. One at a time: a tap while it is not idle asks for nothing.
    enum Freeing: Equatable {
        case idle
        /// Reads what it would drop.
        case reading
        case asking(LocalCleanup.Plan)
        case deleting
    }

    @Published private(set) var retentionDays: Int
    /// What "공간 확보" would drop now; nil until it is read.
    @Published private(set) var plan: LocalCleanup.Plan?
    @Published private(set) var freeing = Freeing.idle
    @Published private(set) var notice: Notice?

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

    /// The plan the user is asked about; nil while they are not.
    var asked: LocalCleanup.Plan? {
        if case .asking(let plan) = freeing { return plan }
        return nil
    }

    /// Whether what the user asked for is still to end, as while a pass holds the store.
    var waits: Bool { freeing == .reading || freeing == .deleting }

    func reload() {
        read { result in
            switch result {
            case .success(let plan): self.plan = plan
            case .failure(let error): self.notice = .failed("\(error)")
            }
        }
    }

    func setRetentionDays(_ days: Int) {
        settings.setRetentionDays(days)
        retentionDays = settings.retentionDays()
    }

    /// Reads what "공간 확보" would drop now and asks the user about it; nothing goes yet.
    func ask() {
        guard freeing == .idle else { return }
        freeing = .reading
        notice = nil
        read { result in
            switch result {
            case .success(let plan):
                self.plan = plan
                self.freeing = .asking(plan)
            case .failure(let error):
                self.freeing = .idle
                self.notice = .failed("\(error)")
            }
        }
    }

    /// The question is closed; an answer already given stands.
    func cancel() {
        guard asked != nil else { return }
        freeing = .idle
    }

    /// The user agreed to plan, the one they were asked about.
    func free(_ plan: LocalCleanup.Plan) {
        guard freeing != .deleting else { return }
        freeing = .deleting
        let cleanup = cleanup
        work.perform({ try cleanup.free(plan) }, then: { result in
            self.freeing = .idle
            switch result {
            case .success(let dropped): self.notice = .freed(dropped)
            case .failure(let error): self.notice = .failed("\(error)")
            }
            self.reload()
            self.freed()
        })
    }

    private func read(_ then: @escaping @MainActor (Result<LocalCleanup.Plan, any Error>) -> Void) {
        let cleanup = cleanup
        work.perform({ try cleanup.plan() }, then: then)
    }
}
