import Foundation
import Wire

/// "강의" as the screens observe it (#16 PR8d decision 12): the sessions by course, and the session open with its AI
/// note, its body fetched when it opens and left to the copies' LRU (decision 8). A read that ends after a later one
/// began shows nothing, as ShelfModel's text reads. Its lock guards only the state in memory and is never held while the
/// cache or a file is read; the reads run where run puts them.
public final class LectureModel: @unchecked Sendable {
    public enum Reading: Sendable, Hashable {
        case reading
        case read(NoteShown)
        /// No note to show: what the Hub's jobs say of it.
        case missing(NoteStatus)
        /// The body did not open: why its fetch failed, or nil when its bytes are no note this build reads.
        case unreadable(MaterialFiles.Reason?)
        /// The session, or the note asked, is no longer in the cache.
        case gone
    }

    public struct State: Sendable, Hashable {
        public var courses: [Lectures.CourseSessions] = []
        /// The notes forked from a lecture note, by note id.
        public var forks: [String: Lectures.ForkOf] = [:]
        /// The session open; nil while none is, or once it is gone.
        public var detail: Lectures.Detail?
        /// The note of the session open; nil while none is open.
        public var note: Reading?

        public init() {}
    }

    /// Called with each new state, on the thread that changed it.
    public var changed: (@Sendable (State) -> Void)?

    private let rows: @Sendable () throws -> [CachedRow]
    private let files: MaterialFiles
    private let run: (@escaping @Sendable () -> Void) -> Void
    private let lock = NSRecursiveLock()
    private var current = State()
    private var listReads = 0
    private var noteReads = 0
    /// The session open and the note asked of it, nil for its current one.
    private var opened: Opened?

    private struct Opened: Sendable, Hashable {
        let session: String
        let note: String?
    }

    /// rows reads the cache, waiting for a pass that holds it; files opens a body, fetching it when no copy is here;
    /// run starts work off the caller's thread.
    public init(
        rows: @escaping @Sendable () throws -> [CachedRow], files: MaterialFiles,
        run: @escaping (@escaping @Sendable () -> Void) -> Void
    ) {
        self.rows = rows
        self.files = files
        self.run = run
    }

    public var state: State {
        lock.lock()
        defer { lock.unlock() }
        return current
    }

    /// Reads the sessions again, as after a pass, and the session open: its note is read again only when another one
    /// is now the one to show.
    public func reload() {
        let mine = bump(\.listReads)
        let rows = rows
        run { [self] in
            let read = (try? rows()) ?? []
            let courses = Lectures.of(read)
            let forks = Lectures.forks(read)
            update(if: { self.listReads == mine }) { state in
                state.courses = courses
                state.forks = forks
            }
        }
        reloadOpen()
    }

    /// Reads the session open again, as after a pass, without the list: its note is read again only when another one
    /// is now the one to show.
    public func reloadOpen() {
        lock.lock()
        let open = opened
        lock.unlock()
        if let open { read(open, quietly: true) }
    }

    /// Opens session and its note: note names one of its lecture_notes, nil its current one.
    public func open(session: String, note: String? = nil) {
        let open = Opened(session: session, note: note)
        lock.lock()
        opened = open
        lock.unlock()
        read(open, quietly: false)
    }

    /// The session closed: a read still running shows nothing.
    public func close() {
        _ = bump(\.noteReads)
        lock.lock()
        opened = nil
        lock.unlock()
        update { state in
            state.detail = nil
            state.note = nil
        }
    }

    /// Nothing of the Hub before is offered any more: a read of it still running shows nothing.
    public func hubMoved() {
        _ = bump(\.listReads)
        _ = bump(\.noteReads)
        update { state in
            state.courses = []
            state.forks = [:]
            state.detail = nil
            if state.note != nil { state.note = .gone }
        }
    }

    /// Reads open: its detail, then the note's body unless quietly finds that note shown already.
    private func read(_ open: Opened, quietly: Bool) {
        let mine = bump(\.noteReads)
        if !quietly { update { $0.note = .reading } }
        let rows = rows
        let files = files
        run { [self] in
            let read = (try? rows()) ?? []
            guard let detail = Lectures.detail(open.session, in: read) else {
                update(if: { self.noteReads == mine }) { state in
                    state.detail = nil
                    state.note = .gone
                }
                return
            }
            let version = open.note.map { id in ([detail.current].compactMap { $0 } + detail.previous).first { $0.id == id } } ?? detail.current
            guard let version else {
                update(if: { self.noteReads == mine }) { state in
                    state.detail = detail
                    state.note = open.note == nil ? .missing(detail.status) : .gone
                }
                return
            }
            if quietly, case .read(let shown)? = self.state.note, shown.artifactID == version.id {
                update(if: { self.noteReads == mine }) { $0.detail = detail }
                return
            }
            let note = Self.note(version, previous: version.id != detail.current?.id, files: files)
            update(if: { self.noteReads == mine }) { state in
                state.detail = detail
                state.note = note
            }
        }
    }

    /// The body of version as a note; a copy that went before it was read is opened once more.
    private static func note(_ version: Lectures.NoteVersion, previous: Bool, files: MaterialFiles) -> Reading {
        for _ in 0..<2 {
            let opened: MaterialFiles.Opened
            do {
                opened = try files.open(version.body, large: true)
            } catch {
                return .unreadable(.cleared)
            }
            switch opened {
            case .ready(let file):
                guard let data = try? Data(contentsOf: file) else { continue }
                guard let body = try? ArtifactBody.read(data) else { return .unreadable(nil) }
                return .read(NoteShown(body, artifactID: version.id, createdAt: version.createdAt, previous: previous))
            case .unavailable(let reason):
                return .unreadable(reason)
            case .large, .progress:
                return .unreadable(nil)
            }
        }
        return .unreadable(.cleared)
    }

    private func bump(_ reads: ReferenceWritableKeyPath<LectureModel, Int>) -> Int {
        lock.lock()
        defer { lock.unlock() }
        self[keyPath: reads] += 1
        return self[keyPath: reads]
    }

    private func update(_ change: (inout State) -> Void) {
        update(if: { true }, change)
    }

    /// Writes change into the state unless isLatest, asked under the lock, says the work writing is no longer the
    /// latest.
    private func update(if isLatest: () -> Bool, _ change: (inout State) -> Void) {
        lock.lock()
        guard isLatest() else {
            lock.unlock()
            return
        }
        change(&current)
        let now = current
        let changed = changed
        lock.unlock()
        changed?(now)
    }
}
