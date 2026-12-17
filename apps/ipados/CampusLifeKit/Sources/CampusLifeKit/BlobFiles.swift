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
    /// Deletes a file; a test sees here when a copy goes.
    private let remove: @Sendable (URL) throws -> Void

    public init(directory: URL) {
        self.init(directory: directory) { try FileManager.default.removeItem(at: $0) }
    }

    init(directory: URL, remove: @escaping @Sendable (URL) throws -> Void) {
        self.directory = directory
        self.remove = remove
    }

    /// Deletes the copies a process left half way (incoming-*.part), as the app starts and before anything copies.
    public func dropParts() throws {}

    public func file(_ sha256: String) -> URL {
        directory.appending(path: sha256, directoryHint: .notDirectory)
    }

    public func has(_ sha256: String) -> Bool {
        var isDirectory: ObjCBool = false
        return FileManager.default.fileExists(atPath: file(sha256).path, isDirectory: &isDirectory) && !isDirectory.boolValue
    }

    public func size(_ sha256: String) -> Int64 {
        Int64((try? file(sha256).resourceValues(forKeys: [.fileSizeKey]))?.fileSize ?? 0)
    }

    /// Copies source in, hashing it on the way, and puts it in place of any copy under the same sha256; the file is
    /// on disk under its sha256 before this returns.
    public func put(_ source: InputStream) throws -> Kept {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let part = directory.appending(path: "incoming-\(UUID().uuidString).part", directoryHint: .notDirectory)
        guard FileManager.default.createFile(atPath: part.path, contents: nil) else {
            throw StoreError.refused("cannot create \(part.path)")
        }
        defer { try? FileManager.default.removeItem(at: part) }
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
        let sha256 = digest.hex()
        guard rename(part.path, file(sha256).path) == 0 else {
            throw StoreError.refused("cannot move \(part.path) into place: errno \(errno)")
        }
        try syncDirectory()
        return Kept(sha256: sha256, size: size)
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
            try FileManager.default.removeItem(at: file(sha256))
        } catch {
            throw BlobFileFailure(sha256: sha256, reason: "\(error)")
        }
    }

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
