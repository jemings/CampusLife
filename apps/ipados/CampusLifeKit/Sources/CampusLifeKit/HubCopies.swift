import Foundation

/// Whether text is a sha256 as the contract writes one: 64 lowercase hex characters, so never a path.
public func isSHA256(_ text: String) -> Bool {
    text.utf8.count == 64 && text.utf8.allSatisfy { (UInt8(ascii: "0")...UInt8(ascii: "9")).contains($0) || (UInt8(ascii: "a")...UInt8(ascii: "f")).contains($0) }
}

/// The copies of Blobs fetched from the Hub to be opened (#76 decision 5), apart from the originals of BlobFiles.
public final class HubCopies: @unchecked Sendable {
    /// What every operation of a taken Fetch throws: a clear, or a prune that dropped its part, came.
    public struct Taken: Error {}

    /// The most bytes the copies and parts take, 500 MB, as Android's HubCopies.MOST_BYTES.
    public static let mostBytes: Int64 = 500_000_000

    /// The bytes a fetch leaves free on the volume, 200 MB, as Android's HubCopies.ROOM_MARGIN.
    public static let roomMargin: Int64 = 200_000_000

    public let directory: URL

    public init(
        directory: URL, now: @escaping @Sendable () -> Int64, mostBytes: Int64 = HubCopies.mostBytes,
        room: (@Sendable () -> Int64)? = nil
    ) {
        self.directory = directory
    }

    /// One fetch of a Blob into its part.
    public final class Fetch {
        public let sha256: String

        init(sha256: String) {
            self.sha256 = sha256
        }

        public func check() throws {
            throw Unimplemented()
        }

        public func partLength() -> Int64 {
            0
        }

        public func makeRoom(from: Int64, size: Int64) throws -> Bool {
            throw Unimplemented()
        }

        public func writePart<T>(from: Int64, _ write: (FileHandle) throws -> T) throws -> T {
            throw Unimplemented()
        }

        public func dropPart() {}

        public func promote() throws -> URL? {
            throw Unimplemented()
        }
    }

    public func fetching<T>(_ sha256: String, _ fetch: (Fetch) throws -> T) throws -> T {
        throw Unimplemented()
    }

    public func copy(_ sha256: String) -> URL? {
        nil
    }

    public func prune(named: () throws -> Set<String>) throws {}

    public private(set) var clears: Int64 = 0

    public func clear() {}

    public func shortOfRoom() -> Bool {
        false
    }

    public func keep(_ sha256: String) throws {
        throw Unimplemented()
    }

    public func unkeep(_ sha256: String) throws {
        throw Unimplemented()
    }

    public func isKept(_ sha256: String) -> Bool {
        false
    }
}
