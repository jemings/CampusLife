import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// What the Outbox does with a layer.save the Hub asks Blobs for, and what keeps those Blobs here (#17 PR5 "첫 할 일"). A
/// save is no Capture: its drawing and strokes are its body, and the PDF written on is often only a copy fetched from the
/// Hub.
final class InkRowTests {
    typealias F = StoreFixture

    static let layer = "7e2f1b63-8d4f-4c9a-8b32-6f5e4d3c2b01"
    static let drawing = "synthetic drawing"
    static let strokes = "synthetic strokes"
    static let slides = "%PDF-1.7 synthetic slides"

    let store: StoreFixture

    init() throws {
        store = try StoreFixture()
        try store.sync.knowHub(hubID: F.hubID, epoch: F.epoch)
    }

    // MARK: retry{missing_blobs}

    @Test func aSaveAskedForItsBlobsUploadsThemAndLetsWhatIsBehindItGo() throws {
        let save = try save(storing: [Self.drawing, Self.strokes])
        let behind = try store.create("자료구조")

        try store.retry(save, missing: [sha(Self.drawing), sha(Self.strokes)])

        #expect(try store.batch() == [behind])
        #expect(try Set(store.sync.uploads().map(\.sha256)) == [sha(Self.drawing), sha(Self.strokes)])
        try store.storeBlob(sha(Self.drawing))
        #expect(try store.state(of: save) == .held)
        try store.storeBlob(sha(Self.strokes))
        #expect(try store.batch() == [save, behind], "sent as it was, in its old place")
    }

    @Test func aSaveAskedForABlobThatIsGoneIsRefusedAndLetsWhatIsBehindItGo() throws {
        let save = try save(storing: [Self.drawing, Self.strokes])
        let behind = try store.create("자료구조")

        try store.retry(save, missing: [sha(Self.slides)])

        #expect(try store.state(of: save) == .rejected)
        #expect(try store.batch() == [behind])
        #expect(store.files.has(sha(Self.drawing)) && store.files.has(sha(Self.strokes)))
    }

    @Test func aSaveIsRefusedAtItsThirdRetryInARow() throws {
        let save = try save(storing: [Self.drawing, Self.strokes])
        for _ in 1..<SyncStore.commitRetries {
            try store.retry(save, missing: [sha(Self.strokes)])
            #expect(try store.state(of: save) == .held)
            try store.storeBlob(sha(Self.strokes))
        }
        try store.retry(save, missing: [sha(Self.strokes)])
        #expect(try store.state(of: save) == .rejected)
    }

    /// No Hub answers so today; one that did would stop every Mutation made after it.
    @Test func aRetryOfAMutationThatNamesNoBlobDoesNotStopTheRestForGood() throws {
        let asked = try store.create("자료구조")
        let behind = try store.create("운영체제")
        for _ in 1..<SyncStore.commitRetries {
            try store.retry(asked, missing: [F.abcSHA])
            #expect(try store.batch() == [asked, behind])
        }
        try store.retry(asked, missing: [F.abcSHA])
        #expect(try store.state(of: asked) == .rejected)
        #expect(try store.batch() == [behind])
        #expect(try store.sync.uploads().isEmpty)
    }

    // MARK: the PDF written on

    @Test func thePDFTheHubAsksForGoesUpFromTheCopyFetchedFromIt() throws {
        let save = try save(storing: [Self.drawing, Self.strokes])
        try fetch(Self.slides)

        try store.retry(save, missing: [sha(Self.slides)])

        let upload = try #require(try store.sync.uploads().first)
        #expect(upload.sha256 == sha(Self.slides) && upload.size == Int64(Self.slides.utf8.count))
        #expect(try Data(contentsOf: upload.file) == Data(Self.slides.utf8))
        try store.storeBlob(sha(Self.slides))
        #expect(try store.batch() == [save])
    }

    @Test func aFetchedPDFWhoseBytesChangedIsNotUploadedAndItsSaveIsRefused() throws {
        let save = try save(storing: [Self.drawing, Self.strokes])
        try fetch(Self.slides)
        try store.retry(save, missing: [sha(Self.slides)])
        let copy = try #require(store.copies.copy(sha(Self.slides)))
        try Data("other bytes".utf8).write(to: copy)

        try store.sync.onUpload(sha256: sha(Self.slides), event: .copyLost)

        #expect(try store.sync.uploads().isEmpty)
        #expect(store.copies.copy(sha(Self.slides)) == nil)
        #expect(try store.batch() == [save], "the Hub is asked whether it still lacks the PDF")
        try store.retry(save, missing: [sha(Self.slides)])
        #expect(try store.state(of: save) == .rejected)
    }

    @Test func thePDFOfASaveOnItsWayOrKeptStaysThoughNoRowOfTheFeedNamesIt() throws {
        let save = try save(storing: [Self.drawing, Self.strokes])
        try fetch(Self.slides)
        try store.sync.applyPage(store.lastPage(cursor: 1))
        #expect(store.copies.copy(sha(Self.slides)) != nil, "not answered")

        try store.answer(save, .applied)
        try store.sync.beginPull()
        try store.sync.applyPage(store.lastPage(cursor: 2, [layerRow()]))
        #expect(try store.state(of: save) == .settled)
        #expect(store.copies.copy(sha(Self.slides)) != nil, "kept as sent")
        store.copies.clear()
        #expect(store.copies.copy(sha(Self.slides)) != nil, "the user's clear")

        try store.clock.advance(days: SyncStore.sentRetentionDays + 1)
        try store.sync.forgetSent()
        try store.sync.applyPage(store.lastPage(cursor: 3))
        #expect(store.copies.copy(sha(Self.slides)) == nil, "its retention over")
    }

    @Test(arguments: [RejectReason.deleted, .schema]) func thePDFOfARefusedSaveIsKeptUnlessItWasPurged(reason: RejectReason) throws {
        let save = try save(storing: [Self.drawing, Self.strokes])
        try fetch(Self.slides)
        try store.sync.onResults([MutationResult(mutationID: save, result: .rejected, reason: reason)])
        try store.sync.applyPage(store.lastPage(cursor: 1))
        #expect((store.copies.copy(sha(Self.slides)) == nil) == (reason == .deleted))
    }

    // MARK: held

    @Test func aHeldSaveWaitsForItsOwnBlobsAndNotForThoseOfACapture() throws {
        let save = try save(storing: [], waiting: [Self.drawing, Self.strokes], state: .held)
        let capture = try store.sealedCapture(F.abc)

        try store.storeBlob(F.abcSHA)
        #expect(try store.batch() == [try store.commitOf(capture)])
        try store.storeBlob(sha(Self.drawing))
        #expect(try store.state(of: save) == .held)
        try store.storeBlob(sha(Self.strokes))
        #expect(try store.state(of: save) == .pending)
    }

    @Test func aHeldSaveWhoseBlobIsLostIsRefused() throws {
        let save = try save(storing: [], waiting: [Self.drawing, Self.strokes], state: .held)
        try store.deleteBlobFile(sha(Self.drawing))
        try store.sync.onUpload(sha256: sha(Self.drawing), event: .copyLost)
        #expect(try store.state(of: save) == .rejected)
        #expect(store.files.has(sha(Self.strokes)))
    }

    // MARK: the cleanup

    @Test(arguments: [TransferState.held, .pending, .settled, .rejected])
    func theCleanupLeavesTheBlobsOfASave(state: TransferState) throws {
        _ = try save(storing: [Self.drawing, Self.strokes], state: state)
        let cleanup = LocalCleanup(db: store.db, files: store.files, gate: Ungated(), now: { self.store.clock.now }, retentionDays: { 7 })
        for sha256 in [sha(Self.drawing), sha(Self.strokes)] {
            try store.db.removeBlob(sha256: sha256)
        }

        try cleanup.sweepUnnamed()

        #expect(store.files.has(sha(Self.drawing)) && store.files.has(sha(Self.strokes)))
    }

    @Test(arguments: [RejectReason.deleted, .schema]) func thePDFOfACaptureStaysWhileASaveOnItNeedsIt(reason: RejectReason) throws {
        let capture = try store.sealedCapture(Self.slides)
        try store.storeBlob(sha(Self.slides))
        try store.answer(try store.commitOf(capture), .applied)
        let save = try save(storing: [Self.drawing, Self.strokes])
        let cleanup = LocalCleanup(db: store.db, files: store.files, gate: Ungated(), now: { self.store.clock.now }, retentionDays: { 7 })

        #expect(try cleanup.plan().copies.isEmpty)
        try store.sync.onResults([MutationResult(mutationID: save, result: .rejected, reason: reason)])
        #expect(try cleanup.plan().copies == (reason == .deleted ? [sha(Self.slides)] : []))
    }

    // MARK: helpers

    /// A layer.save of the drawing and strokes on the first page of the slides, its files here.
    private func save(storing: [String], waiting: [String] = [], state: TransferState = .pending) throws -> String {
        for content in storing + waiting {
            let kept = try store.files.put(InputStream(data: Data(content.utf8)))
            try store.db.addBlobIfAbsent(sha256: kept.sha256, size: kept.size, state: storing.contains(content) ? .stored : .waiting)
        }
        let id = newID()
        let body = """
            {"op":"layer.save","mutation_id":"\(id)","base_strokes":null,"layer":{"id":"\(Self.layer)","page_number":1,\
            "target_blob_sha256":"\(sha(Self.slides))","drawing_blob":"\(sha(Self.drawing))","strokes_blob":"\(sha(Self.strokes))"}}
            """
        try store.db.enqueue(try WireJSON.decode(Mutation.self, from: Data(body.utf8)), state: state)
        return id
    }

    private func layerRow() throws -> Change {
        Change(entity: .annotationLayer, id: Self.layer, rev: 1, deleted: false, data: [
            "id": .string(Self.layer), "rev": .integer(1), "target_blob_sha256": .string(sha(Self.slides)), "page_number": .integer(1), "author_device_id": .string(newID()),
            "drawing_blob": .string(sha(Self.drawing)), "strokes_blob": .string(sha(Self.strokes)), "has_ink": .bool(true),
        ])
    }

    private func fetch(_ content: String) throws {
        _ = try store.copies.fetching(sha(content)) { fetch in
            try fetch.writePart(from: 0) { try $0.write(contentsOf: Data(content.utf8)) }
            return try fetch.promote()
        }
    }

    private func sha(_ content: String) -> String {
        var digest = SHA256()
        digest.update(Data(content.utf8))
        return digest.hex()
    }
}
