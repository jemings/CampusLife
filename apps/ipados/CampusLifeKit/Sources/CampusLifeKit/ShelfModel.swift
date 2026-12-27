import Foundation
import Wire

/// What "Hub의 자료" holds for every window alike: the shelf read from the cache, the files kept offline, and the copies
/// handed to the system's save sheets. What a window has open is in the ViewerWindow it makes here. Its lock guards only the state in memory and is never
/// held while the cache or the disk is read, so the state never waits for a reload. The user's keep and clear write the
/// copies folder under that folder's own lock, so of a reload they wait only for its one listing of the copies folder
/// as it reads the keeps. The user's clear runs on the caller's thread, even while a kept file is fetched or a pass
/// holds the store (#16, orchestrator decision 2026-12-14), but waits for handwriting that is being saved or files that are
/// being cleaned up: not to be called on the main thread. Reads and fetches each go to run on their own.
public final class ShelfModel: @unchecked Sendable {
    public struct State: Sendable, Hashable {
        public var shelf = MaterialShelf.Shelf.empty
        /// The Blobs of shelf entries kept offline.
        public var kept: Set<String> = []
        /// How many clears ran, so the screen can say so after each.
        public var clears = 0
    }

    /// Called with each new state, on the thread that changed it.
    public var changed: (@Sendable (State) -> Void)?

    private let rows: @Sendable () throws -> [CachedRow]
    private let keptBlobs: @Sendable () -> Set<String>
    private let feed: Feed
    private let files: MaterialFiles
    private let exports: URL
    private let clearCopies: @Sendable () -> Void
    private let run: (@escaping @Sendable () -> Void) -> Void
    private let lock = NSRecursiveLock()
    private var current = State()
    /// Which read of the shelf is the latest: an earlier one that ends later shows nothing.
    private var shelfReads = 0
    /// How many times the user's clear or keep changed the keeps on the disk: a reload that read the keeps before one
    /// of them reads them again.
    private var keepWrites = 0
    /// The folders in exports whose save sheet has not ended, in whatever window.
    private var saving: Set<String> = []
    /// Weak, as a window closed is not told any more.
    private var windows: [() -> ViewerWindow?] = []

    /// rows reads the cache, waiting for a pass that holds it; exports is the folder the save sheets' copies go in, and
    /// what a sheet left there when the app quit goes now, so a device has one ShelfModel; run starts work off the caller's
    /// thread, none of it waiting for another; clearCopies is Handwriting.clearCopies; keptBlobs reads which Blobs the user
    /// keeps offline, by default from the copies of files.
    public init(
        rows: @escaping @Sendable () throws -> [CachedRow], feed: Feed, files: MaterialFiles, exports: URL,
        clearCopies: @escaping @Sendable () -> Void, run: @escaping (@escaping @Sendable () -> Void) -> Void,
        keptBlobs: (@Sendable () -> Set<String>)? = nil
    ) {
        self.rows = rows
        let copies = files.copies
        self.keptBlobs = keptBlobs ?? { copies.keptBlobs() }
        self.feed = feed
        self.files = files
        self.exports = exports
        self.clearCopies = clearCopies
        self.run = run
        try? FileManager.default.removeItem(at: exports)
        feed.followMoves { [weak self] in self?.hubMoved() }
    }

    public var state: State {
        lock.lock()
        defer { lock.unlock() }
        return current
    }

    /// Reads the shelf from the cache again, as after a pass. The keeps are read with no lock held; when the user's
    /// clear or keep changes them meanwhile, they are read again, so the state shows them as the disk holds them after.
    public func reload() {
        let mine = bump(\.shelfReads)
        let keptBlobs = keptBlobs
        run { [self] in
            let shelf = MaterialShelf.of(rowsClosingWhatWasPurged(in: openWindows()) ?? [])
            let shown = Set((shelf.courses.flatMap(\.entries) + shelf.unfiled).compactMap(\.viewedBlob))
            while latest(\.shelfReads) == mine {
                let writes = latest(\.keepWrites)
                let kept = keptBlobs().intersection(shown)
                let wrote = update(if: { self.shelfReads == mine && self.keepWrites == writes }) { state in
                    state.shelf = shelf
                    state.kept = kept
                }
                if wrote { return }
            }
        }
    }

    private func openWindows() -> [() -> ViewerWindow?] {
        lock.lock()
        defer { lock.unlock() }
        return windows
    }

    /// The rows of the cache; nil when they do not read. What a window had open before they were read and they do not have was
    /// purged, when they are of a feed read to its end (D43): one read anew may bring it still.
    private func rowsClosingWhatWasPurged(in windows: [() -> ViewerWindow?]) -> [CachedRow]? {
        let open = windows.map { window in (window, window()?.sessions ?? []) }
        guard let (rows, read) = try? feed.over(rows) else { return nil }
        guard read == .whole else { return rows }
        for (window, sessions) in open {
            for session in sessions where !MaterialShelf.holds(session, in: rows) { window()?.purged(session) }
        }
        return rows
    }

    /// window opened something: what the Hub purged before may be cited, or on a shelf not read again yet.
    func opened(in window: ViewerWindow) {
        guard feed.read == .whole else { return }
        run { [weak self, weak window] in _ = self?.rowsClosingWhatWasPurged(in: [{ window }]) }
    }

    /// Nothing the windows have open or the shelf offers is of the Hub the user moved to.
    private func hubMoved() {
        update { state in
            shelfReads += 1
            state.shelf = .empty
            state.kept = []
        }
        openWindows().forEach { $0()?.hubMoved() }
    }

    /// Keeps what entry opens offline and fetches it, or lets it go. The keep is on the disk before this returns; the
    /// fetch runs on its own, and a large Blob over a metered network waits for the user's open, which asks.
    public func keep(_ entry: MaterialShelf.Entry, _ on: Bool) throws {
        guard let blob = entry.viewedBlob else { return }
        if on {
            try files.copies.keep(blob)
        } else {
            try files.copies.unkeep(blob)
        }
        keepsWritten { state in
            if on {
                state.kept.insert(blob)
            } else {
                state.kept.remove(blob)
            }
        }
        guard on else { return }
        let files = files
        run {
            _ = try? files.open(blob)
        }
    }

    /// What a window has open of its own.
    public func window() -> ViewerWindow {
        let window = ViewerWindow(shelf: self, rows: rows, files: files, run: run)
        lock.lock()
        windows.removeAll { $0() == nil }
        windows.append { [weak window] in window }
        lock.unlock()
        return window
    }

    /// "내려받은 자료 지우기": every copy fetched from the Hub, the kept ones too, and what save sheets left; not the copies
    /// of the PDFs written on or open, nor what a save sheet of any window still saves from. A fetch running now ends as cleared.
    public func clear() {
        clearCopies()
        // Listed first: a copy made since is marked before its folder is there.
        let left = (try? FileManager.default.contentsOfDirectory(at: exports, includingPropertiesForKeys: nil)) ?? []
        let saving = latest(\.saving)
        for folder in left where !saving.contains(folder.lastPathComponent) { try? FileManager.default.removeItem(at: folder) }
        keepsWritten { state in
            state.kept = []
            state.clears += 1
        }
    }

    /// A copy of file under name for the save sheet, sharing its bytes; file itself when name is no file name.
    public func exportCopy(of file: URL, name: String?) -> URL {
        guard let name, !name.isEmpty, name != ".", name != "..", !name.contains("/") else { return file }
        let id = UUID().uuidString
        let folder = exports.appending(path: id, directoryHint: .isDirectory)
        let named = folder.appending(path: name, directoryHint: .notDirectory)
        lock.lock()
        saving.insert(id)
        lock.unlock()
        do {
            try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
            try FileManager.default.linkItem(at: file, to: named)
            return named
        } catch {
            end(folder)
            return file
        }
    }

    /// The save sheet ended, saved or cancelled: the copy made for it goes.
    public func exported(_ copy: URL) {
        let folder = copy.deletingLastPathComponent()
        guard folder.deletingLastPathComponent().standardizedFileURL.path == exports.standardizedFileURL.path else { return }
        end(folder)
    }

    private func end(_ folder: URL) {
        try? FileManager.default.removeItem(at: folder)
        lock.lock()
        saving.remove(folder.lastPathComponent)
        lock.unlock()
    }

    private func bump(_ reads: ReferenceWritableKeyPath<ShelfModel, Int>) -> Int {
        lock.lock()
        defer { lock.unlock() }
        self[keyPath: reads] += 1
        return self[keyPath: reads]
    }

    private func latest<Value>(_ kept: KeyPath<ShelfModel, Value>) -> Value {
        lock.lock()
        defer { lock.unlock() }
        return self[keyPath: kept]
    }

    private func update(_ change: (inout State) -> Void) {
        update(if: { true }, change)
    }

    /// Writes change into the state, unless isLatest, asked under the lock, says the work writing is no longer the
    /// latest; returns whether it wrote.
    @discardableResult
    private func update(if isLatest: () -> Bool, _ change: (inout State) -> Void) -> Bool {
        lock.lock()
        guard isLatest() else {
            lock.unlock()
            return false
        }
        change(&current)
        let now = current
        let changed = changed
        lock.unlock()
        changed?(now)
        return true
    }

    /// Writes into the state what the user's clear or keep did to the keeps on the disk, counted with it.
    private func keepsWritten(_ change: (inout State) -> Void) {
        update { state in
            keepWrites += 1
            change(&state)
        }
    }
}
