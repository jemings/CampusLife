import Foundation
import Wire
#if canImport(Darwin)
import Darwin
#else
import Glibc
#endif

/// Whether text is a sha256 as the contract writes one: 64 lowercase hex characters, so never a path.
public func isSHA256(_ text: String) -> Bool {
    text.utf8.count == 64 && text.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
}

/// The copies of Blobs fetched from the Hub to be opened (#76 decision 5, as Android's HubCopies), apart from the
/// originals of BlobFiles: only this device's screens read them, and the Hub keeps the Blobs. A file's name is its whole
/// state, so a restart, a cut download, an epoch change or another Hub leaves nothing to mend: `<sha256>` holds bytes
/// that hashed to it, on the disk before the name was; `<sha256>.part` the first bytes of one being fetched; and
/// `<sha256>.keep`, empty, the user's offline keep of that Blob, whether or not its copy is here yet; and `<sha256>.ink`,
/// empty, that a layer.save on its way or kept as sent was written on that PDF (#17).
///
/// mostBytes bounds the copies and parts not kept; of those, the ones opened or written longest ago go first, and go
/// too when the volume has no room for a fetch. A part a Fetch is writing never goes that way. A kept Blob's copy and
/// part count toward no bound and never go to make room (#16 PR7, orchestrator decision 2026-12-07); the last page's
/// prune takes them with their keep once no cached row names the Blob, and the user's clear or a move to another Hub
/// takes them too (decision 2026-12-14). The copy of a PDF with an .ink stays through all of these, a clear too: a
/// restored Hub may ask this device for it, and without it refuses the handwriting. So does one open on a page, which may
/// be written on any moment, until it is closed.
public final class HubCopies: @unchecked Sendable {
    /// What every operation of a taken Fetch throws: a clear, or a prune that dropped its part, came, and the fetch
    /// writes and keeps nothing more.
    public struct Taken: Error {}

    /// What keep and unkeep throw for a Blob name from the Hub that is not a sha256.
    public struct NotSHA256: Error, Sendable, Hashable {
        public let name: String
    }

    /// The most bytes the copies and parts not kept take, 500 MB, as Android's HubCopies.MOST_BYTES. Not measured: how
    /// much an iPad can spare and how often material is opened again is for a real device to find (#115).
    public static let mostBytes: Int64 = 500_000_000

    /// The bytes a fetch leaves free on the volume past what the fetches running still have to write, 200 MB, as
    /// Android's HubCopies.ROOM_MARGIN, so the store and the Outbox can still write. Not measured either (#115).
    public static let roomMargin: Int64 = 200_000_000

    static let part = ".part"
    static let keepMark = ".keep"
    static let inkMark = ".ink"

    /// What the folder knows of a Fetch while it runs.
    private final class Writing {
        var taken = false
        /// The Blob's size, once makeRoom found room for it, until the part is named or the fetch taken.
        var size: Int64?

        func take() {
            taken = true
            size = nil
        }
    }

    public let directory: URL
    private let now: @Sendable () -> Int64
    private let mostBytes: Int64
    private let room: @Sendable () -> Int64
    private let lock = NSRecursiveLock()
    /// The fetches running now, by sha256; guarded by lock.
    private var writing: [String: Writing] = [:]
    private var clearsSoFar: Int64 = 0
    /// How many pages show each PDF now; guarded by lock.
    private var showing: [String: Int] = [:]

    /// now is the time in milliseconds; room, the bytes the folder's volume can still take.
    public init(
        directory: URL, now: @escaping @Sendable () -> Int64, mostBytes: Int64 = HubCopies.mostBytes,
        room: (@Sendable () -> Int64)? = nil
    ) {
        self.directory = directory
        self.now = now
        self.mostBytes = mostBytes
        self.room = room ?? { Self.volumeRoom(directory) }
    }

    /// One fetch of a Blob into its part, from fetching to its end; its caller lets no other fetch of the same Blob run
    /// meanwhile. A clear, or a prune that drops its part, takes it: from then on it holds no room, and check, makeRoom,
    /// writePart and promote throw Taken, so a writer that calls check as it goes writes nothing more.
    public final class Fetch {
        public let sha256: String
        private let copies: HubCopies

        init(sha256: String, copies: HubCopies) {
            self.sha256 = sha256
            self.copies = copies
        }

        public func check() throws {
            try copies.locked { if try state().taken { throw Taken() } }
        }

        /// How many first bytes of the Blob the part holds.
        public func partLength() -> Int64 {
            copies.length(copies.partFile(sha256))
        }

        /// Whether the bytes from from up to the Blob's size fit on the volume with roomMargin left over, past what the
        /// other fetches still have to write. When they do not, files no fetch is writing and the user did not keep go,
        /// those opened or written longest ago first, until they do; when even all of them would not do, none goes.
        public func makeRoom(from: Int64, size: Int64) throws -> Bool {
            try copies.locked {
                let state = try state()
                state.size = nil
                if state.taken { throw Taken() }
                let needed = size - from + HubCopies.roomMargin
                if copies.free() >= needed {
                    state.size = size
                    return true
                }
                let spare = copies.spare(copies.files(), for: sha256)
                if copies.free() + spare.reduce(0, { $0 + $1.bytes }) < needed { return false }
                for file in spare {
                    if copies.free() >= needed { break }
                    copies.delete(file.name)
                }
                let fits = copies.free() >= needed
                if fits { state.size = size }
                return fits
            }
        }

        /// Writes into the part from byte from: what is past from goes first, so the part holds the Blob's first bytes
        /// only. write gets the handle to write to.
        public func writePart<T>(from: Int64, _ write: (FileHandle) throws -> T) throws -> T {
            let handle: FileHandle = try copies.locked {
                if try state().taken { throw Taken() }
                try FileManager.default.createDirectory(at: copies.directory, withIntermediateDirectories: true)
                let part = copies.partFile(sha256)
                if !FileManager.default.fileExists(atPath: part.path) {
                    guard FileManager.default.createFile(atPath: part.path, contents: nil) else {
                        throw CocoaError(.fileWriteUnknown, userInfo: [NSFilePathErrorKey: part.path])
                    }
                }
                return try FileHandle(forWritingTo: part)
            }
            defer { try? handle.close() }
            try handle.truncate(atOffset: UInt64(from))
            try handle.seek(toOffset: UInt64(from))
            return try write(handle)
        }

        public func dropPart() {
            copies.delete(sha256 + HubCopies.part)
        }

        /// Names the part as the copy when its bytes hash to sha256, and returns the copy; drops the part and returns
        /// nil when they hash to something else. Only a clear or a prune removes a part a fetch is writing, so a part
        /// gone meanwhile is the fetch taken. The hash and the sync of the part run outside the folder's lock. Files
        /// past mostBytes then go, never this copy. Throws when the part cannot be read, synced or named.
        public func promote() throws -> URL? {
            try check()
            let part = copies.partFile(sha256)
            guard FileManager.default.fileExists(atPath: part.path) else { throw Taken() }
            let digest: String
            do {
                digest = try HubCopies.digest(of: part)
            } catch {
                if FileManager.default.fileExists(atPath: part.path) { throw error }
                throw Taken()
            }
            guard digest == sha256 else {
                try? FileManager.default.removeItem(at: part)
                return nil
            }
            do {
                let handle = try FileHandle(forWritingTo: part)
                defer { try? handle.close() }
                try handle.synchronize()
            } catch {
                if FileManager.default.fileExists(atPath: part.path) { throw error }
                throw Taken()
            }
            return try copies.locked {
                let state = try state()
                state.size = nil
                if state.taken || !FileManager.default.fileExists(atPath: part.path) { throw Taken() }
                let copy = copies.copyFile(sha256)
                guard rename(part.path, copy.path) == 0 else {
                    throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO)
                }
                try copies.syncDirectory()
                copies.touch(copy)
                copies.trim(opening: sha256)
                return copy
            }
        }

        private func state() throws -> Writing {
            guard let state = copies.writing[sha256] else { throw Taken() }
            return state
        }
    }

    /// Runs fetch on a Fetch of sha256: the folder counts its part as being written until fetch returns.
    public func fetching<T>(_ sha256: String, _ fetch: (Fetch) throws -> T) throws -> T {
        precondition(isSHA256(sha256), "not a sha256: \(sha256)")
        locked {
            precondition(writing[sha256] == nil, "two fetches of \(sha256) at once")
            writing[sha256] = Writing()
        }
        defer { locked { writing[sha256] = nil } }
        return try fetch(Fetch(sha256: sha256, copies: self))
    }

    /// The copy of sha256, marked as opened now; nil when there is none.
    public func copy(_ sha256: String) -> URL? {
        guard isSHA256(sha256) else { return nil }
        return locked {
            let copy = copyFile(sha256)
            guard isFile(copy) else { return nil }
            touch(copy)
            return copy
        }
    }

    /// Drops each copy, part and keep of a Blob not in named, and anything else in the folder; a fetch whose part goes
    /// is taken. A kept copy goes too once no cached row names its Blob: that is how a purge reaches it (#16,
    /// orchestrator decision 2026-12-14).
    public func prune(named: Set<String>) {
        locked {
            for file in files() {
                let sha256 = Self.blobName(file.name)
                if let sha256, named.contains(sha256) { continue }
                delete(file.name)
                if file.name.hasSuffix(Self.part), let sha256 {
                    writing[sha256]?.take()
                }
            }
        }
    }

    /// Whether the folder holds nothing: then a prune has nothing to keep, and the Blobs named need not be read.
    public var isEmpty: Bool {
        locked { files().isEmpty }
    }

    /// How many times clear ran, so what was read from the copies before can be told apart.
    public var clears: Int64 {
        locked { clearsSoFar }
    }

    /// Drops every copy, part and keep but the copies held for handwriting; HeldPDFs.clear says which those are first.
    func clear() {
        locked {
            clearsSoFar += 1
            for state in writing.values {
                state.take()
            }
            let inked = inked()
            for file in files() {
                if let sha256 = Self.blobName(file.name), inked.contains(sha256),
                   !file.name.hasSuffix(Self.part), !file.name.hasSuffix(Self.keepMark) { continue }
                delete(file.name)
            }
        }
    }

    /// Holds the copies of the PDFs in targets, and of no other, for the handwriting on them.
    func hold(only targets: Set<String>) {
        locked {
            for sha256 in marked(Self.inkMark).subtracting(targets) { delete(sha256 + Self.inkMark) }
            for sha256 in targets { try? hold(sha256) }
        }
    }

    /// Holds the copy of the PDF sha256, when it is here, for the handwriting on it. The mark is on the disk before this
    /// returns.
    func hold(_ sha256: String) throws {
        try locked {
            guard holds(sha256), !marked(Self.inkMark).contains(sha256) else { return }
            try mark(sha256, Self.inkMark)
        }
    }

    func opened(_ sha256: String) {
        locked { showing[sha256, default: 0] += 1 }
    }

    func closed(_ sha256: String) {
        locked { showing[sha256] = showing[sha256].flatMap { $0 > 1 ? $0 - 1 : nil } }
    }

    /// Whether the copy of sha256 is here; unlike copy, this does not count as opening it.
    func holds(_ sha256: String) -> Bool {
        isSHA256(sha256) && locked { isFile(copyFile(sha256)) }
    }

    func file(_ sha256: String) -> URL {
        copyFile(sha256)
    }

    func size(_ sha256: String) -> Int64 {
        length(copyFile(sha256))
    }

    /// Whether the copy of sha256 is here and still holds those bytes; one that does not goes.
    func verifyOrDrop(_ sha256: String) throws -> Bool {
        guard holds(sha256) else { return false }
        do {
            if try Self.digest(of: copyFile(sha256)) == sha256 { return true }
        } catch {
            throw BlobFileFailure(sha256: sha256, reason: "\(error)")
        }
        locked { delete(sha256) }
        return false
    }

    /// Whether the volume has less than roomMargin left. After a write, sync or name failed, this tells a full volume
    /// from other failures.
    public func shortOfRoom() -> Bool {
        room() < Self.roomMargin
    }

    /// The user's offline keep of sha256: its copy, here now or fetched later, stays out of the cap and the cleanup for
    /// room while a cached row names the Blob. The keep is on the disk before this returns.
    public func keep(_ sha256: String) throws {
        guard isSHA256(sha256) else { throw NotSHA256(name: sha256) }
        try locked {
            try mark(sha256, Self.keepMark)
        }
    }

    private func mark(_ sha256: String, _ suffix: String) throws {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let mark = directory.appending(path: sha256 + suffix, directoryHint: .notDirectory)
        guard FileManager.default.createFile(atPath: mark.path, contents: nil) else {
            throw CocoaError(.fileWriteUnknown, userInfo: [NSFilePathErrorKey: mark.path])
        }
        try syncDirectory()
    }

    /// Ends the keep of sha256: its copy, if any, goes as any other copy does from now on.
    public func unkeep(_ sha256: String) throws {
        guard isSHA256(sha256) else { throw NotSHA256(name: sha256) }
        try locked {
            let mark = directory.appending(path: sha256 + Self.keepMark, directoryHint: .notDirectory)
            if FileManager.default.fileExists(atPath: mark.path) {
                try FileManager.default.removeItem(at: mark)
            }
        }
    }

    /// The Blobs the user keeps offline now, from one listing of the folder.
    public func keptBlobs() -> Set<String> {
        locked { keptNow() }
    }

    public func isKept(_ sha256: String) -> Bool {
        isSHA256(sha256) && keptBlobs().contains(sha256)
    }

    // MARK: the folder

    struct File {
        let name: String
        let bytes: Int64
        let modified: Date
    }

    func locked<T>(_ body: () throws -> T) rethrows -> T {
        lock.lock()
        defer { lock.unlock() }
        return try body()
    }

    /// The sha256 a file of the folder is of: a copy's name, a part's or a mark's without its suffix.
    static func blobName(_ name: String) -> String? {
        var base = name
        for suffix in [part, keepMark, inkMark] where name.hasSuffix(suffix) {
            base = String(name.dropLast(suffix.count))
        }
        return isSHA256(base) ? base : nil
    }

    private func keptNow() -> Set<String> {
        marked(Self.keepMark)
    }

    /// The PDFs whose copies stay for the handwriting on them, or that may be written on now.
    private func inked() -> Set<String> {
        marked(Self.inkMark).union(showing.keys)
    }

    /// The Blobs that have a file of suffix here.
    private func marked(_ suffix: String) -> Set<String> {
        Set(files().compactMap { $0.name.hasSuffix(suffix) ? Self.blobName($0.name) : nil })
    }

    /// The room left once the fetches running have written the rest of what they made room for.
    private func free() -> Int64 {
        room() - writing.reduce(0) { sum, entry in
            guard let size = entry.value.size else { return sum }
            return sum + max(0, size - length(partFile(entry.key)))
        }
    }

    /// Past mostBytes, the files not kept that may go go, oldest first.
    private func trim(opening sha256: String) {
        let all = files()
        let keeps = keptNow().union(inked())
        var bytes = all.filter { file in Self.blobName(file.name).map { !keeps.contains($0) } ?? true }.reduce(0) { $0 + $1.bytes }
        for file in spare(all, for: sha256) {
            if bytes <= mostBytes { return }
            bytes -= file.bytes
            delete(file.name)
        }
    }

    /// The files that may go to make room for sha256, oldest first: none of its own, none of a kept Blob, no keep, and
    /// no part a fetch is writing.
    private func spare(_ files: [File], for sha256: String) -> [File] {
        let keeps = keptNow().union(inked())
        return files
            .filter { file in
                if file.name.hasSuffix(Self.keepMark) || file.name.hasSuffix(Self.inkMark) { return false }
                guard let blob = Self.blobName(file.name) else { return true }
                if blob == sha256 || keeps.contains(blob) { return false }
                return !(file.name.hasSuffix(Self.part) && writing[blob] != nil)
            }
            .sorted { ($0.modified, $0.name) < ($1.modified, $1.name) }
    }

    private func files() -> [File] {
        let names = (try? FileManager.default.contentsOfDirectory(atPath: directory.path)) ?? []
        return names.compactMap { name in
            let url = directory.appending(path: name, directoryHint: .notDirectory)
            guard let attributes = try? FileManager.default.attributesOfItem(atPath: url.path),
                  attributes[.type] as? FileAttributeType == .typeRegular
            else { return nil }
            return File(name: name, bytes: Self.number(attributes[.size]), modified: attributes[.modificationDate] as? Date ?? .distantPast)
        }
    }

    private func isFile(_ url: URL) -> Bool {
        var isDirectory: ObjCBool = false
        return FileManager.default.fileExists(atPath: url.path, isDirectory: &isDirectory) && !isDirectory.boolValue
    }

    fileprivate func length(_ url: URL) -> Int64 {
        guard let attributes = try? FileManager.default.attributesOfItem(atPath: url.path) else { return 0 }
        return Self.number(attributes[.size])
    }

    private func delete(_ name: String) {
        try? FileManager.default.removeItem(at: directory.appending(path: name, directoryHint: .notDirectory))
    }

    private func touch(_ url: URL) {
        let when = Date(timeIntervalSince1970: TimeInterval(now()) / 1000)
        try? FileManager.default.setAttributes([.modificationDate: when], ofItemAtPath: url.path)
    }

    fileprivate func copyFile(_ sha256: String) -> URL {
        precondition(isSHA256(sha256), "not a sha256: \(sha256)")
        return directory.appending(path: sha256, directoryHint: .notDirectory)
    }

    fileprivate func partFile(_ sha256: String) -> URL {
        precondition(isSHA256(sha256), "not a sha256: \(sha256)")
        return directory.appending(path: sha256 + Self.part, directoryHint: .notDirectory)
    }

    /// Puts the folder's names on the disk, as BlobFiles does after naming its copies.
    fileprivate func syncDirectory() throws {
        let descriptor = open(directory.path, O_RDONLY)
        guard descriptor >= 0 else { throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO) }
        defer { close(descriptor) }
        guard fsync(descriptor) == 0 else { throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO) }
    }

    static func digest(of file: URL) throws -> String {
        let handle = try FileHandle(forReadingFrom: file)
        defer { try? handle.close() }
        var digest = SHA256()
        while let chunk = try handle.read(upToCount: 64 * 1024), !chunk.isEmpty {
            digest.update(chunk)
        }
        return digest.hex()
    }

    private static func number(_ value: Any?) -> Int64 {
        if let value = value as? UInt64 { return Int64(value) }
        if let value = value as? Int64 { return value }
        if let value = value as? Int { return Int64(value) }
        return (value as? NSNumber)?.int64Value ?? 0
    }

    private static func volumeRoom(_ directory: URL) -> Int64 {
        try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        #if canImport(Darwin)
        var fresh = directory
        fresh.removeAllCachedResourceValues()
        if let room = (try? fresh.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey]))?.volumeAvailableCapacityForImportantUsage {
            return room
        }
        #endif
        let attributes = try? FileManager.default.attributesOfFileSystem(forPath: directory.path)
        return number(attributes?[.systemFreeSize])
    }
}
