import Foundation
import Testing
import Wire

@testable import CampusLifeKit

struct CaptureOutboxTests {
    let store: StoreFixture

    init() throws {
        store = try StoreFixture()
    }

    var captures: CaptureOutbox { store.captures }

    @Test func aSealedCaptureGoesOutAsOneCommitOfItsFilesInTheOrderTheyCame() throws {
        let id = try captures.open(origin: Origin(type: .camera), userNote: "칠판")
        let first = try add(StoreFixture.abc, to: id)
        let second = try add(StoreFixture.nist448, to: id)
        try captures.seal(captureID: id)
        try captures.seal(captureID: id)
        try store.storeBlob(StoreFixture.abcSHA)
        try store.storeBlob(StoreFixture.nist448SHA)

        let bodies = try store.sync.nextBatch().map(\.body)
        #expect(bodies.count == 1)
        guard case .commitCapture(let commit) = try WireJSON.decode(Mutation.self, from: Data(bodies[0].utf8)) else {
            Issue.record("not a capture.commit")
            return
        }
        #expect(commit.capture.id == id)
        #expect(commit.capture.userNote == "칠판")
        #expect(commit.capture.attachments.map(\.id) == [first, second])
        #expect(commit.capture.attachments.map(\.blobSHA256) == [StoreFixture.abcSHA, StoreFixture.nist448SHA])
        #expect(try store.files.verify(StoreFixture.abcSHA))
        #expect(try !captures.isOpen(captureID: id))
    }

    @Test func aCaptureWithNoFileURLOrNoteIsRefusedAndCanBeDiscarded() throws {
        let empty = try captures.open(origin: Origin(type: .camera))
        let blankNote = try captures.open(origin: Origin(type: .camera), userNote: "")

        #expect(throws: StoreError.self) { try captures.seal(captureID: empty) }
        #expect(throws: StoreError.self) { try captures.seal(captureID: blankNote) }
        try captures.discard(captureID: empty)

        #expect(try !captures.isOpen(captureID: empty))
        #expect(try store.batch() == [])
    }

    @Test func aCaptureThatHoldsAFileIsNotDiscardedAndASealedOneTakesNoFile() throws {
        let id = try captures.open(origin: Origin(type: .camera))
        _ = try add(StoreFixture.abc, to: id)

        #expect(throws: StoreError.self) { try captures.discard(captureID: id) }
        try captures.seal(captureID: id)
        #expect(throws: StoreError.self) { try add(StoreFixture.nist448, to: id) }
    }

    @Test func aLinkNamesAnItem() throws {
        let session = "4b7e3f0a-2c1d-4e5f-8a9b-0c1d2e3f4a5b"
        for to in [session, "tag:\(session)", "item:\(session.uppercased())", "course:\(session)"] {
            let link = CaptureLink(type: .about, to: to)
            #expect(throws: StoreError.self, "\(to)") { try captures.open(origin: Origin(type: .camera), links: [link]) }
        }
        let named = try captures.open(
            origin: Origin(type: .camera), links: [CaptureLink(type: .about, to: "item:\(session)")]
        )
        #expect(try captures.isOpen(captureID: named))
    }

    @Test func aFilenameGoesOutNFCWithTheNameAsReceivedBesideIt() throws {
        let decomposed = "강의.jpg".decomposedStringWithCanonicalMapping
        let id = try captures.open(origin: Origin(type: .camera))
        let file = CaptureOutbox.NewFile(role: .photo, cloudPolicy: .localOnly, filename: decomposed)
        _ = try captures.addFile(captureID: id, source: InputStream(data: Data("abc".utf8)), file: file)

        let attachment = try #require(try store.db.attachments(captureID: id).first)
        let body = try WireJSON.decode(CommitAttachment.self, from: Data(attachment.body.utf8))
        #expect(body.originalFilename?.unicodeScalars.elementsEqual("강의.jpg".unicodeScalars) == true)
        #expect(body.originalFilenameRaw?.unicodeScalars.elementsEqual(decomposed.unicodeScalars) == true)
    }

    private func add(_ content: String, to captureID: String) throws -> String {
        try captures.addFile(captureID: captureID, source: InputStream(data: Data(content.utf8)), file: StoreFixture.photo)
    }
}
