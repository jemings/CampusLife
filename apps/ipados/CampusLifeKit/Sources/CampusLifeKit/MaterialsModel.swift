import Foundation
import Wire

/// "Hub의 자료" on the iPad, as Android's ui/MaterialsModel: the one open the user started, as a Session.
public final class MaterialsModel: @unchecked Sendable {
    public typealias Open = @Sendable (
        _ sha256: String, _ large: Bool, _ stopped: () -> Bool, _ progress: (MaterialFiles.Opened) -> Void
    ) throws -> MaterialFiles.Opened

    public enum Purpose: Sendable, Hashable {
        case view
        case export
    }

    /// What an open is of.
    public enum Subject: Sendable, Hashable {
        case shelved(MaterialShelf.Entry)
        case cited(blob: String, name: String?)

        public var name: String? {
            switch self {
            case .shelved(let entry): entry.attachment.originalFilename
            case .cited(_, let name): name
            }
        }

        /// The Blob that opens for viewing, which handwriting on it belongs to; nil when nothing does.
        public var viewedBlob: String? {
            switch self {
            case .shelved(let entry): entry.viewedBlob
            case .cited(let blob, _): blob
            }
        }
    }

    /// Where an open stands, as the screen shows it.
    public enum Step: Sendable, Hashable {
        case fetching(bytes: Int64?, of: Int64?)
        case showing(URL, attempt: Int)
        case unavailable(MaterialFiles.Reason)
        case large(bytes: Int64)
        case choosing(URL)
    }

    public struct Session: Sendable, Hashable {
        public var subject: Subject
        public var purpose: Purpose
        public var step: Step
        public var page: Int
    }

    /// Called with each new session, nil once closed, on the thread that changed it.
    public var changed: (@Sendable (Session?) -> Void)?

    private let open: Open
    private let run: (@escaping @Sendable () -> Void) -> Void
    private let lock = NSRecursiveLock()
    private var current: Session?
    /// Which open is the session's: one that started before a close or another open shows nothing more.
    private var generation = 0
    private var attempts = 0
    /// Whether the open already fetched again a copy the viewer found gone: a second loss is told, not fetched again.
    private var refetched = false
    /// The Blob the user said yes to fetching over a metered network, kept through a retry or a refetch of that open.
    private var largeYes: String?

    /// open is MaterialFiles.open; run starts work off the caller's thread in the app.
    public init(open: @escaping Open, run: @escaping (@escaping @Sendable () -> Void) -> Void) {
        self.open = open
        self.run = run
    }

    public var session: Session? {
        lock.lock()
        defer { lock.unlock() }
        return current
    }

    /// Opens what entry opens, at page; an entry that opens nothing starts no open.
    public func view(_ entry: MaterialShelf.Entry, page: Int = 0) {
        guard Self.viewed(entry) != nil else { return }
        begin(Session(subject: .shelved(entry), purpose: .view, step: .fetching(bytes: nil, of: nil), page: page))
    }

    /// Opens the Blob a citation names, itself, at page (#76 PR3 decision 3).
    public func cite(blob: String, name: String?, page: Int) {
        begin(Session(subject: .cited(blob: blob, name: name), purpose: .view, step: .fetching(bytes: nil, of: nil), page: page))
    }

    /// Fetches what subject saves, a shelf file's original or a cited Blob itself; then the screen asks where.
    public func export(_ subject: Subject) {
        begin(Session(subject: subject, purpose: .export, step: .fetching(bytes: nil, of: nil), page: 0))
    }

    /// The user's yes to a large Blob over a metered network.
    public func fetchLarge() {
        lock.lock()
        defer { lock.unlock() }
        guard let now = current, case .large = now.step else { return }
        largeYes = Self.blob(of: now)
        fetch(now)
    }

    /// Does again what the session did, from the start.
    public func retry() {
        lock.lock()
        defer { lock.unlock() }
        guard let now = current else { return }
        refetched = false
        fetch(now)
    }

    public func close() {
        lock.lock()
        generation += 1
        current = nil
        let changed = changed
        lock.unlock()
        changed?(nil)
    }

    /// The viewer found the file it was given gone, as after a clear: fetched again once, then told as cleared.
    public func lost() {
        lock.lock()
        defer { lock.unlock() }
        guard let now = current, case .showing = now.step else { return }
        if refetched {
            set(now.with(step: .unavailable(.cleared)))
        } else {
            refetched = true
            fetch(now)
        }
    }

    /// The viewer shows page, from 0.
    public func turned(page: Int) {
        lock.lock()
        defer { lock.unlock() }
        guard var now = current else { return }
        now.page = page
        current = now
    }

    private func begin(_ session: Session) {
        lock.lock()
        defer { lock.unlock() }
        largeYes = nil
        refetched = false
        attempts = 0
        fetch(session)
    }

    /// The Blob a session fetches: what opens for viewing, the original for saving.
    private static func blob(of session: Session) -> String {
        switch session.subject {
        case .cited(let blob, _):
            return blob
        case .shelved(let entry):
            switch session.purpose {
            case .view: return viewed(entry) ?? entry.attachment.blobSHA256
            case .export: return entry.attachment.blobSHA256
            }
        }
    }

    private static func viewed(_ entry: MaterialShelf.Entry) -> String? {
        switch entry.material {
        case .original(let blob), .rendition(_, let blob): blob
        case .noRendition, .unsupported, .identifying: nil
        }
    }

    /// Runs the open of session as the session's one open, in place of the one before.
    private func fetch(_ session: Session) {
        generation += 1
        let mine = generation
        let blob = Self.blob(of: session)
        let large = largeYes == blob
        set(session.with(step: .fetching(bytes: nil, of: nil)))
        let open = open
        run { [self] in
            let stopped = { self.isStale(mine) }
            let end: MaterialFiles.Opened
            do {
                end = try open(blob, large, stopped) { step in
                    if case .progress(let bytes, let of) = step {
                        self.show(mine, .fetching(bytes: bytes, of: of))
                    }
                }
            } catch {
                return
            }
            switch end {
            case .ready(let file):
                self.showReady(mine, file, purpose: session.purpose)
            case .unavailable(let reason):
                self.show(mine, .unavailable(reason))
            case .large(let bytes):
                self.show(mine, .large(bytes: bytes))
            case .progress(let bytes, let of):
                self.show(mine, .fetching(bytes: bytes, of: of))
            }
        }
    }

    private func isStale(_ mine: Int) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return generation != mine
    }

    private func showReady(_ mine: Int, _ file: URL, purpose: Purpose) {
        lock.lock()
        defer { lock.unlock() }
        guard generation == mine else { return }
        switch purpose {
        case .view:
            attempts += 1
            show(mine, .showing(file, attempt: attempts))
        case .export:
            show(mine, .choosing(file))
        }
    }

    /// Shows step while mine is the session's open: a step that comes after a close or another open is dropped.
    private func show(_ mine: Int, _ step: Step) {
        lock.lock()
        defer { lock.unlock() }
        guard generation == mine, let now = current else { return }
        set(now.with(step: step))
    }

    private func set(_ session: Session) {
        current = session
        changed?(session)
    }
}

extension MaterialsModel.Session {
    func with(step: MaterialsModel.Step) -> Self {
        var copy = self
        copy.step = step
        return copy
    }
}
