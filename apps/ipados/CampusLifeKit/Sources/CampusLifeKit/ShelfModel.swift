import Foundation
import Wire

/// What "Hub의 자료" holds besides the open: the shelf read from the cache, the files kept offline, the text of the
/// file open, and the copies handed to the system's save sheet. Its lock guards only the state in memory and is never
/// held while the cache or the disk is read, so the state never waits for a reload. The user's keep and clear write the
/// copies folder under that folder's own lock, so of a reload they wait only for its one listing of the copies folder
/// as it reads the keeps. The user's clear runs on the caller's thread, even while a kept file is fetched or a pass
/// holds the store (#16, orchestrator decision 2026-12-14), but waits for handwriting that is being saved or files that are
/// being cleaned up: not to be called on the main thread. Reads and fetches each go to run on their own.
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

    /// The current transcript of the audio segment open (#16 PR8d decision 7).
    public enum TranscriptReading: Sendable, Hashable {
        case none
        case reading
        /// The Hub has no transcript of this segment yet.
        case missing
        /// The transcript did not open, or is no body this build reads.
        case unreadable
        case read(Transcript)
    }

    public struct State: Sendable, Hashable {
        public var shelf = MaterialShelf.Shelf.empty
        /// The Blobs of shelf entries kept offline.
        public var kept: Set<String> = []
        public var text = Reading.none
        public var transcript = TranscriptReading.none
        /// How many clears ran, so the screen can say so after each.
        public var clears = 0
    }

    /// Called with each new state, on the thread that changed it.
    public var changed: (@Sendable (State) -> Void)?

    private let rows: @Sendable () throws -> [CachedRow]
    private let keptBlobs: @Sendable () -> Set<String>
    private let files: MaterialFiles
    private let exports: URL
    private let clearCopies: @Sendable () -> Void
    private let run: (@escaping @Sendable () -> Void) -> Void
    private let lock = NSRecursiveLock()
    private var current = State()
    /// Which read of the shelf and of the text is the latest: an earlier one that ends later shows nothing.
    private var shelfReads = 0
    private var textReads = 0
    private var transcriptReads = 0
    /// How many times the user's clear or keep changed the keeps on the disk: a reload that read the keeps before one
    /// of them reads them again.
    private var keepWrites = 0

    /// rows reads the cache, waiting for a pass that holds it; exports is the folder the save sheet's copies go in, and
    /// what a sheet left there when the app quit goes now; run starts work off the caller's thread, none of it waiting
    /// for another; clearCopies is Handwriting.clearCopies; keptBlobs reads which Blobs the user keeps offline, by default
    /// from the copies of files.
    public init(
        rows: @escaping @Sendable () throws -> [CachedRow], files: MaterialFiles, exports: URL, clearCopies: @escaping @Sendable () -> Void,
        run: @escaping (@escaping @Sendable () -> Void) -> Void, keptBlobs: (@Sendable () -> Set<String>)? = nil
    ) {
        self.rows = rows
        let copies = files.copies
        self.keptBlobs = keptBlobs ?? { copies.keptBlobs() }
        self.files = files
        self.exports = exports
        self.clearCopies = clearCopies
        self.run = run
        try? FileManager.default.removeItem(at: exports)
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
        let rows = rows
        let keptBlobs = keptBlobs
        run { [self] in
            let shelf = MaterialShelf.of((try? rows()) ?? [])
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

    /// "내려받은 자료 지우기": every copy fetched from the Hub, the kept ones too, and the copies saved elsewhere; not those
    /// of the PDFs written on or open. A fetch running now ends as cleared.
    public func clear() {
        clearCopies()
        try? FileManager.default.removeItem(at: exports)
        keepsWritten { state in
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
            update(if: { self.textReads == mine }) { $0.text = read }
        }
    }

    /// Reads the current transcript of the audio segment blob, fetching it when no copy is here.
    public func readTranscript(of blob: String) {
        let mine = bump(\.transcriptReads)
        update { $0.transcript = .reading }
        let rows = rows
        let files = files
        run { [self] in
            let read: TranscriptReading
            if let content = Lectures.transcript(of: blob, in: (try? rows()) ?? []) {
                if case .ready(let file)? = try? files.open(content, large: true), let data = try? Data(contentsOf: file),
                   let body = try? ArtifactBody.read(data) {
                    read = .read(Transcript(body, segment: blob))
                } else {
                    read = .unreadable
                }
            } else {
                read = .missing
            }
            update(if: { self.transcriptReads == mine }) { $0.transcript = read }
        }
    }

    /// The recording closed: a read of its transcript still running shows nothing.
    public func dropTranscript() {
        _ = bump(\.transcriptReads)
        update { $0.transcript = .none }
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

    private func latest(_ count: KeyPath<ShelfModel, Int>) -> Int {
        lock.lock()
        defer { lock.unlock() }
        return self[keyPath: count]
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
