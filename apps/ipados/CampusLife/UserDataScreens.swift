import CampusLifeKit
import Combine
import Foundation
import Wire

/// What holds the store's one connection between passes: the DeviceLink in the app.
protocol StoreGate: Sendable {
    func betweenPasses<T>(_ body: () throws -> T) throws -> T
}

extension DeviceLink: StoreGate {}

/// A screen's store work: run off the main thread between passes, as a pass may hold the store for as long as the Hub
/// takes, and its result handed back on the main actor.
struct StoreWork: Sendable {
    let gate: any StoreGate
    let run: @Sendable (@escaping @Sendable () -> Void) -> Void

    func perform<T: Sendable>(
        _ work: @escaping @Sendable () throws -> T, then done: @escaping @MainActor (Result<T, any Error>) -> Void
    ) {
        let gate = gate
        let back = OnMain(call: done)
        run {
            let result = Result<T, any Error> { try gate.betweenPasses(work) }
            if Thread.isMainThread {
                MainActor.assumeIsolated { back.call(result) }
            } else {
                DispatchQueue.main.async { MainActor.assumeIsolated { back.call(result) } }
            }
        }
    }
}

/// A callback made on the main actor that crosses to the work's thread and back: it is called only on the main actor.
private struct OnMain<T>: @unchecked Sendable {
    let call: @MainActor (T) -> Void
}

/// "노트": the user's notes, a new note, and the save of a draft (#16 PR8 decision 6).
@MainActor
final class NotesScreen: ObservableObject {
    @Published private(set) var notes: [Notes.Note] = []
    @Published var failure: String?
    private let model: Notes
    private let work: StoreWork

    init(notes: Notes, work: StoreWork) {
        model = notes
        self.work = work
    }

    func reload() {
        let model = model
        work.perform({ try model.list() }, then: { [weak self] result in
            switch result {
            case .success(let notes): self?.notes = notes
            case .failure(let error): self?.failure = "\(error)"
            }
        })
    }

    /// Makes a note; done hears whether it was queued. The same new note saved again makes nothing more.
    func create(_ new: NewNote, done: @escaping @MainActor (Bool) -> Void) {
        let model = model
        work.perform({ try model.create(new) }, then: { [weak self] result in
            self?.ended(result.map { _ in () }, done)
        })
    }

    /// Sends what the user changed in draft; done hears whether it went.
    func save(_ draft: NoteDraft, done: @escaping @MainActor (Bool) -> Void) {
        let model = model
        work.perform({ try model.save(draft) }, then: { [weak self] result in
            self?.ended(result, done)
        })
    }

    private func ended(_ result: Result<Void, any Error>, _ done: @MainActor (Bool) -> Void) {
        switch result {
        case .success:
            done(true)
            reload()
        case .failure(let error):
            failure = "\(error)"
            done(false)
        }
    }
}

/// "충돌": the open ConflictRecords and their resolution (#16 PR8 decision 2). The screen hands over the choices; what
/// goes out is decided in Conflicts.
@MainActor
final class ConflictsScreen: ObservableObject {
    enum Notice: Equatable {
        case wouldBreak([ItemRule])
        case notOpen
        case gone
        case failed(String)
    }

    @Published private(set) var records: [Conflicts.Record] = []
    @Published var notice: Notice?
    private let model: Conflicts
    private let work: StoreWork

    init(conflicts: Conflicts, work: StoreWork) {
        model = conflicts
        self.work = work
    }

    func reload() {
        let model = model
        work.perform({ try model.shown() }, then: { [weak self] result in
            switch result {
            case .success(let records): self?.records = records
            case .failure(let error): self?.notice = .failed("\(error)")
            }
        })
    }

    /// The open records of the entity id.
    func open(for id: String) -> [Conflicts.Record] {
        records.filter { $0.entityID == id }
    }

    /// Resolves record as choices say, against the Hub values it showed; done hears whether a resolve was queued.
    func resolve(_ record: Conflicts.Record, choices: [Conflicts.Unit: Conflicts.Choice], done: @escaping @MainActor (Bool) -> Void) {
        let model = model
        let id = record.id
        let seen = record.seen
        work.perform({ try model.resolve(id, choices: choices, seen: seen) }, then: { [weak self] result in
            guard let self else { return }
            switch result {
            case .success(.queued):
                done(true)
            case .success(.wouldBreak(let rules)):
                notice = .wouldBreak(rules)
                done(false)
            case .success(.notOpen):
                notice = .notOpen
                done(false)
            case .success(.gone):
                notice = .gone
                done(false)
            case .failure(let error):
                notice = .failed("\(error)")
                done(false)
            }
            reload()
        })
    }
}

/// "확인 필요": the rejected list (#16 PR8 decision 5).
@MainActor
final class RejectedScreen: ObservableObject {
    @Published private(set) var entries: [Rejected.Entry] = []
    @Published var failure: String?
    private let model: Rejected
    private let work: StoreWork

    init(rejected: Rejected, work: StoreWork) {
        model = rejected
        self.work = work
    }

    func reload() {
        let model = model
        work.perform({ try model.shown() }, then: { [weak self] result in
            switch result {
            case .success(let entries): self?.entries = entries
            case .failure(let error): self?.failure = "\(error)"
            }
        })
    }

    func discard(_ entry: Rejected.Entry) {
        let model = model
        let seq = entry.seq
        work.perform({ try model.discard(seq) }, then: { [weak self] result in
            if case .failure(let error) = result { self?.failure = "\(error)" }
            self?.reload()
        })
    }
}

/// A note open in the editor and the ways out of it: closing, the open conflict and each evidence all ask before an
/// unsaved change goes (#16 PR8 decision 6).
@MainActor
final class NoteEditor: ObservableObject {
    enum Exit: Equatable {
        case close
        case conflict(String)
        case evidence(Locator)
        /// "강의 상세" of the session whose note this one was forked from.
        case lecture(String)
    }

    @Published var draft: NoteDraft
    @Published private(set) var asking: Exit?
    private let leave: (Exit) -> Void

    init(note: Notes.Note, leave: @escaping (Exit) -> Void) {
        draft = NoteDraft(note)
        self.leave = leave
    }

    /// Leaves by exit at once when nothing changed; otherwise asks first.
    func request(_ exit: Exit) {
        if draft.isChanged { asking = exit } else { leave(exit) }
    }

    /// The answer "저장 안 함" to the question about exit: the draft goes and the editor leaves by exit.
    func discard(_ exit: Exit) {
        asking = nil
        leave(exit)
    }

    /// The answer "취소": the editor stays with the draft as it is.
    func keepEditing() {
        asking = nil
    }
}
