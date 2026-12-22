import CampusLifeKit
import Combine
import Foundation

@MainActor
final class StorageScreen: ObservableObject {
    enum Notice: Equatable {
        case freed(LocalCleanup.Dropped)
        case failed(String)
    }

    @Published private(set) var retentionDays = 0
    @Published private(set) var plan: LocalCleanup.Plan?
    @Published private(set) var asked: LocalCleanup.Plan?
    @Published private(set) var notice: Notice?

    init(
        cleanup: LocalCleanup, settings: StorageSettings, freed: @escaping @MainActor () -> Void,
        run: @escaping @Sendable (@escaping @Sendable () -> Void) -> Void
    ) {}

    func reload() {}

    func setRetentionDays(_ days: Int) {}

    func ask() {}

    func cancel() {}

    func free(_ plan: LocalCleanup.Plan) {}
}
