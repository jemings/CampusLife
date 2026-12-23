import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// What the user writes on a page, from the canvas to the Outbox and back (#17 PR5).
final class HandwritingTests {
    typealias F = StoreFixture

    static let slides = "%PDF-1.7 synthetic slides"
    static let device = "5b0d6d0e-2f4c-4a6e-9c5a-0a1b2c3d4e01"
    static let other = "5b0d6d0e-2f4c-4a6e-9c5a-0a1b2c3d4e02"

    let store: StoreFixture
    let page: InkPage
    var ink: Handwriting
    var seq: Int64 = 0
    var wrote = Counted()

    final class Counted: @unchecked Sendable { var times = 0 }

    init() throws {
        store = try StoreFixture()
        try store.sync.knowHub(hubID: F.hubID, epoch: F.epoch)
        page = InkPage(target: Self.sha(Self.slides), number: 1)
        ink = Self.open(store, wrote)
        try fetch(Self.slides)
    }

    // MARK: what the user writes

    @Test func theFirstSaveOfAPageMakesALayerAndTheNextGoesOnInIt() throws {
        let first = try #require(try write([1], from: nil))
        let one = try only()
        #expect(one.baseStrokes == nil && one.layer.id == first.layerID && one.layer.strokesBlob == first.strokes)
        #expect(one.layer.targetBlobSHA256 == page.target && one.layer.pageNumber == 1)
        #expect(try store.batch().isEmpty, "its Blobs are not up")
        try upload()
        #expect(try store.batch() == [one.mutationID])
        try takeAll()

        let second = try #require(try write([1, 2], from: first))
        try upload()
        let two = try save(try #require(try store.batch().first))
        #expect(two.layer.id == first.layerID && two.baseStrokes == first.strokes && two.layer.strokesBlob == second.strokes)
        #expect(wrote.times == 2)
    }

    @Test func nothingIsQueuedForAPageThatHoldsNothingOrNothingNew() throws {
        #expect(try write([], from: nil) == nil)
        let canvas = try #require(try write([1], from: nil))
        #expect(try write([1], from: canvas) == canvas)
        #expect(try rows().count == 1)
        #expect(wrote.times == 1)
    }

    /// One save waits for its answer and one for its turn, however much is written meanwhile.
    @Test func whatIsWrittenWhileASaveWaitsIsOneSaveMadeFromIt() throws {
        let first = try #require(try write([1], from: nil))
        try upload()
        let sent = try store.batch()
        var canvas = first
        var held: [String] = []
        for strokes in [[1, 2], [1, 2, 3], [2, 3]] {
            canvas = try #require(try write(strokes, from: canvas))
            held.append(try #require(try rows().last).mutationID)
        }
        try upload()

        #expect(try store.batch() == sent, "the first is not answered")
        #expect(try rows().count == 2)
        #expect(Set(held).count == 3, "another Mutation each time")
        #expect(try stored() == Set([drawing([1]), strokes([1]), drawing([2, 3]), strokes([2, 3])]), "the files of those in between went")
        try takeAll()
        let last = try save(try #require(try store.batch().first))
        #expect(last.baseStrokes == first.strokes && last.layer.strokesBlob == strokes([2, 3]) && last.mutationID == held.last)
    }

    @Test func aSaveThatMayHaveBeenSentIsNotReplaced() throws {
        let first = try #require(try write([1], from: nil))
        try upload()
        #expect(try store.state(of: try only().mutationID) == .pending)
        let before = try only()
        _ = try write([1, 2], from: first)
        #expect(try save(before.mutationID) == before)
    }

    @Test func whatIsUndoneBeforeItWentIsNotSent() throws {
        let first = try #require(try write([1], from: nil))
        try upload()
        let second = try #require(try write([1, 2], from: first))
        let third = try write([1], from: second)
        #expect(third == first)
        #expect(try rows().count == 1)
    }

    /// Two windows, or a canvas drawn from what was there before.
    @Test func whatWasNotMadeFromTheWaitingSaveDoesNotTakeItsPlace() throws {
        let first = try #require(try write([1], from: nil))
        try upload()
        _ = try write([1, 2], from: first)
        _ = try write([1, 3], from: first)
        try upload()
        #expect(try rows().map { $0.layer.strokesBlob } == [strokes([1]), strokes([1, 2]), strokes([1, 3])])
        #expect(try rows().map(\.baseStrokes) == [nil, first.strokes, first.strokes])
    }

    @Test func aPageDoesNotWaitForAnotherAndNothingElseWaitsForAPage() throws {
        _ = try write([1], from: nil)
        try upload()
        let sent = try store.batch()
        let item = try store.create("자료구조")
        _ = try write([2], on: InkPage(target: page.target, number: 2), from: nil)
        try upload()
        #expect(try store.batch() == sent + [item, try #require(try rows().last).mutationID])
    }

    /// The process dies after a save is queued, before anything went: all of it is there when the app starts again.
    @Test func whatWasWrittenIsThereAfterTheAppIsStartedAgain() throws {
        let first = try #require(try write([1], from: nil))
        try upload()
        let second = try #require(try write([1, 2], from: first))
        try reopen()
        let shown = try ink.shown(on: page)
        #expect(shown.canvas == second)
        #expect(shown.layers.map(\.strokes) == [strokes([1, 2])])
        #expect(try Data(contentsOf: try #require(try ink.file(second.strokes))) == file([1, 2]).written())
    }

    /// ④: the Hub kept the save as a sibling, so the canvas goes on in that one.
    @Test func theNextSaveNamesTheSiblingTheSaveBecame() throws {
        let first = try #require(try write([1], from: nil))
        try upload()
        let sent = try only().mutationID
        try take(sent)
        try pull([layer(first.layerID, [9]), layer(sent, [1], conflictOf: first.layerID)])

        _ = try write([1, 2], from: first)

        #expect(try rows().last?.layer.id == sent)
        #expect(try ink.shown(on: page).canvas?.layerID == sent)
    }

    @Test func aLayerOfTheFormerDeviceOrOfAnotherIsNotGoneOnWith() throws {
        try pull([layer("a", [1], by: Self.other)])
        #expect(try ink.shown(on: page).canvas == nil)
        #expect(try ink.shown(on: page).layers.map(\.isOwn) == [false])
    }

    // MARK: retry

    /// The Hub lost several saves of a page: they are asked for one by one, but go up together.
    @Test func aRestoredHubGetsEverySaveOfAPageInTwoRounds() throws {
        var canvas = try #require(try write([1], from: nil))
        try upload(); try takeAll()
        for strokes in [[1, 2], [1, 2, 3], [1, 2, 3, 4]] {
            canvas = try #require(try write(strokes, from: canvas))
            try upload(); try takeAll()
        }
        try pull([layer(canvas.layerID, [1, 2, 3, 4])])
        try store.sync.epochChanged(F.epoch2)
        let sent = try store.batch()
        #expect(sent.count == 4)

        try store.retry(sent[0], missing: [drawing([1]), strokes([1])])

        #expect(try store.batch().isEmpty, "the later ones build on it")
        #expect(try store.sync.uploads().count == 8)
        try upload()
        #expect(try store.batch() == sent)
    }

    /// A 404: the user purged the PDF, which took the session. Bytes sent first would bring it back.
    @Test func aLostUploadOfAnAskedForPDFAsksTheHubAgainBeforeAByteGoes() throws {
        _ = try write([1], from: nil)
        try upload()
        let save = try only().mutationID
        for _ in 0..<4 {
            try store.retry(save, missing: [page.target])
            #expect(try store.batch().isEmpty)
            try store.sync.onUpload(sha256: page.target, event: .sessionOpened)

            try store.sync.onUpload(sha256: page.target, event: .sessionLost)

            #expect(try store.sync.uploads().isEmpty)
            #expect(try store.batch() == [save])
        }
        try refuse(save, .linkTargetMissing)
        #expect(try store.sync.uploads().isEmpty)
        #expect(try ink.refused().count == 1)
    }

    @Test func aPDFAskedForInAnEarlierPassIsAskedForAgainFirst() throws {
        _ = try write([1], from: nil)
        try upload()
        let save = try only().mutationID
        try store.retry(save, missing: [page.target])
        #expect(try store.sync.uploads().map(\.sha256) == [page.target])

        try store.sync.askAgainForPDFs()

        #expect(try store.sync.uploads().isEmpty)
        #expect(try store.batch() == [save])
        #expect(try store.db.outbox(mutationID: save)?.retries == 0)
    }

    @Test func aLostUploadThatNobodyAskedForOpensAnew() throws {
        _ = try write([1], from: nil)
        try store.sync.onUpload(sha256: strokes([1]), event: .sessionOpened)
        try store.sync.onUpload(sha256: strokes([1]), event: .sessionLost)
        #expect(try store.db.blob(sha256: strokes([1]))?.state == TransferState.waiting.column)
    }

    @Test func aPDFACaptureStillHasToSendGoesUpWithoutAsking() throws {
        _ = try write([1], from: nil)
        try upload()
        let save = try only().mutationID
        try store.retry(save, missing: [page.target])
        _ = try store.sealedCapture(Self.slides)
        try store.sync.onUpload(sha256: page.target, event: .sessionOpened)
        try store.sync.onUpload(sha256: page.target, event: .sessionLost)
        #expect(try store.sync.uploads().map(\.sha256) == [page.target])
    }

    // MARK: adopt

    @Test func anAdoptedLayerIsGoneOnWithAsTheUserSawIt() throws {
        let (canvas, adopt) = try adopted([5, 6])
        #expect(try store.batch() == [adopt])
        let shown = try ink.shown(on: page)
        #expect(shown.canvas == canvas && shown.layers.map(\.id) == [canvas.layerID])
        #expect(shown.layers[0].strokes == strokes([5, 6]) && shown.layers[0].isOwn)

        let second = try #require(try write([5, 6, 7], from: canvas))
        #expect(second.layerID == canvas.layerID)
        try upload()
        #expect(try store.batch() == [adopt], "the save waits for the copy")
        try take(adopt)
        let next = try save(try #require(try store.batch().first))
        #expect(next.baseStrokes == strokes([5, 6]) && next.layer.strokesBlob == strokes([5, 6, 7]))
        #expect(try store.batch().count == 1, "the copy as seen stays here")
    }

    @Test func aRefusedAdoptGivesWayToTheCopyAsSeenAheadOfWhatWaits() throws {
        let (canvas, adopt) = try adopted([5])
        _ = try write([5, 6], from: canvas)
        try upload()
        try refuse(adopt, .linkTargetMissing)

        let copy = try save(try #require(try store.batch().first))
        #expect(copy.layer.id == canvas.layerID && copy.layer.strokesBlob == strokes([5]))
        #expect(try store.state(of: adopt) == nil)
        #expect(try store.batch().count == 1)
        try take(copy.mutationID)
        #expect(try save(try #require(try store.batch().first)).layer.strokesBlob == strokes([5, 6]))
    }

    /// The Hub is restored twice: the adopt gave way after the first, and nothing answers for it after the second.
    @Test func theCopyAsSeenGoesAgainWithoutTheAdoptThatGaveWayAndWhatIsBehindItToo() throws {
        let (canvas, adopt) = try adopted([5])
        try refuse(adopt, .linkTargetMissing)
        let copy = try #require(try store.batch().first)
        try take(copy)
        try pull([layer(canvas.layerID, [5])])
        let next = try #require(try write([5, 6], from: canvas))
        try upload()

        try store.sync.epochChanged(F.epoch2)

        #expect(try store.batch().first == copy)
        try take(copy)
        #expect(try save(try #require(try store.batch().first { $0 != copy })).layer.strokesBlob == next.strokes)
    }

    @Test func anAdoptTheHubCannotReadGivesWayToo() throws {
        let (_, adopt) = try adopted([5])
        try store.sync.refuse(mutationID: adopt)
        #expect(try store.state(of: adopt) == nil)
        #expect(try save(try #require(try store.batch().first)).layer.strokesBlob == strokes([5]))
    }

    /// The restored Hub has an older look of the original and copies that. What the user adopted goes behind it.
    @Test(arguments: [true, false])
    func afterARestoreTheCopyAsSeenGoesBehindAnAdoptTheHubMadeAnew(wasTaken: Bool) throws {
        let (canvas, adopt) = try adopted([5, 6])
        if wasTaken {
            try take(adopt)
            try pull([layer(canvas.layerID, [5, 6])])
        }
        let item = try store.create("자료구조")
        try store.sync.epochChanged(F.epoch2)

        #expect(try store.batch() == (wasTaken ? [adopt] : [adopt]), "a batch ends with an adopt")
        try take(adopt)
        let copy = try save(try #require(try store.batch().first { $0 != item }))
        #expect(copy.isCopyAsSeen && copy.layer.id == canvas.layerID && copy.layer.strokesBlob == strokes([5, 6]))
    }

    @Test func aRestoredHubThatRemembersTheAdoptDoesNotGetTheCopyAsSeen() throws {
        let (canvas, adopt) = try adopted([5, 6])
        try take(adopt)
        try pull([layer(canvas.layerID, [5, 6])])
        try store.sync.epochChanged(F.epoch2)
        try remember(adopt)
        #expect(try store.batch().isEmpty)
        try pull([layer(canvas.layerID, [5, 6])])
        try store.sync.epochChanged(F.epoch)
        #expect(try store.batch() == [adopt], "it is kept for the next restore")
        try take(adopt)
        #expect(try store.batch().count == 1)
    }

    @Test func theCopyAsSeenIsForgottenWithItsAdopt() throws {
        let (canvas, adopt) = try adopted([5])
        try store.clock.advance(days: SyncStore.sentRetentionDays + 1)
        try store.sync.forgetSent()
        #expect(try inkRows() == 2, "the adopt was never sent")
        try take(adopt)
        try pull([layer(canvas.layerID, [5])])
        try store.clock.advance(days: SyncStore.sentRetentionDays + 1)
        try store.sync.forgetSent()
        #expect(try inkRows() == 0)
    }

    @Test func aCopyThatCameWithOtherStrokesIsTheOneSeenOnceItIsGoneOnWith() throws {
        let (canvas, adopt) = try adopted([5])
        try take(adopt)
        try pull([layer(canvas.layerID, [5, 6])])
        let shown = try #require(try ink.shown(on: page).layers.first)
        let files = try written([5, 6])

        let now = try ink.goOn(in: shown, drawing: files.0, strokes: files.1)

        #expect(now == Handwriting.Canvas(layerID: canvas.layerID, strokes: strokes([5, 6])))
        #expect(try rows().map { $0.layer.strokesBlob } == [strokes([5, 6])])
        try store.sync.epochChanged(F.epoch2)
        try take(adopt)
        #expect(try save(try #require(try store.batch().first)).layer.strokesBlob == strokes([5, 6]))
    }

    /// A copy as seen that a Hub took made a layer of its own, so it goes again beside the later one.
    @Test func aCopyAsSeenAHubTookStaysBesideTheLaterOne() throws {
        let (canvas, adopt) = try adopted([5, 6])
        try store.sync.epochChanged(F.epoch2)
        try take(adopt)
        let first = try #require(try store.batch().first)
        try take(first)
        try pull([layer(canvas.layerID, [5]), layer(first, [5, 6], conflictOf: canvas.layerID)])
        let shown = try #require(try ink.shown(on: page).layers.first { $0.id == canvas.layerID })
        let files = try written([5])
        _ = try ink.goOn(in: shown, drawing: files.0, strokes: files.1)
        #expect(try rows().map { $0.layer.strokesBlob } == [strokes([5, 6]), strokes([5])])
    }

    @Test func aLayerANewerAppWroteIsNotGoneOnWith() throws {
        try pull([layer("a", [5], by: Self.other)])
        let source = try #require(try ink.shown(on: page).layers.first)
        let file = store.root.appending(path: "newer.json")
        for newer in [#"{"v":2,"page_box":{"w":1,"h":1,"rotation":0},"strokes":[]}"#,
                      #"{"v":1,"page_box":{"w":1,"h":1,"rotation":0},"strokes":[],"notes":[]}"#] {
            try Data(newer.utf8).write(to: file)
            #expect(throws: Handwriting.NewerThanThisApp.self) { try ink.adopt(source, drawing: file, strokes: file) }
        }
        #expect(try rows().isEmpty)
    }

    @Test func filesThatAreNotTheLayersAreNotAdopted() throws {
        try pull([layer("a", [5], by: Self.other)])
        let source = try #require(try ink.shown(on: page).layers.first)
        let files = try written([6])
        #expect(throws: StoreError.self) { try ink.adopt(source, drawing: files.0, strokes: files.1) }
        #expect(try rows().isEmpty && stored().isEmpty)
    }

    // MARK: resolve

    @Test(arguments: LayerKept.allCases)
    func theChoiceIsShownAtOnceAndNamesWhatThePageShowed(keep: LayerKept) throws {
        try pull([layer("a", [1]), layer("b", [2], conflictOf: "a")])
        let conflict = try #require(try ink.shown(on: page).conflicts.first)
        try ink.resolve(conflict.sibling, conflict.original, keep: keep)

        let body = try #require(try store.sync.nextBatch().first).body
        guard case .resolveLayer(let sent) = try WireJSON.decode(Mutation.self, from: Data(body.utf8)) else { throw StoreError.corrupt(body) }
        #expect(sent.siblingID == "b" && sent.siblingStrokes == strokes([2]) && sent.originalID == "a" && sent.originalStrokes == strokes([1]))
        let shown = try ink.shown(on: page)
        #expect(shown.conflicts.isEmpty)
        #expect(shown.layers.map(\.id) == (keep == .both ? ["a", "b"] : keep == .sibling ? ["b"] : ["a"]))
    }

    // MARK: refused

    @Test func aRefusedSaveIsToldOfWithItsFilesUntilTheUserSavesItAgain() throws {
        let first = try #require(try write([1], from: nil))
        try upload()
        try refuse(try only().mutationID, .linkTargetMissing)
        try store.clock.advance(days: 1000)
        try store.sync.forgetSent()
        try pull([])
        try clean()

        let told = try #require(try ink.refused().first)
        #expect(told.page == page && told.refusal == .reason(.linkTargetMissing) && told.text.contains("완전히 지워졌습니다"))
        #expect(try ink.shown(on: page).refused == [told])
        #expect(try ink.file(told.strokes) != nil && ink.file(told.drawing) != nil)

        let again = try #require(try ink.saveAgain(told.seq))
        #expect(again.layerID != first.layerID && again.strokes == first.strokes)
        #expect(try ink.refused().isEmpty)
        let sent = try save(try #require(try store.batch().first))
        #expect(sent.baseStrokes == nil && sent.layer.id == again.layerID)
        #expect(try ink.saveAgain(told.seq) == nil)
    }

    @Test func ofRefusedSavesMadeOneFromAnotherTheLastIsToldOf() throws {
        let first = try #require(try write([1], from: nil))
        try upload()
        _ = try write([1, 2], from: first)
        try upload()
        try refuse(try #require(try store.batch().first), .linkTargetMissing)
        #expect(try ink.refused().isEmpty, "the next holds it, and is on its way")
        try refuse(try #require(try store.batch().first), .linkTargetMissing)

        #expect(try ink.refused().map(\.strokes) == [strokes([1, 2])])
        #expect(try Rejected(db: store.db).shown().count == 1)
        #expect(try ink.discard(try #require(try ink.refused().first).seq))
        #expect(try rows().isEmpty && stored().isEmpty)
    }

    @Test func aRefusedSaveGoesOnceTheHubTookOneMadeFromIt() throws {
        let first = try #require(try write([1], from: nil))
        try upload()
        _ = try write([1, 2], from: first)
        try upload()
        try refuse(try #require(try store.batch().first), .schema)
        try take(try #require(try store.batch().first))
        #expect(try rows().map { $0.layer.strokesBlob } == [strokes([1, 2])])
        #expect(try ink.refused().isEmpty)
    }

    @Test func theGeneralListDropsRefusedHandwritingWithWhatItWasMadeFrom() throws {
        let first = try #require(try write([1], from: nil))
        try upload()
        _ = try write([1, 2], from: first)
        try upload()
        for _ in 0..<2 { try refuse(try #require(try store.batch().first), .deleted) }
        let rejected = Rejected(db: store.db)
        #expect(try rejected.discard(try #require(try rejected.shown().first).seq))
        #expect(try rows().isEmpty)
        try pull([])
        try clean()
        #expect(try stored().isEmpty)
    }

    // MARK: purge

    @Test func aPurgedPDFTakesTheHandwritingKeptAsSentWithIt() throws {
        let (canvas, adopt) = try adopted([5])
        try take(adopt)
        _ = try write([5, 6], from: canvas)
        try upload(); try takeAll()
        try pull([layer(canvas.layerID, [5, 6])])
        #expect(try inkRows() == 3 && store.copies.holds(page.target))

        try pull([gone(canvas.layerID), gone("source")])
        try clean()

        #expect(try inkRows() == 0)
        #expect(try stored().isEmpty)
        #expect(store.copies.copy(page.target) == nil)
        try store.sync.epochChanged(F.epoch2)
        #expect(try store.batch().isEmpty)
    }

    @Test func whatIsStillToGoOnAPurgedPDFStaysAndIsToldOf() throws {
        let first = try #require(try write([1], from: nil))
        try upload(); try takeAll()
        _ = try write([1, 2], from: first)
        try upload()
        try pull([gone(first.layerID)])
        #expect(try rows().map { $0.layer.strokesBlob } == [strokes([1, 2])])
        try refuse(try #require(try store.batch().first), .deleted)
        #expect(try ink.refused().count == 1)
    }

    // MARK: the Hub

    @Test func anotherHubGetsWhatIsUnsentAndTheCopyAsSeenOfAnUnsentAdopt() throws {
        let (canvas, adopt) = try adopted([5])
        try store.sync.changeHub()
        #expect(store.copies.copy(page.target) != nil, "the new Hub will ask for the PDF")
        try store.sync.knowHub(hubID: F.otherHubID, epoch: F.epoch2)
        #expect(try store.batch() == [adopt])
        try refuse(adopt, .linkTargetMissing)
        #expect(try save(try #require(try store.batch().first)).layer.id == canvas.layerID)
    }

    @Test func handwritingAnOldHubDoesNotApplyStaysAndTheRestGoes() throws {
        _ = try write([1], from: nil)
        try upload()
        let item = try store.create("자료구조")
        #expect(try store.sync.nextBatch(withholding: [layerSave]).map(\.mutationID) == [item])
        #expect(try store.sync.firstPending(withholding: [layerSave]) == item)
        #expect(try store.sync.hasInkToSend())
    }

    // MARK: helpers

    static func open(_ store: StoreFixture, _ wrote: Counted) -> Handwriting {
        Handwriting(db: store.db, files: store.files, copies: store.copies, deviceID: { device }, wrote: { wrote.times += 1 })
    }

    private func reopen() throws {
        try store.reopen()
        ink = Self.open(store, wrote)
    }

    /// Synthetic strokes, one short line each.
    private func file(_ strokes: [Int]) -> Strokes {
        Strokes(pageBox: PageBox(w: 600, h: 800, rotation: 0), strokes: strokes.map { n in
            let x = Double(n) / 100
            return Stroke(ink: .pen, color: "#000000ff", width: 2, points: [StrokePoint(x: x, y: 0.1), StrokePoint(x: x, y: 0.2)])
        })
    }

    private func strokes(_ strokes: [Int]) -> String {
        Self.sha((try? file(strokes).written()) ?? Data())
    }

    private func drawingFile(_ strokes: [Int]) -> Data { Data("synthetic drawing \(strokes)".utf8) }
    private func drawing(_ strokes: [Int]) -> String { Self.sha(drawingFile(strokes)) }

    private func write(_ strokes: [Int], on other: InkPage? = nil, from canvas: Handwriting.Canvas?) throws -> Handwriting.Canvas? {
        try ink.save(file(strokes), drawing: drawingFile(strokes), on: other ?? page, from: canvas)
    }

    /// The files of a layer, as fetched.
    private func written(_ strokes: [Int]) throws -> (URL, URL) {
        let (one, two) = (store.root.appending(path: "drawing"), store.root.appending(path: "strokes"))
        try drawingFile(strokes).write(to: one)
        try file(strokes).written().write(to: two)
        return (one, two)
    }

    /// Goes on in a layer of another device, and gives the adopt's mutation_id.
    private func adopted(_ strokes: [Int]) throws -> (Handwriting.Canvas, String) {
        try pull([layer("source", strokes, by: Self.other)])
        try fetch(Self.slides)
        let files = try written(strokes)
        let canvas = try ink.adopt(try #require(try ink.shown(on: page).layers.first), drawing: files.0, strokes: files.1)
        return (canvas, try #require(try store.db.inkRows().first { $0.op == layerAdopt }).mutationID)
    }

    private func upload() throws {
        for blob in try store.sync.uploads() { try store.storeBlob(blob.sha256) }
    }

    private func take(_ mutationID: String) throws {
        try store.answer(mutationID, .applied)
    }

    private func takeAll() throws {
        for mutation in try store.batch() { try take(mutation) }
    }

    private func refuse(_ mutationID: String, _ reason: RejectReason) throws {
        try store.sync.onResults([MutationResult(mutationID: mutationID, result: .rejected, reason: reason)])
    }

    private func remember(_ mutationID: String) throws {
        let first = FirstResult(mutationID: mutationID, result: .applied)
        try store.sync.onResults([MutationResult(mutationID: mutationID, result: .duplicate, original: first)])
    }

    private func pull(_ changes: [Change]) throws {
        seq += 1
        try store.sync.beginPull()
        try store.sync.applyPage(store.lastPage(cursor: seq, changes))
    }

    private func clean() throws {
        try LocalCleanup(db: store.db, files: store.files, gate: Ungated(), now: { self.store.clock.now }, retentionDays: { 7 }).sweepUnnamed()
    }

    private func layer(_ id: String, _ strokes: [Int], by device: String = device, conflictOf: String? = nil) -> Change {
        var data: [String: JSONValue] = [
            "id": .string(id), "rev": .integer(1), "target_blob_sha256": .string(page.target), "page_number": .integer(1),
            "author_device_id": .string(device), "drawing_blob": .string(drawing(strokes)),
            "strokes_blob": .string(self.strokes(strokes)), "has_ink": .bool(true),
        ]
        if let conflictOf { data["conflict_of"] = .string(conflictOf) }
        return Change(entity: .annotationLayer, id: id, rev: 1, deleted: false, data: data)
    }

    private func gone(_ id: String) -> Change {
        Change(entity: .annotationLayer, id: id, rev: 2, deleted: true)
    }

    private func rows() throws -> [SaveLayer] {
        try store.db.inkRows().compactMap(\.savedLayer)
    }

    private func inkRows() throws -> Int { try store.db.inkRows().count }

    private func only() throws -> SaveLayer {
        let rows = try rows()
        return try #require(rows.count == 1 ? rows.first : nil)
    }

    private func save(_ mutationID: String) throws -> SaveLayer {
        try #require(try store.db.outbox(mutationID: mutationID)?.savedLayer)
    }

    private func stored() throws -> Set<String> { try store.files.stored() }

    private func fetch(_ content: String) throws {
        _ = try store.copies.fetching(Self.sha(content)) { fetch in
            try fetch.writePart(from: 0) { try $0.write(contentsOf: Data(content.utf8)) }
            return try fetch.promote()
        }
    }

    static func sha(_ content: String) -> String { sha(Data(content.utf8)) }

    static func sha(_ content: Data) -> String {
        var digest = SHA256()
        digest.update(content)
        return digest.hex()
    }
}
