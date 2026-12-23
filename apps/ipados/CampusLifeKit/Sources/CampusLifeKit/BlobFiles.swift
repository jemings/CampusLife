import Foundation
import Wire
#if canImport(Darwin)
import Darwin
#else
import Glibc
#endif

/// A copy that is there but cannot be read or deleted for now, as one without permission; it is kept for a later try.
public struct BlobFileFailure: Error, Sendable, Hashable {
    public let sha256: String
    public let reason: String
}

/// The Blob files this device keeps, one file per sha256.
public struct BlobFiles: Sendable {
    public struct Kept: Sendable, Hashable {
        public let sha256: String
        public let size: Int64
    }

    public let directory: URL
    /// The handwriting not in the Outbox yet, on the same volume.
    let written: WrittenInk
    /// Deletes a file; a test sees here when a copy goes.
    private let remove: @Sendable (URL) throws -> Void

    public init(directory: URL) {
        self.init(directory: directory) { try FileManager.default.removeItem(at: $0) }
    }

    init(directory: URL, remove: @escaping @Sendable (URL) throws -> Void) {
        self.directory = directory
        self.remove = remove
        written = WrittenInk(directory: directory.appending(path: "written", directoryHint: .isDirectory))
    }

    /// A file copied in and hashed, not yet in place under its sha256.
    public struct Copy: Sendable {
        let part: URL
        public let kept: Kept
    }

    /// Deletes the copies a process left half way (incoming-*.part), as the app starts and before anything copies.
    /// Handwriting written whole stays for the next pass or write.
    public func dropParts() throws {
        guard FileManager.default.fileExists(atPath: directory.path) else { return }
        try written.dropParts()
        for name in try FileManager.default.contentsOfDirectory(atPath: directory.path)
        where name.hasPrefix(Self.partPrefix) && name.hasSuffix(Self.partSuffix) {
            try FileManager.default.removeItem(at: directory.appending(path: name, directoryHint: .notDirectory))
        }
    }

    public func file(_ sha256: String) -> URL {
        directory.appending(path: sha256, directoryHint: .notDirectory)
    }

    public func has(_ sha256: String) -> Bool {
        var isDirectory: ObjCBool = false
        return FileManager.default.fileExists(atPath: file(sha256).path, isDirectory: &isDirectory) && !isDirectory.boolValue
    }

    /// The sha256 of every copy here; one still being copied in has none yet.
    func stored() throws -> Set<String> {
        guard FileManager.default.fileExists(atPath: directory.path) else { return [] }
        return Set(try FileManager.default.contentsOfDirectory(atPath: directory.path).filter { isSHA256($0) && has($0) })
    }

    /// Notes every copy here as one that stays though no row names it: a database made anew has lost the rows that named
    /// them, and they may be on no Hub. A copy noted before is here too unless a cleanup by its rows took it, so the note
    /// is written whole each time.
    public func keepUnnamed() throws {
        let names = try stored()
        if names.isEmpty { return }
        let note = try copyIn(InputStream(data: Data(names.sorted().map { "\($0)\n" }.joined().utf8)))
        defer { discard(note) }
        try move(note, to: keptUnnamedNote)
        try syncDirectory()
    }

    /// The copies keepUnnamed noted; a note that does not read whole throws.
    func keptUnnamed() throws -> Set<String> {
        guard FileManager.default.fileExists(atPath: keptUnnamedNote.path) else { return [] }
        let names = try String(contentsOf: keptUnnamedNote, encoding: .utf8).split(separator: "\n").map(String.init)
        guard names.allSatisfy(isSHA256) else { throw StoreError.corrupt("\(keptUnnamedNote.path) names what is no sha256") }
        return Set(names)
    }

    public func size(_ sha256: String) -> Int64 {
        Int64((try? file(sha256).resourceValues(forKeys: [.fileSizeKey]))?.fileSize ?? 0)
    }

    /// Copies source in, hashing it on the way, and puts it in place of any copy under the same sha256; the file is
    /// on disk under its sha256 before this returns.
    public func put(_ source: InputStream) throws -> Kept {
        let copy = try copyIn(source)
        defer { discard(copy) }
        try place([copy])
        return copy.kept
    }

    /// Copies source in beside the Blob files, hashing it on the way; nothing names the copy until place puts it in
    /// place. A copy that fails leaves nothing.
    public func copyIn(_ source: InputStream) throws -> Copy {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let part = newPart()
        guard FileManager.default.createFile(atPath: part.path, contents: nil) else {
            throw StoreError.refused("cannot create \(part.path)")
        }
        do {
            let output = try FileHandle(forWritingTo: part)
            var digest = SHA256()
            let size: Int64
            do {
                size = try pump(source, into: &digest) { try output.write(contentsOf: $0) }
                try output.synchronize()
                try output.close()
            } catch {
                try? output.close()
                throw error
            }
            return Copy(part: part, kept: Kept(sha256: digest.hex(), size: size))
        } catch {
            try? FileManager.default.removeItem(at: part)
            throw error
        }
    }

    /// A copy of file that shares its bytes, which nothing writes to; copied where the volume has no hard links.
    func link(_ file: URL, sha256: String, size: Int64) throws -> Copy {
        let copy = Copy(part: newPart(), kept: Kept(sha256: sha256, size: size))
        do {
            try FileManager.default.linkItem(at: file, to: copy.part)
        } catch {
            try FileManager.default.copyItem(at: file, to: copy.part)
        }
        return copy
    }

    private func newPart() -> URL {
        directory.appending(path: "\(Self.partPrefix)\(UUID().uuidString)\(Self.partSuffix)", directoryHint: .notDirectory)
    }

    /// Puts each copy in place of any under the same sha256, durably.
    public func place(_ copies: [Copy]) throws {
        for copy in copies {
            try move(copy, to: file(copy.kept.sha256))
        }
        if !copies.isEmpty {
            try syncDirectory()
        }
    }

    /// Deletes a copy not put in place; one put in place is not there any more.
    public func discard(_ copy: Copy) {
        try? FileManager.default.removeItem(at: copy.part)
    }

    /// Whether the copy of sha256 is here and still holds those bytes; a read that fails throws BlobFileFailure.
    public func verify(_ sha256: String) throws -> Bool {
        guard has(sha256), let source = InputStream(url: file(sha256)) else { return false }
        var digest = SHA256()
        do {
            _ = try pump(source, into: &digest) { _ in }
        } catch {
            throw BlobFileFailure(sha256: sha256, reason: "\(error)")
        }
        return digest.hex() == sha256
    }

    /// Deletes the copy of sha256, if there is one; a delete that fails throws BlobFileFailure.
    public func drop(_ sha256: String) throws {
        guard FileManager.default.fileExists(atPath: file(sha256).path) else { return }
        do {
            try remove(file(sha256))
        } catch {
            throw BlobFileFailure(sha256: sha256, reason: "\(error)")
        }
    }

    private var keptUnnamedNote: URL {
        directory.appending(path: "kept-unnamed", directoryHint: .notDirectory)
    }

    private func move(_ copy: Copy, to place: URL) throws {
        guard rename(copy.part.path, place.path) == 0 else {
            throw StoreError.refused("cannot move \(copy.part.path) into place: errno \(errno)")
        }
    }

    private static let partPrefix = "incoming-"
    private static let partSuffix = ".part"

    private func pump(_ source: InputStream, into digest: inout SHA256, _ write: (Data) throws -> Void) throws -> Int64 {
        source.open()
        defer { source.close() }
        var buffer = [UInt8](repeating: 0, count: 64 * 1024)
        var size: Int64 = 0
        while true {
            let read = source.read(&buffer, maxLength: buffer.count)
            if read < 0 {
                throw source.streamError ?? StoreError.refused("a read of the source failed")
            }
            if read == 0 { return size }
            digest.update(buffer[0..<read])
            try write(Data(buffer[0..<read]))
            size += Int64(read)
        }
    }

    private func syncDirectory() throws {
        let descriptor = open(directory.path, O_RDONLY)
        guard descriptor >= 0 else { throw StoreError.refused("cannot open \(directory.path): errno \(errno)") }
        defer { close(descriptor) }
        guard fsync(descriptor) == 0 else { throw StoreError.refused("cannot sync \(directory.path): errno \(errno)") }
    }
}
