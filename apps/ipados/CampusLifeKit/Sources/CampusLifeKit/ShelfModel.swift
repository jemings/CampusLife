import Foundation
import Wire

/// What "Hub의 자료" holds besides the open: the shelf read from the cache, the files kept offline, the text of the
/// file open, and the copies handed to the system's save sheet. Nothing here waits behind anything else: the user's
/// clear runs on the caller's thread at once, even while a kept file is fetched or a pass holds the store (#16,
/// orchestrator decision 2026-12-14), and reads and fetches each go to run on their own.
public final class ShelfModel: @unchecked Sendable {
    /// The text of an extraction, as the text pane shows it.
    public enum Reading: Sendable, Hashable {
        case none
        case reading
        /// The Hub has no extraction of this file yet.
        case missing
        /// The extraction did not open, or is not text this build reads.
        case unreadable
        case read(ExtractionText)
    }

    public struct State: Sendable, Hashable {
        public var shelf = MaterialShelf.Shelf.empty
        /// The Blobs of shelf entries kept offline.
        public var kept: Set<String> = []
        public var text = Reading.none
        /// How many clears ran, so the screen can say so after each.
        public var clears = 0
    }

    /// Called with each new state, on the thread that changed it.
    public var changed: (@Sendable (State) -> Void)?

    private let rows: @Sendable () throws -> [CachedRow]
    private let keptBlobs: @Sendable () -> Set<String>
    private let files: MaterialFiles
    private let exports: URL
    private let run: (@escaping @Sendable () -> Void) -> Void
    private let lock = NSRecursiveLock()
    private var current = State()
    /// Which read of the shelf and of the text is the latest: an earlier one that ends later shows nothing.
    private var shelfReads = 0
    private var textReads = 0

    /// rows reads the cache, waiting for a pass that holds it; exports is the folder the save sheet's copies go in, and
    /// what a sheet left there when the app quit goes now; run starts work off the caller's thread, none of it waiting
    /// for another; keptBlobs reads which Blobs the user keeps offline, by default from the copies of files.
    public init(
        rows: @escaping @Sendable () throws -> [CachedRow], files: MaterialFiles, exports: URL,
        run: @escaping (@escaping @Sendable () -> Void) -> Void, keptBlobs: (@Sendable () -> Set<String>)? = nil
    ) {
        self.rows = rows
        let copies = files.copies
        self.keptBlobs = keptBlobs ?? { copies.keptBlobs() }
        self.files = files
        self.exports = exports
        self.run = run
        try? FileManager.default.removeItem(at: exports)
    }

    public var state: State {
        lock.lock()
        defer { lock.unlock() }
        return current
    }

    /// Reads the shelf from the cache again, as after a pass.
    public func reload() {
        let mine = bump(\.shelfReads)
        let rows = rows
        let keptBlobs = keptBlobs
        run { [self] in
            let shelf = MaterialShelf.of((try? rows()) ?? [])
            let entries = shelf.courses.flatMap(\.entries) + shelf.unfiled
            // The keeps are read under the lock clear and keep write the state under, so neither's result is undone.
            update(if: \.shelfReads, is: mine) { state in
                state.shelf = shelf
                state.kept = keptBlobs().intersection(entries.compactMap(\.viewedBlob))
            }
        }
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
        update { state in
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

    /// "내려받은 자료 지우기": every copy fetched from the Hub, the kept ones too, and the copies saved elsewhere. A fetch
    /// running now ends as cleared.
    public func clear() {
        files.clear()
        try? FileManager.default.removeItem(at: exports)
        update { state in
            state.kept = []
            state.clears += 1
        }
    }

    /// Reads the current extraction of blob, fetching it when no copy is here; a large one over a metered network is
    /// not fetched for this.
    public func readText(of blob: String) {
        let mine = bump(\.textReads)
        update { $0.text = .reading }
        let rows = rows
        let files = files
        run { [self] in
            let read: Reading
            if let content = MaterialShelf.extraction(of: blob, in: (try? rows()) ?? []) {
                if case .ready(let file)? = try? files.open(content), let text = try? ExtractionText.read(file) {
                    read = .read(text)
                } else {
                    read = .unreadable
                }
            } else {
                read = .missing
            }
            update(if: \.textReads, is: mine) { $0.text = read }
        }
    }

    /// The file closed: a read still running shows nothing.
    public func dropText() {
        _ = bump(\.textReads)
        update { $0.text = .none }
    }

    /// A copy of file under name for the save sheet, sharing its bytes; file itself when name is no file name.
    public func exportCopy(of file: URL, name: String?) -> URL {
        guard let name, !name.isEmpty, name != ".", name != "..", !name.contains("/") else { return file }
        let folder = exports.appending(path: UUID().uuidString, directoryHint: .isDirectory)
        let named = folder.appending(path: name, directoryHint: .notDirectory)
        do {
            try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
            try FileManager.default.linkItem(at: file, to: named)
            return named
        } catch {
            try? FileManager.default.removeItem(at: folder)
            return file
        }
    }

    /// The save sheet ended, saved or cancelled: the copy made for it goes.
    public func exported(_ copy: URL) {
        let folder = copy.deletingLastPathComponent()
        guard folder.deletingLastPathComponent().standardizedFileURL.path == exports.standardizedFileURL.path else { return }
        try? FileManager.default.removeItem(at: folder)
    }

    private func bump(_ reads: ReferenceWritableKeyPath<ShelfModel, Int>) -> Int {
        lock.lock()
        defer { lock.unlock() }
        self[keyPath: reads] += 1
        return self[keyPath: reads]
    }

    private func update(if reads: ReferenceWritableKeyPath<ShelfModel, Int>? = nil, is mine: Int = 0, _ change: (inout State) -> Void) {
        lock.lock()
        if let reads, self[keyPath: reads] != mine {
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
