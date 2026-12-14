import Foundation
import Wire

@testable import CampusLifeKit

/// A value a test changes while what it made reads it, from any thread.
final class Box<Value>: @unchecked Sendable {
    private let lock = NSLock()
    private var held: Value

    init(_ value: Value) {
        held = value
    }

    var value: Value {
        get {
            lock.lock()
            defer { lock.unlock() }
            return held
        }
        set {
            lock.lock()
            held = newValue
            lock.unlock()
        }
    }
}

/// A body that gives bytes, at most each at a time, then throws as a connection cut on the way does.
final class CutAfter: BodyReader {
    private var rest: Data
    private let each: Int

    init(_ bytes: Data, each: Int = Int.max) {
        rest = bytes
        self.each = each
    }

    func read(max: Int) throws -> Data {
        guard !rest.isEmpty else { throw FakeHub.ConnectionCut() }
        let taken = rest.prefix(min(max, each))
        rest = rest.dropFirst(taken.count)
        return Data(taken)
    }
}

/// A body that gives bytes each at a time and runs before(n) before its nth read, from 0.
final class Paced: BodyReader {
    private var rest: Data
    private let each: Int
    private let before: (Int) -> Void
    private var reads = 0

    init(_ bytes: Data, each: Int, before: @escaping (Int) -> Void) {
        rest = bytes
        self.each = each
        self.before = before
    }

    func read(max: Int) throws -> Data {
        before(reads)
        reads += 1
        let taken = rest.prefix(min(max, each))
        rest = rest.dropFirst(taken.count)
        return Data(taken)
    }
}

/// Copies of Blobs fetched from a FakeHub into a folder of their own, with the originals beside them.
final class MaterialRig: @unchecked Sendable {
    static let url = URL(string: "http://hub.test/")!

    let hub = FakeHub()
    let root: URL
    let originals: BlobFiles
    let copiesDir: URL
    let clock = Box<Int64>(1_772_413_200_000)
    let room = Box<Int64>(Int64.max)
    let paired = Box(true)
    let metered = Box(false)
    let slides = Data(String(repeating: "슬라이드 4주차: 트리와 순회", count: 40).utf8)
    let sha: String

    init() throws {
        root = FileManager.default.temporaryDirectory.appending(path: "materials-\(UUID().uuidString)", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        originals = BlobFiles(directory: root.appending(path: "blobs", directoryHint: .isDirectory))
        copiesDir = root.appending(path: "hub-copies", directoryHint: .isDirectory)
        sha = FakeHub.digest(slides)
        hub.stored[sha] = slides
    }

    deinit {
        try? FileManager.default.removeItem(at: root)
    }

    func copies(mostBytes: Int64 = HubCopies.mostBytes) -> HubCopies {
        let clock = clock
        let room = room
        return HubCopies(directory: copiesDir, now: { clock.value }, mostBytes: mostBytes, room: { room.value })
    }

    func client(_ of: FakeHub? = nil, hubID: String = FakeHub.hubID) -> HubClient {
        HubClient(base: Self.url, hubID: hubID, token: FakeHub.token, transport: of ?? hub)
    }

    func materials(
        _ copies: HubCopies? = nil, largeBytes: Int64 = MaterialFiles.largeBytes, hub other: FakeHub? = nil,
        append: @escaping @Sendable (FileHandle, Data) throws -> Void = { try $0.write(contentsOf: $1) }
    ) -> MaterialFiles {
        let client = client(other)
        let paired = paired
        let metered = metered
        return MaterialFiles(
            originals: originals, copies: copies ?? self.copies(), hub: { paired.value ? client : nil },
            metered: { metered.value }, largeBytes: largeBytes, append: append
        )
    }

    /// Every step an open went through, its end last.
    func opened(_ materials: MaterialFiles, _ sha256: String? = nil, large: Bool = false) throws -> [MaterialFiles.Opened] {
        var steps: [MaterialFiles.Opened] = []
        let end = try materials.open(sha256 ?? sha, large: large, progress: { steps.append($0) })
        return steps + [end]
    }

    func downloads(_ sha256: String? = nil) -> [FakeHub.Asked] {
        hub.asked("GET", "/v1/blobs/\(sha256 ?? sha)")
    }

    func part(_ sha256: String? = nil) -> URL {
        copiesDir.appending(path: "\(sha256 ?? sha).part", directoryHint: .notDirectory)
    }

    func copy(_ sha256: String? = nil) -> URL {
        copiesDir.appending(path: sha256 ?? sha, directoryHint: .notDirectory)
    }

    func exists(_ file: URL) -> Bool {
        FileManager.default.fileExists(atPath: file.path)
    }

    func size(_ file: URL) -> Int64 {
        guard let attributes = try? FileManager.default.attributesOfItem(atPath: file.path) else { return -1 }
        if let size = attributes[.size] as? UInt64 { return Int64(size) }
        if let size = attributes[.size] as? Int { return Int64(size) }
        return (attributes[.size] as? NSNumber)?.int64Value ?? -1
    }

    /// The files in the copies' folder, by name.
    func names() -> Set<String> {
        Set((try? FileManager.default.contentsOfDirectory(atPath: copiesDir.path)) ?? [])
    }

    /// A Blob of size bytes the Hub holds, each Blob's bytes its own; returns its sha256.
    func stored(_ text: String, size: Int) -> String {
        var bytes = Data(text.utf8)
        while bytes.count < size {
            bytes.append(contentsOf: Data(text.utf8))
        }
        bytes = bytes.prefix(size)
        let sha256 = FakeHub.digest(bytes)
        hub.stored[sha256] = bytes
        return sha256
    }

    func advance(_ milliseconds: Int64 = 1_000) {
        clock.value += milliseconds
    }

    /// The bytes the copies' folder holds now.
    func bytesHere() -> Int64 {
        names().reduce(0) { $0 + size(copiesDir.appending(path: $1)) }
    }

    /// A head of the paired Hub for a body of length bytes.
    func head(_ status: Int = 200, length: Int, range: String? = nil) -> HubResponse {
        var headers = ["CampusLife-Hub-Id": hub.hubID, "Content-Length": String(length)]
        headers["Content-Range"] = range
        return HubResponse(status: status, headers: headers)
    }
}
