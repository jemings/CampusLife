import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// How a Capture's Blobs and its capture.commit move together, case for case with Android's CaptureTransferTest.
struct CaptureTransferTests {
    typealias F = StoreFixture

    let store: StoreFixture

    init() throws {
        store = try StoreFixture()
        try store.sync.knowHub(hubID: F.hubID, epoch: F.epoch)
    }

    var sync: SyncStore { store.sync }
    var captures: CaptureOutbox { store.captures }

    @Test func aFullHubLeavesTheBlobWaitingToBeTriedAgain() throws {
        let id = try sealedCapture(F.abc)
        try sync.onUpload(sha256: F.abcSHA, event: .sessionOpened)
        try sync.onUpload(sha256: F.abcSHA, event: .deferred)

        #expect(try uploads() == [Pair(F.abcSHA, .retryWait)])
        #expect(try store.batch() == [])

        try sync.onUpload(sha256: F.abcSHA, event: .sessionOpened)
        #expect(try uploads() == [Pair(F.abcSHA, .uploading)])
        try sync.onUpload(sha256: F.abcSHA, event: .hubHasBlob)

        #expect(try commits() == [id])
    }

    @Test func aCaptureOfAURLOrANoteAloneIsSealed() throws {
        let link = try captures.open(origin: Origin(type: .share), url: "https://campuslife.invalid/notice")
        let note = try captures.open(origin: Origin(type: .manual), userNote: "과제 공지")

        try captures.seal(captureID: link)
        try captures.seal(captureID: note)

        #expect(try commits() == [link, note])
    }

    @Test func aCopyThatNoLongerHoldsItsBytesIsDroppedAndTheSameBytesAddedAgainUpload() throws {
        let id = try sealedCapture(F.abc)
        try Data("abd".utf8).write(to: store.files.file(F.abcSHA))

        try sync.onUpload(sha256: F.abcSHA, event: .copyLost)

        #expect(try store.state(of: try store.commitOf(id)) == .rejected)
        #expect(!store.files.has(F.abcSHA))
        #expect(try uploads() == [])
        let again = try sealedCapture(F.abc)
        #expect(try sync.uploads().map { try String(contentsOf: $0.file, encoding: .utf8) } == [F.abc])
        try storeEveryBlob()
        #expect(try commits() == [again])
    }

    @Test func aBlobAnotherCaptureStillHoldsStaysForItWhenOneCommitFindsTheCopyGone() throws {
        let first = try sealedCapture(F.abc)
        let second = try captures.open(origin: Origin(type: .camera))
        _ = try add(F.abc, to: second)
        try storeEveryBlob()
        let sent = try #require(try store.batch().first)
        try store.deleteBlobFile(F.abcSHA)

        try store.retry(sent, missing: [F.abcSHA])

        #expect(try store.state(of: try store.commitOf(first)) == .rejected)
        #expect(try uploads() == [Pair(F.abcSHA, .waiting)])
    }

    @Test func aBlobAHeldCommitStillNeedsStaysForItWhenAnotherCommitFindsTheCopyGone() throws {
        let first = try sealedCapture(F.abc)
        let second = try sealedCapture(F.abc, F.nist448)
        try sync.onUpload(sha256: F.abcSHA, event: .hubHasBlob)
        let sent = try store.batch()
        #expect(sent == [try store.commitOf(first)])
        try store.deleteBlobFile(F.abcSHA)

        try store.retry(sent[0], missing: [F.abcSHA])

        #expect(try store.state(of: try store.commitOf(first)) == .rejected)
        #expect(try store.state(of: try store.commitOf(second)) == .held)
        #expect(try Set(sync.uploads().map(\.sha256)) == [F.abcSHA, F.nist448SHA])

        try sync.onUpload(sha256: F.abcSHA, event: .copyLost)

        #expect(try store.state(of: try store.commitOf(second)) == .rejected)
    }

    @Test func aBlobAPendingCommitStillNeedsStaysForItWhenAnotherCommitFindsTheCopyGone() throws {
        let first = try sealedCapture(F.abc)
        let second = try sealedCapture(F.abc)
        try storeEveryBlob()
        let sent = try store.batch()
        #expect(sent.count == 2)
        try store.deleteBlobFile(F.abcSHA)

        try sync.onResults([
            MutationResult(mutationID: sent[0], result: .retry, missingBlobs: [F.abcSHA]),
            MutationResult(mutationID: sent[1], result: .notAttempted),
        ])

        #expect(try store.state(of: try store.commitOf(first)) == .rejected)
        #expect(try uploads() == [Pair(F.abcSHA, .waiting)])
        #expect(try store.batch() == [try store.commitOf(second)])
    }

    @Test func theCopyIsHashedOnTheWayInAndTheSameBytesAreKeptAndUploadedOnce() throws {
        let first = try captures.open(origin: Origin(type: .share))
        _ = try add(F.abc, to: first)
        let second = try captures.open(origin: Origin(type: .share))
        _ = try add(F.abc, to: second)

        let upload = try #require(try sync.uploads().first)
        #expect(try sync.uploads().count == 1)
        #expect(upload.sha256 == F.abcSHA)
        #expect(try String(contentsOf: upload.file, encoding: .utf8) == F.abc)
        #expect(try FileManager.default.contentsOfDirectory(atPath: store.files.directory.path) == [F.abcSHA])
    }

    @Test func theSameBytesAddedAfterTheHubStoredThemAreNotUploadedAgain() throws {
        let first = try captures.open(origin: Origin(type: .share))
        _ = try add(F.abc, to: first)
        try storeEveryBlob()

        let second = try captures.open(origin: Origin(type: .share))
        _ = try add(F.abc, to: second)

        #expect(try uploads() == [])
        #expect(try store.db.blob(sha256: F.abcSHA)?.state == TransferState.stored.column)
    }

    @Test func blobsUploadWhileTheCaptureIsStillOpen() throws {
        let id = try captures.open(origin: Origin(type: .record))
        _ = try add(F.abc, to: id)

        #expect(try sync.uploads().map(\.sha256) == [F.abcSHA])
        try storeEveryBlob()
        try captures.seal(captureID: id)

        #expect(try commits() == [id])
    }

    @Test func anAnswerForAMutationThatIsNoLongerPendingChangesNothing() throws {
        _ = try sealedCapture(F.abc)
        try storeEveryBlob()
        let mutationID = try #require(try store.batch().first)
        try sync.onResults([MutationResult(mutationID: mutationID, result: .applied)])
        let answered = try #require(try store.db.outbox(mutationID: mutationID))

        try sync.onResults([MutationResult(mutationID: mutationID, result: .rejected, reason: .schema)])
        try sync.onResults([MutationResult(mutationID: mutationID, result: .retry, missingBlobs: [F.abcSHA])])

        let after = try #require(try store.db.outbox(mutationID: mutationID))
        #expect(after == answered)
        #expect(after.state == TransferState.acked.column)
        #expect(after.result != nil)
        #expect(after.answeredAtMs != nil)
        #expect(after.retries == 0)
        #expect(try uploads() == [])
        #expect(try store.batch() == [])
    }

    // MARK: helpers

    struct Pair: Equatable {
        let sha256: String
        let state: TransferState

        init(_ sha256: String, _ state: TransferState) {
            self.sha256 = sha256
            self.state = state
        }
    }

    private func uploads() throws -> [Pair] {
        try sync.uploads().map { Pair($0.sha256, $0.state) }
    }

    private func add(_ content: String, to captureID: String) throws -> String {
        try captures.addFile(captureID: captureID, source: InputStream(data: Data(content.utf8)), file: F.photo)
    }

    private func sealedCapture(_ contents: String...) throws -> String {
        let id = try captures.open(origin: Origin(type: .camera))
        for content in contents {
            _ = try add(content, to: id)
        }
        try captures.seal(captureID: id)
        return id
    }

    private func storeEveryBlob() throws {
        for upload in try sync.uploads() {
            try store.storeBlob(upload.sha256)
        }
    }

    /// The Capture ids of the capture.commits the next batch sends, in order.
    private func commits() throws -> [String] {
        try sync.nextBatch().map { outgoing in
            guard case .commitCapture(let commit) = try WireJSON.decode(Mutation.self, from: Data(outgoing.body.utf8))
            else { throw StoreError.corrupt("not a capture.commit") }
            return commit.capture.id
        }
    }
}
