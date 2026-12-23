import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// A Capture made in one step (#16 PR6 P9), the capture screen's list and the discard of a refused capture.commit
/// (P12, P13), case for case with Android's CaptureTransferTest where it has the case.
final class CaptureImportTests {
    typealias F = StoreFixture

    /// A gate that says whether it is held, and what the store held as it was taken and let go.
    final class Gate: StoreGate, @unchecked Sendable {
        private(set) var holding = false
        private(set) var taken = 0
        var entered: (() throws -> Void)?
        var leaving: (() throws -> Void)?

        func betweenPasses<T>(_ body: () throws -> T) throws -> T {
            #expect(!holding, "the gate is taken again while held")
            holding = true
            taken += 1
            defer { holding = false }
            try entered?()
            let result = try body()
            try leaving?()
            return result
        }
    }

    final class Count: @unchecked Sendable {
        var value = 0
    }

    let store: StoreFixture
    let gate = Gate()
    let wrote = Count()
    let captures: CaptureOutbox

    init() throws {
        let store = try StoreFixture()
        try store.sync.knowHub(hubID: F.hubID, epoch: F.epoch)
        self.store = store
        let clock = store.clock
        let wrote = self.wrote
        captures = CaptureOutbox(db: store.db, files: store.files, now: { clock.now }, gate: gate, wrote: { wrote.value += 1 })
    }

    static func file(_ content: String, name: String? = nil, role: AttachmentRole = .file) -> CaptureOutbox.Incoming {
        .bytes(Data(content.utf8), role: role, filename: name, declaredMime: nil)
    }

    // MARK: one step

    @Test func aCaptureMadeInOneStepIsSealedWithItsFilesInOrderAndGoesOutOnceItsBlobsAreStored() throws {
        let session = "4b7e3f0a-2c1d-4e5f-8a9b-0c1d2e3f4a5b"
        let link = CaptureLink(type: .about, to: "item:\(session)")
        let id = try captures.capture(
            origin: Origin(type: .share, app: "com.example.mail"),
            files: [Self.file(F.nist448, name: "강의.pdf"), Self.file(F.abc, role: .photo)],
            url: "https://example.invalid/notice",
            place: { CaptureOutbox.Placement(links: [link]) }
        )

        #expect(wrote.value == 1)
        #expect(try store.batch() == [])
        #expect(try captures.recent().map(\.transfer) == [.pending])
        try store.storeBlob(F.nist448SHA)
        try store.storeBlob(F.abcSHA)
        let commit = try #require(try sent().first)
        #expect(commit.id == id)
        #expect(commit.origin == Origin(type: .share, app: "com.example.mail"))
        #expect(commit.url == "https://example.invalid/notice")
        #expect(commit.links == [link])
        #expect(commit.attachments.map(\.blobSHA256) == [F.nist448SHA, F.abcSHA])
        #expect(commit.attachments.map(\.originalFilename) == ["강의.pdf", nil])
        #expect(commit.attachments.map(\.role) == [.file, .photo])
        #expect(try !captures.isOpen(captureID: id))
    }

    @Test func aCaptureWhoseFileFailsOnTheWayLeavesNoCaptureNoBlobAndNoCopy() throws {
        let failing = CaptureOutbox.Incoming(read: { _ in throw StoreError.refused("the provider went away") }, role: .file)

        #expect(throws: StoreError.self) {
            try self.captures.capture(origin: Origin(type: .share), files: [Self.file(F.abc), failing])
        }

        #expect(gate.taken == 0)
        #expect(try captures.recent() == [])
        #expect(try store.sync.uploads().isEmpty)
        #expect(try store.batch() == [])
        #expect(!store.files.has(F.abcSHA))
        #expect(try leftInBlobs() == [])
        #expect(wrote.value == 0)
    }

    @Test func aCaptureWhoseRecordFailsLeavesNoCaptureAndStartsNoPass() throws {
        #expect(throws: StoreError.self) {
            try self.captures.capture(origin: Origin(type: .share), files: [Self.file(F.abc)]) {
                CaptureOutbox.Placement(links: [CaptureLink(type: .about, to: "course:nothing")])
            }
        }

        #expect(try captures.recent() == [])
        #expect(try store.sync.uploads().isEmpty)
        #expect(try leftInBlobs().allSatisfy { !$0.hasSuffix(".part") })
        #expect(wrote.value == 0)
    }

    /// The copies go in place before the record's transaction; one that throws, as for a course deleted while the
    /// sheet was open, takes back the files it put there, so no Blob file is left that no row names.
    @Test func aCaptureWhoseRecordFailsLeavesNoBlobFile() throws {
        #expect(throws: StoreError.self) {
            try self.captures.capture(origin: Origin(type: .share), files: [Self.file(F.abc)]) {
                CaptureOutbox.Placement(links: [CaptureLink(type: .about, to: "course:nothing")])
            }
        }

        #expect(!store.files.has(F.abcSHA))
        #expect(try leftInBlobs() == [])
    }

    /// D2: bytes another Capture already holds are one Blob, so a record that fails leaves that Blob's file.
    @Test func aCaptureWhoseRecordFailsKeepsTheBlobFileAnotherCaptureHolds() throws {
        let held = try captures.capture(origin: Origin(type: .share), files: [Self.file(F.abc)])

        #expect(throws: StoreError.self) {
            try self.captures.capture(origin: Origin(type: .share), files: [Self.file(F.abc), Self.file(F.nist448)]) {
                throw StoreError.refused("the course went away")
            }
        }

        #expect(try captures.recent().map(\.id) == [held])
        #expect(try store.files.verify(F.abcSHA))
        #expect(!store.files.has(F.nist448SHA))
        #expect(try leftInBlobs() == [F.abcSHA])
    }

    /// A file added to a Capture sealed between the check and the record leaves no Blob file either.
    @Test func aFileAddedToACaptureSealedOnTheWayLeavesNoBlobFile() throws {
        let id = try captures.open(origin: Origin(type: .share), url: "https://example.invalid/sealed")
        let clock = store.clock
        let other = CaptureOutbox(db: store.db, files: store.files, now: { clock.now })
        let entries = Count()
        gate.entered = {
            entries.value += 1
            if entries.value == 2 { try other.seal(captureID: id) }
        }

        #expect(throws: StoreError.self) {
            try self.captures.addFile(
                captureID: id, source: InputStream(data: Data(F.abc.utf8)), file: CaptureOutbox.NewFile(role: .file, cloudPolicy: .localOnly)
            )
        }
        gate.entered = nil

        #expect(entries.value == 2)
        #expect(!store.files.has(F.abcSHA))
        #expect(try leftInBlobs() == [])
    }

    /// A move that fails part way, as onto a folder under the second file's sha256, takes back the file it put first.
    @Test func aMoveThatFailsPartWayTakesBackTheFileItPutInPlace() throws {
        try FileManager.default.createDirectory(
            at: store.files.file(F.nist448SHA).appending(path: "x", directoryHint: .isDirectory), withIntermediateDirectories: true
        )

        #expect(throws: StoreError.self) {
            try self.captures.capture(origin: Origin(type: .share), files: [Self.file(F.abc), Self.file(F.nist448)])
        }

        #expect(try captures.recent().isEmpty)
        #expect(!store.files.has(F.abcSHA))
    }

    /// The files of a record that fails are taken back holding the gate, so no pass reads or names them meanwhile.
    @Test func aRecordThatFailsTakesBackItsFilesHoldingTheGate() throws {
        let gate = self.gate
        let heldAsRemoved = Count()
        let files = BlobFiles(directory: store.files.directory) { url in
            if gate.holding { heldAsRemoved.value += 1 }
            try FileManager.default.removeItem(at: url)
        }
        let clock = store.clock
        let captures = CaptureOutbox(db: store.db, files: files, now: { clock.now }, gate: gate)

        #expect(throws: StoreError.self) {
            try captures.capture(origin: Origin(type: .share), files: [Self.file(F.abc)]) { throw StoreError.refused("gone") }
        }

        #expect(heldAsRemoved.value == 1)
        #expect(!store.files.has(F.abcSHA))
    }

    /// D2: a Blob of a Capture the Hub applied is kept after it is sent, so a record that fails keeps its file too.
    @Test func aRecordThatFailsKeepsTheFileOfACaptureTheHubApplied() throws {
        let sent = try captures.capture(origin: Origin(type: .share), files: [Self.file(F.abc)])
        try store.storeBlob(F.abcSHA)
        try store.answer(try store.commitOf(sent), .applied)

        #expect(throws: StoreError.self) {
            try self.captures.capture(origin: Origin(type: .share), files: [Self.file(F.abc)]) { throw StoreError.refused("gone") }
        }

        #expect(try store.files.verify(F.abcSHA))
    }

    @Test func aCaptureMadeInOneStepWithNothingInItIsRefusedAsTheHubWouldRefuseIt() throws {
        #expect(throws: StoreError.self) { try self.captures.capture(origin: Origin(type: .share), files: []) }

        #expect(try captures.recent() == [])
        #expect(wrote.value == 0)
    }

    /// P9: the copy and its hash are made with the gate free, as a pass may hold it for as long as the Hub takes; the
    /// gate is held once, for the record alone, and the copies are in place under their sha256 before it is let go.
    @Test func theGateIsHeldForTheRecordAloneAndNotWhileTheFilesAreCopied() throws {
        let copiedWhileHeld = Box<[Bool]>([])
        let gate = self.gate
        let watched = { (content: String) in
            CaptureOutbox.Incoming(read: { copy in
                copiedWhileHeld.value.append(gate.holding)
                try copy(InputStream(data: Data(content.utf8)))
            }, role: .file)
        }
        var capturesAsTaken: Int?
        var capturesAsLetGo: Int?
        var inPlaceAsLetGo: Bool?
        let db = store.db
        let files = store.files
        gate.entered = { capturesAsTaken = try db.connection.rows("SELECT COUNT(*) AS n FROM local_capture").first?.integer("n").map(Int.init) }
        gate.leaving = {
            capturesAsLetGo = try db.connection.rows("SELECT COUNT(*) AS n FROM local_capture").first?.integer("n").map(Int.init)
            inPlaceAsLetGo = files.has(F.abcSHA) && files.has(F.nist448SHA)
        }

        _ = try captures.capture(origin: Origin(type: .import), files: [watched(F.abc), watched(F.nist448)])

        #expect(copiedWhileHeld.value == [false, false])
        #expect(gate.taken == 1)
        #expect(capturesAsTaken == 0)
        #expect(capturesAsLetGo == 1)
        #expect(inPlaceAsLetGo == true)
        #expect(!gate.holding)
    }

    @Test func theSameBytesTwiceAreOneBlobAndTwoCaptures() throws {
        let first = try captures.capture(origin: Origin(type: .import), files: [Self.file(F.abc, name: "a.pdf")])
        let second = try captures.capture(origin: Origin(type: .import), files: [Self.file(F.abc, name: "b.pdf")])

        #expect(first != second)
        #expect(try store.sync.uploads().map(\.sha256) == [F.abcSHA])
        try store.storeBlob(F.abcSHA)
        #expect(try sent().map(\.id) == [first, second])
    }

    @Test func theWriteHookRunsAfterEachFileAddedAndEachSeal() throws {
        let id = try captures.open(origin: Origin(type: .camera))
        #expect(wrote.value == 0)
        _ = try captures.addFile(captureID: id, source: InputStream(data: Data(F.abc.utf8)), file: F.photo)
        #expect(wrote.value == 1)
        try captures.seal(captureID: id)
        #expect(wrote.value == 2)
        try captures.seal(captureID: id)
        #expect(wrote.value == 2)
    }

    @Test func copiesLeftHalfWayByAProcessThatDiedGoAsTheAppStarts() throws {
        try FileManager.default.createDirectory(at: store.files.directory, withIntermediateDirectories: true)
        let part = store.files.directory.appending(path: "incoming-\(UUID().uuidString).part")
        try Data("half".utf8).write(to: part)
        _ = try store.files.put(InputStream(data: Data(F.abc.utf8)))

        try store.files.dropParts()

        #expect(try leftInBlobs() == [F.abcSHA])
    }

    // MARK: the list

    @Test func theListShowsTheLatestCapturesNewestFirstWithWhereEachCameFromWhenAndItsTransfer() throws {
        let photo = try captures.capture(origin: Origin(type: .camera), files: [Self.file(F.abc, name: "칠판.jpg", role: .photo)])
        try store.clock.advance(milliseconds: 1000)
        let shared = try captures.capture(
            origin: Origin(type: .share, app: "com.example.notes"), files: [], url: "https://example.invalid/notice"
        )
        let sharedAt = store.clock.now
        let photoAt = try Instant(millisecondsSinceEpoch: sharedAt.millisecondsSinceEpoch - 1000)

        #expect(try captures.recent() == [
            CaptureOutbox.Listed(
                id: shared, origin: Origin(type: .share, app: "com.example.notes"), createdAt: sharedAt, transfer: .uploading,
                name: "https://example.invalid/notice", files: 0
            ),
            CaptureOutbox.Listed(
                id: photo, origin: Origin(type: .camera), createdAt: photoAt, transfer: .pending, name: "칠판.jpg", files: 1
            ),
        ])
        #expect(try captures.recent(limit: 1).map(\.id) == [shared])
        #expect(CaptureOutbox.recentCount == 50)
    }

    @Test func eachTransferIsReadFromTheCapturesBlobsAndItsCommit() throws {
        let waiting = try captures.capture(origin: Origin(type: .import), files: [Self.file("w")])
        let uploading = try captures.capture(origin: Origin(type: .import), files: [Self.file("u")])
        let retrying = try captures.capture(origin: Origin(type: .import), files: [Self.file("r")])
        let committed = try captures.capture(origin: Origin(type: .import), files: [Self.file("c")])
        let refused = try captures.capture(origin: Origin(type: .import), files: [Self.file("x")])
        let moved = try captures.capture(origin: Origin(type: .import), files: [Self.file("m")])
        try store.sync.onUpload(sha256: try sha(uploading), event: .sessionOpened)
        try store.sync.onUpload(sha256: try sha(retrying), event: .sessionOpened)
        try store.sync.onUpload(sha256: try sha(retrying), event: .deferred)
        for id in [committed, refused, moved] {
            try store.storeBlob(try sha(id))
        }
        try store.answer(try store.commitOf(committed), .applied)
        try store.answer(try store.commitOf(refused), .rejected)
        let movedSeq = try #require(try store.db.outbox(mutationID: try store.commitOf(moved))).seq
        try store.db.move(seq: movedSeq, to: .previousHub)

        let shown = Dictionary(uniqueKeysWithValues: try captures.recent().map { ($0.id, $0.transfer) })
        #expect(shown == [
            waiting: .pending, uploading: .uploading, retrying: .retryWait, committed: .committed, refused: .needsAttention,
            moved: .previousHub,
        ])
    }

    // MARK: discarding a refused capture.commit

    /// P12: the Outbox row, the Capture and every Blob no other Capture holds go in one transaction; the files go after
    /// it, so no row ever names a file that is gone (Android's LocalCleanup, #136).
    @Test func discardingARefusedCaptureKeepsABlobAnotherCaptureHoldsAndDeletesTheRestAfterItsTransaction() throws {
        let other = Box(try StoreDatabase(path: store.root.appending(path: "store.db").path))
        let rowsAsDeleted = Box<[String: Int64]>([:])
        let files = BlobFiles(directory: store.files.directory) { url in
            let sha = url.lastPathComponent
            rowsAsDeleted.value[sha] = try other.value.connection.rows(
                "SELECT COUNT(*) AS n FROM blob_transfer WHERE sha256 = ?", [.text(sha)]
            ).first?.integer("n")
            try FileManager.default.removeItem(at: url)
        }
        let clock = store.clock
        let captures = CaptureOutbox(db: store.db, files: files, now: { clock.now }, gate: gate)
        let refused = try captures.capture(origin: Origin(type: .import), files: [Self.file(F.abc), Self.file(F.nist448)])
        let keeping = try captures.capture(origin: Origin(type: .import), files: [Self.file(F.abc)])
        try store.storeBlob(F.abcSHA)
        try store.storeBlob(F.nist448SHA)
        try store.answer(try store.commitOf(refused), .rejected)
        #expect(try captures.recent().first { $0.id == refused }?.transfer == .needsAttention)

        #expect(try captures.discardRejected(asked(refused)) == .dropped)

        #expect(try captures.recent().map(\.id) == [keeping])
        #expect(try store.db.outboxRows(in: TransferState.allCases).allSatisfy { $0.entityID != refused })
        #expect(try store.db.blob(sha256: F.abcSHA) != nil)
        #expect(files.has(F.abcSHA))
        #expect(try store.db.blob(sha256: F.nist448SHA) == nil)
        #expect(!files.has(F.nist448SHA))
        #expect(rowsAsDeleted.value == [F.nist448SHA: 0])
    }

    @Test func onlyARefusedCaptureIsDiscardedAndOneDiscardedAgainIsNot() throws {
        let waiting = try captures.capture(origin: Origin(type: .import), files: [Self.file(F.abc)])
        let sent = try captures.capture(origin: Origin(type: .import), files: [], url: "https://example.invalid/a")
        try store.answer(try store.commitOf(sent), .applied)
        let refused = try captures.capture(origin: Origin(type: .import), files: [], url: "https://example.invalid/b")
        try store.answer(try store.commitOf(refused), .rejected)

        let asked = try asked(refused)

        for id in [waiting, sent] {
            let commit = try store.commitOf(id)
            let never = CaptureOutbox.Refused(
                captureID: id, refusal: RefusalID(mutationID: commit, answeredAtMs: nil, hubID: F.hubID), waits: false, originals: [],
                hasText: false, isShared: false, isInked: false, links: 0
            )
            #expect(try captures.discardRejected(never) == .changed)
        }
        #expect(try captures.discardRejected(asked) == .dropped)
        #expect(try captures.discardRejected(asked) == .gone)

        #expect(try captures.recent().map(\.id) == [sent, waiting])
        #expect(store.files.has(F.abcSHA))
    }

    /// What "버리기" asks about the refused Capture.
    private func asked(_ captureID: String) throws -> CaptureOutbox.Refused {
        try #require(try captures.recent().first { $0.id == captureID }?.refused)
    }

    private func sha(_ captureID: String) throws -> String {
        try #require(try store.db.attachments(captureID: captureID).first).sha256
    }

    private func sent() throws -> [CaptureCommit] {
        try store.sync.nextBatch().map { row in
            guard case .commitCapture(let commit) = try WireJSON.decode(Mutation.self, from: Data(row.body.utf8)) else {
                throw StoreError.refused("not a capture.commit")
            }
            return commit.capture
        }
    }

    private func leftInBlobs() throws -> [String] {
        guard FileManager.default.fileExists(atPath: store.files.directory.path) else { return [] }
        return try FileManager.default.contentsOfDirectory(atPath: store.files.directory.path).sorted()
    }
}
