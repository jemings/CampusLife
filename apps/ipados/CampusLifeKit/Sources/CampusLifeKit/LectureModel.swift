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

    private let lock = NSLock()
    private var current = State()

    public init(
        rows: @escaping @Sendable () throws -> [CachedRow], files: MaterialFiles,
        run: @escaping (@escaping @Sendable () -> Void) -> Void
    ) {}

    public var state: State {
        lock.lock()
        defer { lock.unlock() }
        return current
    }

    public func reload() {}

    public func open(session: String, note: String? = nil) {}

    public func close() {}
}
