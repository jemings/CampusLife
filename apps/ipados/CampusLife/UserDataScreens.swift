import CampusLifeKit
import Combine
import Foundation
import Wire

/// "노트": the user's notes, a new note, and the save of a draft (#16 PR8 decision 6).
@MainActor
final class NotesScreen: ObservableObject {
    @Published private(set) var notes: [Notes.Note] = []
    @Published var failure: String?
    private let model: Notes
    private let work: StoreWork
    /// How many times this process moved to another Hub.
    private(set) var moves = 0

    init(notes: Notes, work: StoreWork) {
        model = notes
        self.work = work
    }

    /// A read begun before a move shows nothing and is made again: it may end after one of the new Hub.
    func reload() {
        let (model, moves) = (model, moves)
        work.perform({ try model.list() }, then: { [weak self] result in
            guard let self else { return }
            guard self.moves == moves else { return reload() }
            switch result {
            case .success(let notes): self.notes = notes
            case .failure(let error): failure = "\(error)"
            }
        })
    }

    /// No note of the Hub before is offered any more, as its evidence opens documents. Those made here and not sent stay.
    func hubMoved() {
        moves += 1
        notes = notes.filter { $0.rev == nil }
    }

    /// Whether an editor opened after the first opened moves still offers the evidence of note: its documents are of that Hub.
    func offersEvidence(of note: Notes.Note, since opened: Int) -> Bool { !note.refs.isEmpty && moves == opened }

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
    /// What "버리기" left: its row says so, or the head of the list when it has none any more.
    struct NotDropped: Equatable {
        let seq: Int64
        let text: String
        let hasRow: Bool
    }

    @Published private(set) var entries: [Rejected.Entry] = []
    /// How many pieces of handwriting are here that cannot be read.
    @Published private(set) var unreadableInk = 0
    /// Why the list could not be read last.
    @Published private(set) var failure: String?
    /// Until the row changes, another is dropped, or the screen is left.
    @Published private(set) var notDropped: NotDropped?
    private let model: Rejected
    private let work: StoreWork
    private let announcer: Announcer
    private let discarded: @MainActor () -> Void

    /// discarded runs after each "버리기", for the screens that count what is refused.
    init(rejected: Rejected, work: StoreWork, announcer: Announcer, discarded: @escaping @MainActor () -> Void = {}) {
        model = rejected
        self.work = work
        self.announcer = announcer
        self.discarded = discarded
    }

    func reload(then: (@MainActor () -> Void)? = nil) {
        let model = model
        work.perform({ (try model.shown(), try model.unreadableInk()) }, then: { [weak self] result in
            guard let self else { return }
            switch result {
            case .success((let entries, let unreadableInk)):
                self.unreadableInk = unreadableInk
                if let seq = notDropped?.seq, entries.first(where: { $0.seq == seq }) != self.entries.first(where: { $0.seq == seq }) {
                    notDropped = nil
                }
                self.entries = entries
                failure = nil
            case .failure(let error): failure = "\(error)"
            }
            then?()
        })
    }

    func discard(_ entry: Rejected.Entry) {
        let model = model
        notDropped = nil
        work.perform({ try model.discard(entry) }, then: { [weak self, discarded] result in
            discarded()
            // Said over the list as it is by then.
            switch result {
            case .success(.changed): self?.reload { self?.left(entry.seq) }
            case .success: self?.reload()
            case .failure(let error): self?.reload { self?.left(entry.seq, why: "\(error)") }
            }
        })
    }

    /// "다시 저장" of refused handwriting. Its row goes from the list as it is on its way again.
    func saveAgain(_ entry: Rejected.Entry) {
        let model = model
        notDropped = nil
        work.perform({ try model.saveAgain(entry) }, then: { [weak self] result in
            switch result {
            case .success(.isWrittenOn): self?.reload { self?.left(entry.seq, why: Self.isWrittenOn, what: "다시 저장하지 못했습니다.") }
            case .success: self?.reload()
            case .failure(let error): self?.reload { self?.left(entry.seq, why: "\(error)", what: "다시 저장하지 못했습니다.") }
            }
        })
    }

    static let isWrittenOn = "이 쪽의 필기가 아직 끝나지 않았거나 저장되지 않았습니다. 필기를 마치고 10초쯤 뒤에 다시 누르세요. 저장하지 못한 필기가 있으면 먼저 저장하거나 버리세요."

    /// The user leaves the screen: what was said here and seen is not said again on return.
    func seen() { notDropped = nil }

    private func left(_ seq: Int64, why: String? = nil, what: String = "버리지 못했습니다.") {
        let hasRow = entries.contains { $0.seq == seq }
        let changed = hasRow ? "그 사이 이 변경이 달라져 버리지 않았습니다." : "그 사이 Hub로 다시 보낸 변경이라 버리지 않았습니다."
        let text = why.map { "\(what) \($0)" } ?? changed
        notDropped = NotDropped(seq: seq, text: text, hasRow: hasRow)
        announcer.tell(text, once: UUID())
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
