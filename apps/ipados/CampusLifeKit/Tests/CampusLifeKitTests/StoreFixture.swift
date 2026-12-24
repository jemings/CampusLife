import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// A clock the test moves by hand.
final class MovingClock: @unchecked Sendable {
    var now: Instant

    init(_ text: String) throws {
        now = try Instant(parsing: text)
    }

    func advance(days: Int64 = 0, milliseconds: Int64 = 0) throws {
        now = try Instant(millisecondsSinceEpoch: now.millisecondsSinceEpoch + days * 86_400_000 + milliseconds)
    }
}

/// A store on a file in its own temporary directory, with every seam over it.
final class StoreFixture {
    static let hubID = "8a1d6f0e-3c2b-4e5f-9a7b-1c2d3e4f5a6b"
    static let epoch = "0d9c8b7a-6f5e-4d3c-8b2a-1f0e9d8c7b6a"
    static let epoch2 = "1e2d3c4b-5a69-4788-9a0b-c1d2e3f4a5b6"
    static let deviceID = "5b0d6d0e-2f4c-4a6e-9c5a-0a1b2c3d4e01"
    static let otherHubID = "9f8e7d6c-5b4a-4392-8170-6f5e4d3c2b1a"
    static let abc = "abc"
    static let abcSHA = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    static let nist448 = "abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq"
    static let nist448SHA = "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1"

    let root: URL
    let clock: MovingClock
    let files: BlobFiles
    let copies: HubCopies
    private(set) var db: StoreDatabase
    private(set) var captures: CaptureOutbox
    private(set) var items: UserData
    private(set) var sync: SyncStore

    init(clock: String = "2026-03-02T01:00:00.123Z", under directory: URL = FileManager.default.temporaryDirectory) throws {
        root = directory.appending(path: "store-\(UUID().uuidString)", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        self.clock = try MovingClock(clock)
        files = BlobFiles(directory: root.appending(path: "blobs", directoryHint: .isDirectory))
        let moving = self.clock
        copies = HubCopies(directory: root.appending(path: "hub-copies", directoryHint: .isDirectory), now: { moving.now.millisecondsSinceEpoch })
        let opened = try Self.open(root: root, files: files, copies: copies, clock: self.clock)
        db = opened.0
        captures = opened.1
        items = opened.2
        sync = opened.3
    }

    deinit {
        try? FileManager.default.removeItem(at: root)
    }

    /// Opens the store again on the same file, as a new process would after the old one died.
    func reopen() throws {
        let opened = try Self.open(root: root, files: files, copies: copies, clock: clock)
        db = opened.0
        captures = opened.1
        items = opened.2
        sync = opened.3
    }

    /// The database file gone, as one lost or removed as corrupt, and the Blob files left.
    func loseDatabase() throws {
        try FileManager.default.removeItem(at: root.appending(path: "store.db"))
    }

    private static func open(
        root: URL, files: BlobFiles, copies: HubCopies, clock: MovingClock
    ) throws -> (StoreDatabase, CaptureOutbox, UserData, SyncStore) {
        let db = try StoreDatabase(path: root.appending(path: "store.db").path, creating: files.keepUnnamed)
        let now = { clock.now }
        return (db, CaptureOutbox(db: db, files: files, now: now), UserData(db: db), SyncStore(db: db, files: files, copies: copies, deviceID: { deviceID }, now: now))
    }

    /// Handwriting as this Device writes it, with no pass that holds the store.
    var ink: Handwriting { Handwriting(db: db, files: files, copies: copies, deviceID: { Self.deviceID }) }

    static let photo = CaptureOutbox.NewFile(role: .photo, cloudPolicy: .localOnly, declaredMime: "image/jpeg")

    func course(_ title: String) -> ItemData {
        ItemData(kind: .course, title: title, fields: [:])
    }

    /// Creates an Item and returns the mutation_id of its create.
    func create(_ title: String) throws -> String {
        let id = try items.create(course(title))
        return try #require(try db.overlay(entity: "item", entityID: id).first).mutationID
    }

    func sealedCapture(_ content: String) throws -> String {
        let id = try captures.open(origin: Origin(type: .camera))
        _ = try captures.addFile(captureID: id, source: InputStream(data: Data(content.utf8)), file: Self.photo)
        try captures.seal(captureID: id)
        return id
    }

    func commitOf(_ captureID: String) throws -> String {
        let rows = try db.outboxRows(in: TransferState.allCases).filter { $0.entityID == captureID }
        return try #require(rows.count == 1 ? rows.first : nil).mutationID
    }

    func state(of mutationID: String) throws -> TransferState? {
        try db.outbox(mutationID: mutationID).map { try TransferState.of($0.state) }
    }

    func storeBlob(_ sha256: String) throws {
        try sync.onUpload(sha256: sha256, event: .sessionOpened)
        try sync.onUpload(sha256: sha256, event: .hubHasBlob)
    }

    func batch() throws -> [String] {
        try sync.nextBatch().map(\.mutationID)
    }

    func answer(_ mutationID: String, _ outcome: MutationOutcome) throws {
        #expect(try batch().contains(mutationID))
        let reason: RejectReason? = outcome == .rejected ? .schema : nil
        try sync.onResults([MutationResult(mutationID: mutationID, result: outcome, reason: reason)])
    }

    func retry(_ mutationID: String, missing: [String]) throws {
        try sync.onResults([MutationResult(mutationID: mutationID, result: .retry, missingBlobs: missing)])
    }

    func lastPage(cursor: Int64, _ changes: [Change] = []) -> ChangesPage {
        ChangesPage(hubID: Self.hubID, epoch: Self.epoch, changes: changes, nextSince: cursor, hasMore: false)
    }

    func deleteBlobFile(_ sha256: String) throws {
        try FileManager.default.removeItem(at: files.file(sha256))
    }
}

extension SyncStore {
    /// A page built in a test, applied as the text its encoding gives.
    func applyPage(_ page: ChangesPage) throws {
        try applyPage(try ReceivedPage(try WireJSON.encode(page)))
    }
}
