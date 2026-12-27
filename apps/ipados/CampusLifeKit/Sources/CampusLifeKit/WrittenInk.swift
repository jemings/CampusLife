import Foundation
import Wire
#if canImport(Darwin)
import Darwin
#else
import Glibc
#endif

/// The handwriting that is not in the Outbox yet: each save and adopt is first a folder of its own beside the Blob files,
/// with its drawing, its strokes and a note of what they are. It is written whole and synced without the store, whose
/// connection a pass holds while it waits for the Hub, and InkQueue takes it into the Outbox at the next hold of the store.
///
/// Nothing but InkQueue deletes one: the cleanups list Blob files by their sha256 and see no folder, and the PDFs the notes
/// name are held through targets.
final class WrittenInk: @unchecked Sendable {
    struct Note: Codable, Hashable {
        /// The user's save, or beside an adopt the copy as seen.
        let save: SaveLayer
        let adopt: AdoptLayer?
        /// Of its files, by sha256.
        let sizes: [String: Int64]
        /// The Device this one was paired as when it was written.
        let deviceID: String?
        /// Of an adopt: the base epoch of the store whose page showed the original.
        let epoch: String?
        /// Written for a Hub the user had moved away from: it goes to none until the user saves it again. nil in a note of an
        /// app that did not tell.
        let isOfHubLeft: Bool?

        /// The Mutation the user's act became.
        var mutationID: String { adopt?.mutationID ?? save.mutationID }
        var page: InkPage { InkPage(save.layer) }
        /// Where the canvas went on, and nil for the first save of a layer and for an adopt.
        var canvas: Handwriting.Canvas? {
            adopt == nil ? save.baseStrokes.map { Handwriting.Canvas(layerID: save.layer.id, strokes: $0) } : nil
        }
    }

    struct Entry {
        let folder: URL
        let note: Note
    }

    private let directory: URL
    private let lock = NSRecursiveLock()
    /// The number of the last folder; guarded by lock.
    private var last: Int64 = 0
    /// How many pages show each PDF now; guarded by lock.
    private var showing: [String: Int] = [:]
    /// How many canvases may still hand something over on each page, or left what is not saved yet; guarded by lock.
    private var writing: [InkPage: Int] = [:]
    /// How many times this process moved to another Hub; guarded by lock.
    private var moves = 0

    init(directory: URL) {
        self.directory = directory
    }

    /// Runs body while nothing is written or taken. The gate of the store is taken before this and never within it.
    func locked<T>(_ body: () throws -> T) rethrows -> T {
        lock.lock()
        defer { lock.unlock() }
        return try body()
    }

    /// Keeps note with its files, which are moved; both are on the disk before this returns, or neither.
    func write(_ note: Note, _ files: [BlobFiles.Copy]) throws {
        try locked {
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            last = max(last, try names().compactMap(Self.number).max() ?? 0) + 1
            let folder = directory.appending(path: "\(last)-\(note.mutationID)", directoryHint: .isDirectory)
            let part = directory.appending(path: folder.lastPathComponent + Self.partSuffix, directoryHint: .isDirectory)
            do {
                try FileManager.default.createDirectory(at: part, withIntermediateDirectories: false)
                for file in files {
                    try Self.rename(file.part, to: part.appending(path: file.kept.sha256, directoryHint: .notDirectory))
                }
                let text = part.appending(path: Self.note, directoryHint: .notDirectory)
                try WireJSON.encode(note).write(to: text)
                try Self.sync(text)
                try Self.sync(part)
                try Self.rename(part, to: folder)
                try Self.sync(directory)
                try Self.sync(directory.deletingLastPathComponent())
            } catch {
                for place in [part, folder] { try? FileManager.default.removeItem(at: place) }
                throw error
            }
        }
    }

    /// What waits, in the order it was written. A folder that does not read whole, as on a damaged disk, stays where it is
    /// and is none of them, so it holds up nothing (unreadable).
    func entries() throws -> [Entry] {
        try locked { try waiting().compactMap(read) }
    }

    /// How many folders wait that do not read whole.
    func unreadable() throws -> Int {
        try locked { try waiting().filter { read($0) == nil }.count }
    }

    private func waiting() throws -> [String] {
        try names().compactMap { name in Self.number(name).map { ($0, name) } }.sorted { $0.0 < $1.0 }.map(\.1)
    }

    private func read(_ name: String) -> Entry? {
        let folder = directory.appending(path: name, directoryHint: .isDirectory)
        guard let text = try? Data(contentsOf: folder.appending(path: Self.note)),
              let note = try? WireJSON.decode(Note.self, from: text)
        else { return nil }
        let entry = Entry(folder: folder, note: note)
        return note.sizes.keys.allSatisfy { Self.isThere(file($0, of: entry)) } ? entry : nil
    }

    /// The PDFs written on: they stay here as those of the saves in the Outbox do.
    func targets() throws -> Set<String> {
        Set(try entries().map(\.note.page.target))
    }

    /// The PDFs that no deletion may take now: those written on, and those a page shows, as it may be written on any moment.
    func held() throws -> Set<String> {
        try locked { try targets().union(showing.keys) }
    }

    func opened(_ target: String) {
        locked { showing[target, default: 0] += 1 }
    }

    func closed(_ target: String) {
        locked { showing[target] = showing[target].flatMap { $0 > 1 ? $0 - 1 : nil } }
    }

    /// Returns the moves so far: what is written by it is for the Hub of that time.
    func began(_ page: InkPage) -> Int {
        locked {
            writing[page, default: 0] += 1
            return moves
        }
    }

    /// Runs move, which gives the store to another Hub, while nothing is written: every note is of the one or the other.
    func moving(_ move: () throws -> Void) rethrows {
        try locked {
            try move()
            moves += 1
        }
    }

    func isOfHubLeft(_ began: Int) -> Bool {
        locked { began != moves }
    }

    func ended(_ page: InkPage) {
        locked { writing[page] = writing[page].flatMap { $0 > 1 ? $0 - 1 : nil } }
    }

    func isWritten(on page: InkPage) -> Bool {
        locked { writing[page] != nil }
    }

    /// The file of a drawing or strokes that waits.
    func file(_ sha256: String) -> URL? {
        locked {
            (try? entries())?.map { file(sha256, of: $0) }.first(where: Self.isThere)
        }
    }

    func file(_ sha256: String, of entry: Entry) -> URL {
        entry.folder.appending(path: sha256, directoryHint: .notDirectory)
    }

    /// Deletes what InkQueue took. It is gone from the disk before the next one is taken.
    func remove(_ entry: Entry) throws {
        try locked {
            let part = directory.appending(path: entry.folder.lastPathComponent + Self.partSuffix, directoryHint: .isDirectory)
            try Self.rename(entry.folder, to: part)
            try Self.sync(directory)
            try? FileManager.default.removeItem(at: part)
        }
    }

    /// Deletes what a process left half written or half deleted, as the app starts.
    func dropParts() throws {
        try locked {
            for name in try names() where name.hasSuffix(Self.partSuffix) {
                try FileManager.default.removeItem(at: directory.appending(path: name, directoryHint: .isDirectory))
            }
        }
    }

    private static let note = "note.json"
    private static let partSuffix = ".part"

    private func names() throws -> [String] {
        guard FileManager.default.fileExists(atPath: directory.path) else { return [] }
        return try FileManager.default.contentsOfDirectory(atPath: directory.path)
    }

    private static func isThere(_ file: URL) -> Bool {
        FileManager.default.fileExists(atPath: file.path)
    }

    private static func number(_ name: String) -> Int64? {
        name.hasSuffix(partSuffix) ? nil : name.split(separator: "-").first.flatMap { Int64($0) }
    }

    private static func rename(_ from: URL, to place: URL) throws {
        guard Self.move(from.path, place.path) == 0 else {
            throw StoreError.refused("cannot move \(from.path) into place: errno \(errno)")
        }
    }

    private static func move(_ from: String, _ to: String) -> Int32 {
        #if canImport(Darwin)
        Darwin.rename(from, to)
        #else
        Glibc.rename(from, to)
        #endif
    }

    private static func sync(_ place: URL) throws {
        let descriptor = open(place.path, O_RDONLY)
        guard descriptor >= 0 else { throw StoreError.refused("cannot open \(place.path): errno \(errno)") }
        defer { close(descriptor) }
        guard fsync(descriptor) == 0 else { throw StoreError.refused("cannot sync \(place.path): errno \(errno)") }
    }
}
