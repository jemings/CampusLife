import CampusLifeKit
import Combine
import Foundation
import Wire

/// What holds the store's one connection between passes: the DeviceLink in the app.
protocol StoreGate: Sendable {
    func betweenPasses<T>(_ body: () throws -> T) throws -> T
}

extension DeviceLink: StoreGate {}

struct NotBuilt: Error {}

/// A screen's store work.
struct StoreWork: Sendable {
    let gate: any StoreGate
    let run: @Sendable (@escaping @Sendable () -> Void) -> Void

    @MainActor
    func perform<T: Sendable>(
        _ work: @escaping @Sendable () throws -> T, then done: @escaping @MainActor (Result<T, any Error>) -> Void
    ) {
        done(.failure(NotBuilt()))
    }
}

@MainActor
final class NotesScreen: ObservableObject {
    @Published private(set) var notes: [Notes.Note] = []
    @Published var failure: String?

    init(notes: Notes, work: StoreWork) {}

    func reload() {}

    func create(title: String, body: String, done: @escaping @MainActor (Bool) -> Void) {
        done(false)
    }

    func save(_ draft: NoteDraft, done: @escaping @MainActor (Bool) -> Void) {
        done(false)
    }
}

@MainActor
final class ConflictsScreen: ObservableObject {
    enum Notice: Equatable {
        case wouldBreak([ItemRule])
        case notOpen
        case failed(String)
    }

    @Published private(set) var records: [Conflicts.Record] = []
    @Published var notice: Notice?

    init(conflicts: Conflicts, work: StoreWork) {}

    func reload() {}

    func resolve(_ record: Conflicts.Record, choices: [Conflicts.Unit: Conflicts.Choice], done: @escaping @MainActor (Bool) -> Void) {
        done(false)
    }
}

@MainActor
final class RejectedScreen: ObservableObject {
    @Published private(set) var entries: [Rejected.Entry] = []
    @Published var failure: String?

    init(rejected: Rejected, work: StoreWork) {}

    func reload() {}

    func discard(_ entry: Rejected.Entry) {}
}
