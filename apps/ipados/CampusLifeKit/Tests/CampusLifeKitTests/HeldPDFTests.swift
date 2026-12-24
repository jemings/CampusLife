import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// What holds the PDF under handwriting on this iPad, and what lets it go (#17 PR5).
final class HeldPDFTests {
    typealias F = StoreFixture

    /// A pass holds the store: what is written waits in its folder.
    private struct PassRuns: StoreGate { func betweenPasses<T>(_ body: () throws -> T) throws -> T { try body() } }

    private static let onTheHub = "attachment-of-the-hub"

    let store: StoreFixture
    let page = InkPage(target: F.abcSHA, number: 1)
    let ink: Handwriting
    let inkInAPass: Handwriting
    var seq: Int64 = 0
    /// The Capture made here that holds the PDF, and its Attachment.
    var captureHere = "", attachmentHere = ""

    init() throws {
        store = try StoreFixture()
        try store.sync.knowHub(hubID: F.hubID, epoch: F.epoch)
        ink = Handwriting(db: store.db, files: store.files, copies: store.copies, deviceID: { F.deviceID })
        inkInAPass = Handwriting(db: store.db, files: store.files, copies: store.copies, gate: PassRuns(), deviceID: { F.deviceID })
    }

    // MARK: written while a pass runs

    enum Freed: String, CaseIterable { case dropped, moved, forgotten, neverQueued }

    /// What held the original ends as the user writes on it again: the pass that sees the end leaves the original.
    @Test(arguments: Freed.allCases) func theOriginalStaysUnderWhatIsWrittenWhileAPassRuns(freed: Freed) throws {
        let id = try refusedCapture()
        var canvas = try (freed == .neverQueued ? inkInAPass : ink).save(strokes(1), drawing: Data("d".utf8), on: page, from: nil)
        switch freed {
        case .dropped: try refuse(.schema)
        case .moved, .forgotten: try take()
        case .neverQueued: break
        }
        #expect(try store.captures.discardRejected(asked(id)) == .dropped)
        switch freed {
        case .dropped:
            #expect(try ink.discard(#require(ink.refused().first)) == .dropped)
            canvas = nil
        case .moved:
            try store.sync.changeHub()
            try store.sync.knowHub(hubID: F.otherHubID, epoch: F.epoch2)
        case .forgotten:
            try store.clock.advance(days: 61)
            try store.sync.forgetSent()
        case .neverQueued: break
        }
        if freed != .neverQueued { _ = try inkInAPass.save(strokes(1, 2), drawing: Data("e".utf8), on: page, from: canvas) }

        try pull([])
        try cleanUp()

        #expect(store.files.has(F.abcSHA))
        try store.sync.queueWrittenInk()
        try upload()
        try store.retry(last().mutationID, missing: [F.abcSHA])
        #expect(try store.sync.uploads().map(\.sha256) == [F.abcSHA], "the Hub asks for it and gets it")
    }

    enum Cleanup: String, CaseIterable { case auto, free, sweep }

    /// Between the question of a cleanup and the deletion nothing is written, so no file goes that was just written on.
    @Test(arguments: Cleanup.allCases) func nothingIsWrittenWhileACleanupDeletes(how: Cleanup) throws {
        final class Meanwhile: @unchecked Sendable {
            var write: () -> Void = {}
            let written = DispatchSemaphore(value: 0)
            var waited: DispatchTimeoutResult?
        }
        let meanwhile = Meanwhile()
        let files = BlobFiles(directory: store.files.directory) { file in
            Thread.detachNewThread {
                meanwhile.write()
                meanwhile.written.signal()
            }
            meanwhile.waited = meanwhile.written.wait(timeout: .now() + 0.3)
            try FileManager.default.removeItem(at: file)
        }
        let ink = Handwriting(db: store.db, files: files, copies: store.copies, gate: PassRuns(), deviceID: { F.deviceID })
        let (page, drawn) = (page, strokes(1))
        meanwhile.write = { _ = try? ink.save(drawn, drawing: Data("d".utf8), on: page, from: nil) }
        let cleanup = LocalCleanup(db: store.db, files: files, gate: Ungated(), now: { [clock = store.clock] in clock.now }, retentionDays: { 7 })
        switch how {
        case .auto:
            try hold(.originalOfACapture)
            try pull(purge(.originalOfACapture))
            try cleanup.auto()
        case .free:
            try hold(.originalOfACapture)
            try cleanup.free(cleanup.plan())
        case .sweep:
            _ = try files.put(InputStream(data: Data(F.abc.utf8)))
            try cleanup.sweepUnnamed()
        }

        #expect(meanwhile.waited == .timedOut)
        #expect(meanwhile.written.wait(timeout: .now() + 10) == .success)
    }

    /// The sweep lets handwriting in between the parts it deletes, and asks again before each: a file found unnamed stays
    /// once it is written on.
    @Test func aFileWrittenOnWhileTheSweepRunsStays() throws {
        final class Meanwhile: @unchecked Sendable { var write: (() -> Void)? }
        let meanwhile = Meanwhile()
        let files = BlobFiles(directory: store.files.directory) { file in
            meanwhile.write?()
            meanwhile.write = nil
            try FileManager.default.removeItem(at: file)
        }
        let unnamed = try (0...LocalCleanup.sweptAtOnce).map { try files.put(InputStream(data: Data("\($0)".utf8))).sha256 }.sorted()
        let last = try #require(unnamed.last)
        let ink = Handwriting(db: store.db, files: files, copies: store.copies, gate: PassRuns(), deviceID: { F.deviceID })
        let drawn = strokes(1)
        meanwhile.write = { _ = try? ink.save(drawn, drawing: Data("d".utf8), on: InkPage(target: last, number: 1), from: nil) }

        let dropped = try LocalCleanup(
            db: store.db, files: files, gate: Ungated(), now: { [clock = store.clock] in clock.now }, retentionDays: { 7 }
        ).sweepUnnamed()

        #expect(dropped.deleted == Set(unnamed.dropLast()))
        #expect(files.has(last))
    }

    /// So does the PDF of a page opened meanwhile.
    @Test func aPDFOpenedWhileTheSweepRunsStays() throws {
        final class Meanwhile: @unchecked Sendable {
            var open: (() -> Void)?
            var window: Handwriting.OpenPDF?
        }
        let meanwhile = Meanwhile()
        let files = BlobFiles(directory: store.files.directory) { file in
            meanwhile.open?()
            meanwhile.open = nil
            try FileManager.default.removeItem(at: file)
        }
        let unnamed = try (0...LocalCleanup.sweptAtOnce).map { try files.put(InputStream(data: Data("\($0)".utf8))).sha256 }.sorted()
        let last = try #require(unnamed.last)
        let ink = Handwriting(db: store.db, files: files, copies: store.copies, gate: PassRuns(), deviceID: { F.deviceID })
        meanwhile.open = { meanwhile.window = ink.open(last) }

        _ = try LocalCleanup(
            db: store.db, files: files, gate: Ungated(), now: { [clock = store.clock] in clock.now }, retentionDays: { 7 }
        ).sweepUnnamed()

        #expect(files.has(last))
    }

    /// The Hub forgot the upload of the PDF, as after a purge, while only what waits in its folder is on it: the Hub is asked
    /// for it before the bytes go again.
    @Test func thePDFOfWhatWaitsIsNotSentAgainUnasked() throws {
        let id = try refusedCapture()
        _ = try inkInAPass.save(strokes(1), drawing: Data("d".utf8), on: page, from: nil)
        #expect(try store.captures.discardRejected(asked(id)) == .dropped)
        try store.db.moveBlob(sha256: F.abcSHA, to: .uploading)

        try store.sync.onUpload(sha256: F.abcSHA, event: .sessionLost)

        #expect(isHere)
        #expect(try store.sync.uploads().isEmpty)
    }

    // MARK: open on a page

    enum Deletion: String, CaseIterable { case purged, dropped, freed, prunedAsUnnamed, cleared, movedAway }

    /// The user may write on the page any moment, though no handwriting is on it now: its PDF goes only once it is closed.
    @Test(arguments: Deletion.allCases) func thePDFOfAnOpenPageStaysUntilItIsClosed(how: Deletion) throws {
        let id: String? = how == .dropped ? try refusedCapture() : nil
        if how != .dropped { try hold([.purged, .freed].contains(how) ? .originalOfACapture : .copy) }
        var windows = [ink.open(F.abcSHA), ink.open(F.abcSHA)]

        func delete() throws {
            switch how {
            case .purged: try pull(purge(.originalOfACapture))
            case .dropped: if let id, try store.db.capture(id: id) != nil { #expect(try store.captures.discardRejected(asked(id)) == .dropped) }
            case .freed: try cleanup.free(cleanup.plan())
            case .prunedAsUnnamed: try pull(purge(.copy))
            case .cleared: ink.clearCopies()
            case .movedAway: try store.sync.changeHub()
            }
            try cleanUp()
        }
        try delete()
        #expect(isHere)
        windows.removeLast()
        try delete()
        #expect(isHere, "another window has it open")

        _ = try ink.save(strokes(1), drawing: Data("d".utf8), on: page, from: nil)
        try upload()
        try store.retry(last().mutationID, missing: [F.abcSHA])
        #expect(try store.sync.uploads().map(\.sha256) == [F.abcSHA], "the Hub asks for it and gets it")
        for row in try store.db.inkRows() { try store.db.removeOutbox(seq: row.seq) }

        windows = []
        try store.sync.knowHub(hubID: F.hubID, epoch: F.epoch)
        // The clear asks what holds the PDF by itself; what the others run on is a pull.
        if how != .cleared { try pull([]) }
        try delete()
        #expect(!isHere)
    }

    /// The user's clear while a pass holds the store: what the last commit says decides, and what is only written holds too.
    @Test func theClearOfTheUserAsksWhatHoldsThePDFThen() throws {
        try fetch()
        try refusedInk(.schema)
        try ink.discard(#require(ink.refused().first))
        #expect(isHere, "held until something asks again")
        inkInAPass.clearCopies()
        #expect(!isHere)

        try fetch()
        _ = try inkInAPass.save(strokes(1), drawing: Data("d".utf8), on: page, from: nil)
        inkInAPass.clearCopies()
        #expect(isHere)
    }

    /// Nothing was written on it: once it is closed it counts toward the most bytes as any other copy, whether or not a pull
    /// ran while it was open. A pull takes away the mark that an opening must not leave.
    @Test(arguments: [false, true]) func aPDFClosedWithoutHandwritingGoesToMakeRoomWithOrWithoutAPull(pulls: Bool) throws {
        let tight = HubCopies(directory: store.copies.directory, now: { 0 }, mostBytes: 1)
        let ink = Handwriting(db: store.db, files: store.files, copies: tight, deviceID: { F.deviceID })
        try fetch(F.abc, into: tight)
        var window: Handwriting.OpenPDF? = ink.open(F.abcSHA)

        try fetch("one", into: tight)
        #expect(tight.holds(F.abcSHA), "open")
        if pulls { try HeldPDFs(db: store.db, files: store.files, copies: tight).hold { _ in } }
        withExtendedLifetime(window) {}
        window = nil
        try fetch("another", into: tight)

        #expect(!tight.holds(F.abcSHA))
    }

    /// The limit is of the copies that may go.
    @Test func anOpenPDFTakesNoRoomFromTheOthers() throws {
        let tight = HubCopies(directory: store.copies.directory, now: { 0 }, mostBytes: 4)
        let ink = Handwriting(db: store.db, files: store.files, copies: tight, deviceID: { F.deviceID })
        try fetch(F.abc, into: tight)
        let window = ink.open(F.abcSHA)

        try fetch("one", into: tight)
        try fetch("x", into: tight)

        withExtendedLifetime(window) { #expect(tight.holds(HandwritingTests.sha("one"))) }
    }

    /// What could not be saved is only in memory, and no window shows its page any more.
    @Test func thePDFStaysAsLongAsItsPageIsWrittenOn() throws {
        try fetch()
        var writing: Handwriting.Writing? = ink.write(on: page)
        ink.clearCopies()
        withExtendedLifetime(writing) { #expect(isHere) }
        writing = nil
        ink.clearCopies()
        #expect(!isHere)
    }

    /// The question before a refused Capture goes tells of what handwriting holds, not of what is only open.
    @Test func anOpenPageIsNoHandwritingInTheQuestion() throws {
        let id = try refusedCapture()
        let before = try asked(id)
        let window = ink.open(F.abcSHA)

        #expect(try asked(id) == before)
        withExtendedLifetime(window) {}
    }

    // MARK: purged after its handwriting was refused

    enum Bytes: String, CaseIterable { case copy, original, originalOfACapture }
    enum Refusal: String, CaseIterable { case schema, askedInVain, unanswered, purged }

    @Test(arguments: Bytes.allCases, [Refusal.schema, .askedInVain, .unanswered])
    func aPDFPurgedAfterItsHandwritingWasRefusedGoes(bytes: Bytes, refusal: Refusal) throws {
        try hold(bytes)
        try refusedInk(refusal)
        try cleanUp()
        #expect(isHere)
        let told = try #require(try ink.refused().first)

        try pull(purge(bytes))
        try cleanUp()

        #expect(!isHere)
        let left = try #require(try ink.refused().first)
        #expect(left.refusal == told.refusal && left.answeredAtMs == told.answeredAtMs)
        #expect(ink.file(told.strokes) != nil && ink.file(told.drawing) != nil)
        #expect(try ink.discard(told) == .dropped)
    }

    enum Absent: String, CaseIterable { case restored, moved, halfRead, addedAgain }

    /// Nothing says that the user purged it: a restore to before it came, another Hub, the first page of two, or the same
    /// file taken in again before the feed told of the purge.
    @Test(arguments: Bytes.allCases, Absent.allCases) func aPDFThatIsOnlyAbsentStays(bytes: Bytes, absent: Absent) throws {
        try hold(bytes)
        try refusedInk(.schema)
        switch absent {
        case .restored:
            try store.sync.epochChanged(F.epoch2)
            try pull([])
        case .moved:
            try store.sync.changeHub()
            try store.sync.knowHub(hubID: F.otherHubID, epoch: F.epoch2)
            try pull([])
        case .halfRead:
            try store.sync.epochChanged(F.epoch2)
            try pull([], hasMore: true)
        case .addedAgain:
            try pull(purge(bytes) + [attachment("again", of: "another")])
        }
        try cleanUp()
        #expect(isHere)
    }

    /// The page with the tombstone was written, and the pull was cut off before the last one. The Hub writes the tombstones
    /// of the layers after those of the Attachments, so a page may end between them too.
    @Test(arguments: [false, true]) func aPurgeToldBeforeAPullWasCutOffIsKept(layersComeLater: Bool) throws {
        try hold(.copy)
        let layer = try takenLayer()
        try pull([layer])
        try refusedInk(.schema)

        try pull(purge(.copy) + (layersComeLater ? [] : [gone(.annotationLayer, layer.id)]), hasMore: true)
        try cleanUp()
        try pull(layersComeLater ? [gone(.annotationLayer, layer.id)] : [])
        try cleanUp()

        #expect(!isHere)
    }

    /// A choice in a conflict takes a layer from the feed too. A restored Hub may have the PDF from the handwriting alone.
    @Test(arguments: [false, true]) func theLayerThatAChoiceTookTellsOfNoPurge(isOfACapture: Bool) throws {
        if isOfACapture { try hold(.copy) } else { try fetch() }
        try refusedInk(.schema)
        try pull([layer("root", [1, 2]), layer("sibling", [1, 3], conflictOf: "root")])

        try pull([gone(.annotationLayer, "sibling"), layer("root", [1, 2])])
        try cleanUp()

        #expect(isHere)
    }

    /// The PDF is a rendition of a file. Two Artifacts may hold the same bytes, and one of them is purged with its file.
    @Test(arguments: [Bytes.copy, .original]) func theBytesThatAnotherArtifactStillNamesStay(bytes: Bytes) throws {
        try hold(bytes)
        try pull([artifact("one"), artifact("two")] + purge(bytes))
        try refusedInk(.schema)

        try pull([gone(.artifact, "one")])
        try cleanUp()
        #expect(isHere)

        try pull([gone(.artifact, "two")])
        try cleanUp()
        #expect(!isHere)
    }

    /// The cache was emptied, so the tombstone does not tell of what it was. What the Hub says to other handwriting on the
    /// PDF does; the user is told of the last of two made one from the other, and the one before holds nothing.
    @Test(arguments: [false, true]) func thatThePDFWasPurgedIsKnownFromTheAnswerToOtherHandwriting(madeFromIt: Bool) throws {
        try hold(.copy)
        let canvas = try ink.save(strokes(1), drawing: Data("d".utf8), on: page, from: nil)
        try refuse(.schema)
        _ = try ink.save(
            strokes(1, 2), drawing: Data("e".utf8), on: madeFromIt ? page : InkPage(target: page.target, number: 2), from: madeFromIt ? canvas : nil
        )
        try store.sync.epochChanged(F.epoch2)
        try pull([gone(.attachment, Self.onTheHub)])
        try cleanUp()
        #expect(isHere)

        try refuse(.deleted)
        try pull([], hasMore: true)
        #expect(try store.db.inkTargets(waiting: []) == [F.abcSHA], "a later page may name it")
        try pull([attachment("of-another-file", of: "another", F.nist448SHA)])
        try cleanUp()

        #expect(!isHere)
        #expect(try ink.refused().count == (madeFromIt ? 1 : 2))
    }

    /// The first of two pages leaves the row that named the PDF in the cache, though a later one takes it away. The pull is
    /// cut off there, and the Hub restored to a backup made after the purge, so its tombstone does not tell of what it was.
    @Test(arguments: [false, true]) func whatTheHubSaidOfAPurgeOutlivesARowNotTakenAwayYet(isCutOff: Bool) throws {
        try hold(.copy)
        try refusedInk(.schema)
        _ = try ink.save(strokes(5), drawing: Data("f".utf8), on: InkPage(target: page.target, number: 2), from: nil)
        try refuse(.linkTargetMissing)
        if isCutOff { try pull([row(.capture, "another")], hasMore: true) }

        try store.sync.epochChanged(F.epoch2)
        try pull([gone(.attachment, Self.onTheHub)])
        try cleanUp()

        #expect(!isHere)
    }

    /// The Attachment of a Capture made here is known by its id though the cache was emptied.
    @Test func thePurgeOfACaptureOfThisDeviceIsKnownWithoutTheCache() throws {
        try hold(.originalOfACapture)
        try refusedInk(.schema)
        try store.sync.epochChanged(F.epoch2)
        try store.answer(store.commitOf(captureHere), .applied)

        try pull([row(.capture, captureHere), gone(.attachment, Self.onTheHub), gone(.attachment, attachmentHere)])
        try cleanUp()

        #expect(!isHere)
    }

    /// The user took the PDF in again after the purge: it is held as before, and what the Hub said to other handwriting then
    /// tells of no purge once a restore takes the PDF away.
    @Test func aPDFThatCameBackIsHeldAgain() throws {
        try hold(.copy)
        try refusedInk(.schema)
        _ = try ink.save(strokes(5), drawing: Data("f".utf8), on: InkPage(target: page.target, number: 2), from: nil)
        try refuse(.deleted)
        try pull(purge(.copy))
        try cleanUp()
        #expect(!isHere)

        try fetch()
        try pull([attachment("again", of: "another")])
        try cleanUp()
        #expect(isHere)

        try store.sync.epochChanged(F.epoch2)
        try pull([])
        try cleanUp()
        #expect(isHere, "only absent")
    }

    /// The answer came late: the user had taken the PDF in again by then, so it tells of no purge once a restore takes the
    /// PDF away.
    @Test func whatTheHubSaidOfAPurgeTellsNothingOnceThePDFIsBack() throws {
        try hold(.copy)
        try refusedInk(.schema)
        _ = try ink.save(strokes(5), drawing: Data("f".utf8), on: InkPage(target: page.target, number: 2), from: nil)
        try refuse(.deleted)
        try pull([gone(.attachment, Self.onTheHub), attachment("again", of: "another")])
        try cleanUp()
        #expect(isHere)

        try store.sync.epochChanged(F.epoch2)
        try pull([])
        try cleanUp()

        #expect(isHere, "only absent")
    }

    /// Saved again, the Hub judges it: it asks for a PDF it never had, and refuses one it purged.
    @Test func whatWasRefusedCanBeSavedAgainThoughItsPDFIsPurged() throws {
        try hold(.copy)
        try refusedInk(.schema)
        try pull(purge(.copy))

        #expect(try ink.saveAgain(#require(ink.refused().first).seq) != .gone)

        #expect(try store.batch().count == 1)
    }

    /// No refusal a row may hold stops a pull, and only those of a purge let the PDF go.
    @Test(arguments: [
        nil, "no json", "{}", "[]", "3", #"{"result":"duplicate"}"#, #"{"reason":7}"#, #"{"result":"rejected","reason":"deleted"}"#,
    ]) func whateverARefusedRowHoldsIsRead(result: String?) throws {
        try hold(.copy)
        _ = try ink.save(strokes(1), drawing: Data("d".utf8), on: page, from: nil)
        try store.db.connection.run("UPDATE mutation_outbox SET state = 'rejected', result = ?", [result.map { .text($0) } ?? .null])

        try store.sync.epochChanged(F.epoch2)
        try pull([])
        try cleanUp()

        #expect(isHere == (result?.contains("deleted") != true))
        try pull([attachment("again", of: "another")])
        try pull([gone(.attachment, "again")])
        #expect(try ink.refused().count == 1)
    }

    // MARK: what the question before "버리기" says

    enum Holder: String, CaseIterable { case none, capture, feed, anotherPage, writtenInAPass, nobodyAsPurged }

    /// The PDF goes with the refused handwriting when that alone keeps it here, and the question says so.
    @Test(arguments: Holder.allCases) func theQuestionSaysWhetherThePDFGoesToo(holder: Holder) throws {
        switch holder {
        case .capture: try hold(.originalOfACapture)
        case .feed: try hold(.copy)
        default: try hold(.original)
        }
        try refusedInk(holder == .nobodyAsPurged ? .purged : .schema)
        let second = InkPage(target: page.target, number: 2)
        if holder == .anotherPage { _ = try ink.save(strokes(5), drawing: Data("f".utf8), on: second, from: nil) }
        if holder == .writtenInAPass { _ = try inkInAPass.save(strokes(5), drawing: Data("f".utf8), on: second, from: nil) }

        let told = try #require(try ink.refused().first)
        #expect(told.takesPDF == (holder == .none))
        #expect(told.warning.contains("PDF도 이 iPad에서 지워지고") == (holder == .none))
        #expect(try ink.discard(told) == .dropped)
        try pull([])
        try cleanUp()

        #expect(isHere == ![.none, .nobodyAsPurged].contains(holder))
    }

    /// Two saves refused, the second made from the first, hold the PDF together, and go together with it.
    @Test func theQuestionSaysThatThePDFGoesWithTheHiddenSaveToo() throws {
        try hold(.original)
        try refusedInk(.schema)
        let first = try #require(try ink.shown(on: page).refused.first)
        let canvas = Handwriting.Canvas(layerID: try #require(try last().savedLayer).layer.id, strokes: first.strokes)
        _ = try ink.save(strokes(1, 2), drawing: Data("e".utf8), on: page, from: canvas)
        try refuse(.schema)

        let told = try #require(try ink.refused().first)
        #expect(try ink.refused().count == 1 && told.refusalID?.behind.count == 1)
        #expect(told.takesPDF)

        #expect(try ink.discard(told) == .dropped)
        try pull([])
        try cleanUp()
        #expect(!isHere)
    }

    /// The Capture of the original was purged, so the handwriting alone holds it.
    @Test func theQuestionSaysThatTheOriginalOfAPurgedCaptureGoes() throws {
        try hold(.originalOfACapture)
        try refusedInk(.schema)
        try pull([gone(.attachment, attachmentHere)])
        try cleanUp()
        #expect(isHere)

        let told = try #require(try ink.refused().first)
        #expect(told.takesPDF)

        #expect(try ink.discard(told) == .dropped)
        try pull([])
        try cleanUp()
        #expect(!isHere)
    }

    /// A file that a lost database named stays for good, so the question does not say that it goes.
    @Test func theQuestionSaysNothingOfAPDFThatALostDatabaseNamed() throws {
        try hold(.original)
        try refusedInk(.schema)
        try store.files.keepUnnamed()

        let told = try #require(try ink.refused().first)
        #expect(!told.takesPDF)

        #expect(try ink.discard(told) == .dropped)
        try pull([])
        try cleanUp()
        #expect(isHere)
    }

    /// No canvas opens empty over handwriting that is not here, also when it is too large to come unasked.
    @Test func noCanvasOpensOverHandwritingThatIsTooLargeToCome() throws {
        _ = try ink.save(strokes(1), drawing: Data("d".utf8), on: page, from: nil)
        try pull([takenLayer()])
        try store.files.drop(#require(ink.shown(on: page).layers.first).drawing)

        #expect(try ink.start(on: page) { _ in .large(bytes: 60_000_000) } == .unavailable(.offline))
    }

    /// A copy fetched from the Hub that no row of the feed names is the last this iPad knows of.
    @Test func theQuestionSaysThatACopyTheHubNamesNoMoreGoesToo() throws {
        try fetch()
        try refusedInk(.schema)
        let told = try #require(try ink.refused().first)
        #expect(told.takesPDF)

        #expect(try ink.discard(told) == .dropped)
        try pull([])

        #expect(!isHere)
    }

    /// The Capture that held the PDF was dropped after the question was asked: the user was not told that it goes.
    @Test func handwritingStaysWhenItsPDFCameToGoWithItSinceTheQuestion() throws {
        let id = try refusedCapture()
        try refusedInk(.schema)
        let told = try #require(try ink.refused().first)
        #expect(!told.takesPDF)
        #expect(try store.captures.discardRejected(asked(id)) == .dropped)

        #expect(try ink.discard(told) == .changed)

        #expect(isHere)
        #expect(try ink.discard(#require(ink.refused().first)) == .dropped)
    }

    // MARK: helpers

    private var isHere: Bool { store.files.has(F.abcSHA) || store.copies.holds(F.abcSHA) }

    /// The PDF here as bytes, and known to the feed.
    private func hold(_ bytes: Bytes) throws {
        switch bytes {
        case .copy:
            try fetch()
        case .original:
            let id = try refusedCapture()
            _ = try ink.save(strokes(9), drawing: Data("x".utf8), on: InkPage(target: page.target, number: 9), from: nil)
            #expect(try store.captures.discardRejected(asked(id)) == .dropped)
        case .originalOfACapture:
            captureHere = try capture()
            try upload()
            try store.answer(store.commitOf(captureHere), .applied)
            attachmentHere = try #require(try store.db.attachments(captureID: captureHere).first).id
        }
        try pull(
            [attachment(Self.onTheHub, of: "a-capture")]
                + (bytes == .originalOfACapture ? [row(.capture, captureHere), attachment(attachmentHere, of: captureHere)] : [])
        )
    }

    private func purge(_ bytes: Bytes) -> [Change] {
        [gone(.attachment, Self.onTheHub)] + (bytes == .originalOfACapture ? [gone(.attachment, attachmentHere)] : [])
    }

    private func fetch(_ text: String = F.abc, into copies: HubCopies? = nil) throws {
        _ = try (copies ?? store.copies).fetching(HandwritingTests.sha(text)) { fetch in
            try fetch.writePart(from: 0) { try $0.write(contentsOf: Data(text.utf8)) }
            return try fetch.promote()
        }
    }

    /// One refused save on the PDF, and no other handwriting that needs it.
    private func refusedInk(_ refusal: Refusal) throws {
        _ = try ink.save(strokes(1), drawing: Data("d".utf8), on: page, from: nil)
        for held in try store.db.inkRows(in: [.held, .pending]) where held.savedLayer?.layer.pageNumber == 9 {
            try store.db.removeOutbox(seq: held.seq)
        }
        try upload()
        switch refusal {
        case .schema: try refuse(.schema)
        case .purged: try refuse(.deleted)
        case .askedInVain:
            for _ in 0..<SyncStore.commitRetries {
                try store.retry(last().mutationID, missing: [F.abcSHA])
                try upload()
            }
        case .unanswered: try store.sync.refuse(mutationID: last().mutationID)
        }
        #expect(try last().state == TransferState.rejected.column)
    }

    private func refuse(_ reason: RejectReason) throws {
        try upload()
        try store.sync.onResults([MutationResult(mutationID: last().mutationID, result: .rejected, reason: reason)])
    }

    private func take() throws { try pull([try takenLayer()]) }

    /// Handwriting on page 1 that the Hub took, as the feed tells of it.
    private func takenLayer() throws -> Change {
        if try store.db.inkRows().isEmpty { _ = try ink.save(strokes(7), drawing: Data("g".utf8), on: page, from: nil) }
        try upload()
        try store.answer(last().mutationID, .applied)
        let saved = try #require(try last().savedLayer).layer
        return layer(saved.id, strokes: saved.strokesBlob, drawing: saved.drawingBlob)
    }

    private func layer(_ id: String, _ ink: [Int], conflictOf: String? = nil) -> Change {
        layer(id, strokes: HandwritingTests.sha("\(ink)"), drawing: HandwritingTests.sha("drawing \(ink)"), conflictOf: conflictOf)
    }

    private func layer(_ id: String, strokes: String, drawing: String, conflictOf: String? = nil) -> Change {
        var data: [String: JSONValue] = [
            "id": .string(id), "rev": .integer(1), "target_blob_sha256": .string(F.abcSHA), "page_number": .integer(1),
            "author_device_id": .string(F.deviceID), "drawing_blob": .string(drawing), "strokes_blob": .string(strokes), "has_ink": .bool(true),
        ]
        if let conflictOf { data["conflict_of"] = .string(conflictOf) }
        return Change(entity: .annotationLayer, id: id, rev: 1, deleted: false, data: data)
    }

    private func attachment(_ id: String, of capture: String, _ sha256: String = F.abcSHA) -> Change {
        Change(entity: .attachment, id: id, rev: 1, deleted: false, data: [
            "id": .string(id), "capture_id": .string(capture), "role": .string("file"), "blob_sha256": .string(sha256),
            "cloud_policy": .string("local_only"),
        ])
    }

    private func artifact(_ id: String) -> Change {
        Change(entity: .artifact, id: id, rev: 1, deleted: false, data: ["id": .string(id), "content_blob": .string(F.abcSHA)])
    }

    private func row(_ entity: EntityName, _ id: String) -> Change {
        Change(entity: entity, id: id, rev: 1, deleted: false, data: ["id": .string(id)])
    }

    private func gone(_ entity: EntityName, _ id: String) -> Change {
        Change(entity: entity, id: id, rev: 2, deleted: true)
    }

    private func pull(_ changes: [Change], hasMore: Bool = false) throws {
        seq += 1
        try store.sync.beginPull()
        try store.sync.applyPage(ChangesPage(hubID: F.hubID, epoch: F.epoch, changes: changes, nextSince: seq, hasMore: hasMore))
    }

    private var cleanup: LocalCleanup {
        LocalCleanup(db: store.db, files: store.files, gate: Ungated(), now: { [clock = store.clock] in clock.now }, retentionDays: { 7 })
    }

    private func cleanUp() throws {
        try cleanup.auto()
        try cleanup.sweepUnnamed()
    }

    private func last() throws -> OutboxRow { try #require(try store.db.inkRows().last) }

    private func upload() throws { for blob in try store.sync.uploads() { try store.storeBlob(blob.sha256) } }

    private func capture() throws -> String {
        try store.captures.capture(
            origin: Origin(type: .import), files: [CaptureOutbox.Incoming.bytes(Data(F.abc.utf8), role: .file, filename: "a.pdf")]
        ) { CaptureOutbox.Placement(links: []) }
    }

    private func refusedCapture() throws -> String {
        let id = try capture()
        try upload()
        try store.sync.onResults([MutationResult(mutationID: store.commitOf(id), result: .rejected, reason: .schema)])
        return id
    }

    private func asked(_ id: String) throws -> CaptureOutbox.Refused {
        try #require(try store.captures.recent().first { $0.id == id }?.refused)
    }

    private func strokes(_ ids: Int...) -> Strokes {
        Strokes(pageBox: PageBox(w: 600, h: 800, rotation: 0), strokes: ids.map { n in
            Stroke(ink: .pen, color: "#000000ff", width: 2, points: [StrokePoint(x: Double(n) / 100, y: 0.1)])
        })
    }
}
