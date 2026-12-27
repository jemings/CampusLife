import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// What the user writes on a page, from the canvas to the Outbox and back (#17 PR5).
final class HandwritingTests {
    typealias F = StoreFixture

    static let slides = "%PDF-1.7 synthetic slides"
    static let device = StoreFixture.deviceID
    static let other = "5b0d6d0e-2f4c-4a6e-9c5a-0a1b2c3d4e02"

    let store: StoreFixture
    let page: InkPage
    var ink: Handwriting
    var seq: Int64 = 0
    var wrote = Counted()

    final class Counted: @unchecked Sendable { var times = 0 }
    final class Vault: @unchecked Sendable { var deviceID: String? }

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

    /// The Hub took the save before it was restored, so it may know its strokes again after the next restore.
    @Test func aSaveAHubAnsweredIsNotReplacedWhileItIsHeldAgain() throws {
        let first = try #require(try write([1], from: nil))
        try upload(); try takeAll()
        try pull([layer(first.layerID, [1])])
        try store.sync.epochChanged(F.epoch2)
        let sent = try only()
        try store.retry(sent.mutationID, missing: [page.target])

        _ = try write([1, 2], from: first)

        #expect(try rows().map(\.mutationID).first == sent.mutationID)
        #expect(try rows().map { $0.layer.strokesBlob } == [strokes([1]), strokes([1, 2])])
        #expect(try rows().last?.baseStrokes == first.strokes)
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

    /// conflict_of names roots only, and no layer of another root's takes a save.
    @Test func aSaveOfAnOlderLookStandsBesideItsOwnRoot() throws {
        let (root, sibling, other) = ("10000000-0000-4000-8000-000000000001", "20000000-0000-4000-8000-000000000002", "30000000-0000-4000-8000-000000000003")
        try pull([layer(root, [1]), layer(sibling, [1, 2, 3], conflictOf: root), layer(other, [1, 2])])

        _ = try write([1, 2, 4], from: Handwriting.Canvas(layerID: sibling, strokes: strokes([1, 2])))

        let shown = try ink.shown(on: page).layers
        let new = try #require(shown.first { ![root, sibling, other].contains($0.id) })
        #expect(new.conflictOf == root && new.strokes == strokes([1, 2, 4]))
        #expect(shown.first { $0.id == other }?.strokes == strokes([1, 2]))
    }

    /// Before the Hub answers the page shows what the Hub makes of them, a layer and its sibling, and no stroke is out of sight.
    @Test(arguments: [false, true]) func twoSavesFromTheSameStrokesShowAsTheHubMakesThem(whileAPassRuns: Bool) throws {
        let first = try #require(try write([1], from: nil))
        try upload(); try takeAll()
        try pull([layer(first.layerID, [1])])
        let own = ink
        if whileAPassRuns { ink = Handwriting(db: store.db, files: store.files, copies: store.copies, gate: PassRuns(), deviceID: { Self.device }) }
        _ = try write([1, 2], from: first)
        _ = try write([1, 3], from: first)
        let before = try ink.shown(on: page).layers
        #expect(Set(before.map(\.strokes)) == [strokes([1, 2]), strokes([1, 3])])
        ink = own

        try store.sync.queueWrittenInk()
        let sibling = try #require(try rows().last).mutationID
        try upload(); try takeAll()
        try pull([layer(first.layerID, [1, 2]), layer(sibling, [1, 3], conflictOf: first.layerID)])

        #expect(try ink.shown(on: page).layers == before)
    }

    /// A restored Hub may hold more than the first saves it gets again: those are no layers of their own.
    @Test(arguments: [1, 2, 3]) func whatARestoredHubHasTakenAlreadyIsNoSibling(holds count: Int) throws {
        var canvas = try write([1], from: nil)
        try upload(); try takeAll()
        for last in 2...3 {
            canvas = try write(Array(1...last), from: canvas)
            try upload(); try takeAll()
        }
        let id = try #require(canvas).layerID
        try store.sync.epochChanged(F.epoch2)
        try pull([layer(id, Array(1...count))])
        #expect(try store.db.inkRows(in: unsentStates).count == 3)

        let shown = try ink.shown(on: page).layers

        #expect(shown.map(\.id) == [id] && shown.first?.strokes == strokes([1, 2, 3]))
    }

    /// The same where the first of them goes on from a layer the feed had, so no save starts the layer anew.
    @Test func whatARestoredHubHasTakenOfALayerFromTheFeedIsNoSibling() throws {
        let id = UUID().uuidString.lowercased()
        try pull([layer(id, [1])])
        var canvas: Handwriting.Canvas? = Handwriting.Canvas(layerID: id, strokes: strokes([1]))
        for last in 2...4 {
            canvas = try write(Array(1...last), from: canvas)
            try upload(); try takeAll()
        }
        try store.sync.epochChanged(F.epoch2)
        try pull([layer(id, [1, 2, 3])])
        #expect(try store.db.inkRows(in: unsentStates).count == 3)

        let shown = try ink.shown(on: page).layers

        #expect(shown.map(\.id) == [id] && shown.first?.strokes == strokes([1, 2, 3, 4]))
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

    // MARK: handwriting carried to another edition (decision 17)

    private func secondEdition() throws -> InkPage {
        try fetch("%PDF-1.7 synthetic slides, second edition")
        return InkPage(target: Self.sha("%PDF-1.7 synthetic slides, second edition"), number: 1)
    }

    /// The copy has the strokes and the author of the layer it was made of, on another PDF. It is written on as it comes,
    /// while a save on the old edition still waits: each save is of its own layer and goes from its own strokes.
    @Test func aCarriedCopyIsGoneOnInAtOnceBesideWhatWaitsOnTheOldEdition() throws {
        let new = try secondEdition()
        let first = try #require(try write([1], from: nil))
        try upload(); try takeAll()
        try pull([layer(first.layerID, [1])])
        _ = try write([1, 2], from: first)
        try pull([layer("copy", [1], on: new)])

        let shown = try ink.shown(on: new)
        #expect(shown.layers.map(\.id) == ["copy"] && shown.layers.first?.isOwn == true)
        #expect(shown.canvas == Handwriting.Canvas(layerID: "copy", strokes: strokes([1])))
        let onCopy = try write([1, 3], on: new, from: shown.canvas)
        try upload()
        _ = try write([1, 3, 4], on: new, from: onCopy)
        try upload()

        let sent = try rows().suffix(3)
        #expect(sent.map(\.layer.id) == [first.layerID, "copy", "copy"])
        #expect(sent.map(\.layer.targetBlobSHA256) == [page.target, new.target, new.target])
        #expect(sent.map(\.baseStrokes) == [strokes([1]), strokes([1]), strokes([1, 3])])
        #expect(try sendAll() == [strokes([1, 2]), strokes([1, 3]), strokes([1, 3, 4])])
        #expect(try ink.shown(on: page).layers.map(\.strokes) == [strokes([1, 2])])
        #expect(try ink.shown(on: new).layers.map(\.strokes) == [strokes([1, 3, 4])])
    }

    @Test func aCarriedCopyAndWhatWasWrittenThereAreBothDrawnAndOneIsGoneOnIn() throws {
        let new = try secondEdition()
        try pull([layer("mine", [1]), layer("there", [5], on: new), layer("copy", [1], on: new)])

        let shown = try ink.shown(on: new)
        #expect(Set(shown.layers.map(\.id)) == ["there", "copy"])
        let canvas = try #require(shown.canvas)
        let had = canvas.layerID == "copy" ? [1] : [5]
        _ = try write(had + [2], on: new, from: canvas)

        #expect(try only().layer.id == canvas.layerID)
        #expect(Set(try ink.shown(on: new).layers.map(\.strokes)) == [strokes(had + [2]), strokes(had == [1] ? [5] : [1])])
        #expect(try ink.shown(on: page).layers.map(\.strokes) == [strokes([1])])
    }

    // MARK: which of this device's own layers the pen goes on in

    /// The copy of what this device wrote comes to a page it had written on. Gives the layer it wrote there.
    private func carriedOntoOwn(_ new: InkPage) throws -> String {
        let there = try #require(try write([5], on: new, from: nil))
        try upload(); try takeAll()
        try pull([layer(there.layerID, [5], on: new), layer("copy", [1, 2], on: new)])
        return there.layerID
    }

    private func pick(_ id: String, on page: InkPage) throws -> Handwriting.Canvas? {
        let layer = try #require(try ink.shown(on: page).layers.first { $0.id == id })
        #expect(try ink.pick(layer))
        return try ink.shown(on: page).canvas
    }

    /// All of what came is written on and erased, though the page had this device's own before.
    @Test func thePenGoesOnInTheLayerTheUserPicksAndTheNextTimeToo() throws {
        let new = try secondEdition()
        let there = try carriedOntoOwn(new)
        #expect(try ink.shown(on: new).canvas?.layerID == there, "by default the one written last")
        let queued = try inkRows()

        let canvas = try #require(try pick("copy", on: new))
        #expect(canvas == Handwriting.Canvas(layerID: "copy", strokes: strokes([1, 2])))
        #expect(try inkRows() == queued && store.batch().isEmpty, "a pick sends nothing")
        #expect(try ink.ink(on: new).own == "copy")
        let erased = try write([1], on: new, from: canvas)
        try upload(); try takeAll()
        try reopen()
        #expect(try ink.shown(on: new).canvas == erased, "it is the one written last now")
        _ = try write([], on: new, from: erased)
        #expect(try rows().last?.layer.id == "copy" && rows().last?.layer.strokesBlob == strokes([]))
        #expect(try ink.shown(on: new).layers.first { $0.id == there }?.strokes == strokes([5]))
    }

    @Test func whatIsNotSentYetStaysInTheLayerItWasWrittenOnAsThePickChanges() throws {
        let new = try secondEdition()
        let there = try carriedOntoOwn(new)
        let open = try #require(try write([5, 6], on: new, from: ink.shown(on: new).canvas))
        let canvas = try pick("copy", on: new)
        _ = try write([1, 2, 3], on: new, from: canvas)
        // a stroke of the canvas before, which came late
        _ = try write([5, 6, 7], on: new, from: open)
        #expect(try ink.shown(on: new).canvas?.layerID == there, "the pick was over once it was written on")
        try upload()
        var sent: [[String?]] = []
        while let next = try store.batch().first {
            let save = try save(next)
            sent.append([save.layer.id, save.baseStrokes, save.layer.strokesBlob])
            try take(next)
            try upload()
        }
        #expect(sent == [
            [there, strokes([5]), strokes([5, 6])], ["copy", strokes([1, 2]), strokes([1, 2, 3])], [there, strokes([5, 6]), strokes([5, 6, 7])],
        ])
        #expect(try ink.shown(on: new).conflicts.isEmpty && ink.shown(on: new).layers.count == 2)
    }

    @Test func afterBothOfTwoWereKeptEitherIsWrittenOnAndErased() throws {
        let first = try #require(try write([1], from: nil))
        try upload(); try takeAll()
        let sibling = try twoWindows(from: first)
        try pull([layer(first.layerID, [1, 2]), layer(sibling, [1, 3], conflictOf: first.layerID)])
        try choose(.both, [sibling, first.layerID])
        try pull([layer(first.layerID, [1, 2]), layer(sibling, [1, 3])])
        for (id, had) in [(first.layerID, [1, 2]), (sibling, [1, 3])] {
            let canvas = try #require(try pick(id, on: page))
            #expect(canvas == Handwriting.Canvas(layerID: id, strokes: strokes(had)))
            _ = try write([], from: canvas)
            try upload(); try takeAll()
        }
        #expect(try ink.shown(on: page).layers.map(\.strokes) == [strokes([]), strokes([])])
    }

    @Test func onlyALayerOfItsOwnThatIsAsTheUserSawItIsPicked() throws {
        let new = try secondEdition()
        _ = try carriedOntoOwn(new)
        try pull([layer("theirs", [8], by: Self.other, on: new)])
        let shown = try ink.shown(on: new).layers
        let (copy, theirs) = (try #require(shown.first { $0.id == "copy" }), try #require(shown.first { $0.id == "theirs" }))
        #expect(try !ink.pick(theirs))
        try pull([layer("copy", [1, 9], on: new)])
        #expect(try !ink.pick(copy))
        #expect(try ink.shown(on: new).canvas?.layerID != "copy")
    }

    /// Two layers may hold the same strokes, as after an accept onto a page the user had copied by hand.
    @Test func ofTwoLayersWithTheSameStrokesTheOnePickedIsGoneOnIn() throws {
        try pull([layer("a", [1]), layer("b", [1]), layer("c", [1])])
        for id in ["b", "c", "a"] {
            #expect(try pick(id, on: page)?.layerID == id)
        }
    }

    /// The layer the user made last by such an act is the one to go on in, whatever was picked before.
    @Test func goingOnInAnotherDevicesLayerOrSavingRefusedHandwritingAgainEndsAPick() throws {
        let first = try #require(try write([1], from: nil))
        try upload()
        try refuse(try #require(try store.batch().first), .schema)
        try pull([layer("a", [2]), layer("b", [3]), layer("source", [4], by: Self.other)])
        _ = try pick("b", on: page)
        guard case .saved(let again) = try ink.saveAgain(refusedFirst()) else { Issue.record("not saved again"); return }
        #expect(again.layerID != first.layerID)
        #expect(try ink.shown(on: page).canvas == again)
        _ = try pick("a", on: page)
        let files = try written([4])
        let source = try #require(try ink.shown(on: page).layers.first { $0.id == "source" })
        let copy = try #require(try ink.adopt(source, drawing: files.0, strokes: files.1).done)
        #expect(try ink.shown(on: page).canvas == copy)
    }

    @Test func thePageSaysHowManyMoreOfItsOwnThereAreAndTheMattersShowThem() throws {
        let new = try secondEdition()
        let there = try #require(try write([5], on: new, from: nil))
        #expect(try ink.ink(on: new).pickable == 0 && ink.matters(on: new).own.isEmpty)
        try upload(); try takeAll()
        try pull([layer(there.layerID, [5], on: new), layer("copy", [1], on: new), layer("theirs", [8], by: Self.other, on: new)])
        #expect(try ink.ink(on: new).pickable == 1)
        var matters = try ink.matters(on: new)
        #expect(Set(matters.own.map(\.id)) == [there.layerID, "copy"] && matters.goesOnIn == there.layerID)
        #expect(matters.others.map(\.id) == ["theirs"])

        // erased, it is where the pen is still, and no one to go on in from the other
        _ = try write([], on: new, from: there)
        matters = try ink.matters(on: new)
        #expect(matters.own.first { $0.id == there.layerID }?.look == .some(nil) && matters.own.count == 2)
        _ = try pick("copy", on: new)
        #expect(try ink.ink(on: new).pickable == 0 && ink.matters(on: new).own.isEmpty)
    }

    // MARK: the accept of a carry and the handwriting before it

    private var review: Review { Review(db: store.db, files: store.files, copies: store.copies) }

    /// The feed as a pull brings it, with the Suggestion to carry the handwriting of page to new. Accepted, it gives its
    /// mutation_id.
    private func accepted(to new: InkPage, besides changes: [Change] = []) throws -> String {
        let (id, data) = Self.carry(from: page.target, to: new.target)
        try pull(changes + [Change(entity: .suggestion, id: id, rev: 1, deleted: false, data: data)])
        #expect(try review.accept(id))
        return try #require(try store.db.lastOutbox(entity: "suggestion", entityID: id)).mutationID
    }

    private static func carry(from: String, to: String) -> (String, [String: JSONValue]) {
        let id = newID()
        return (id, [
            "id": .string(id), "source_artifact_id": .string(newID()), "action": .string("carry_ink"),
            "proposed": .object(["from": .string(from), "to": .string(to)]), "evidence": .array([]),
            "fingerprint": .string(to), "state": .string("open"),
        ])
    }

    /// Handwriting on the old edition and the accept after it, both taken, and the Hub restored from before.
    private func carriedAndRestored() throws -> (ink: String, accept: String) {
        let new = try secondEdition()
        let first = try #require(try write([1], from: nil))
        try upload(); try takeAll()
        let accept = try accepted(to: new, besides: [layer(first.layerID, [1])])
        #expect(try store.batch() == [accept])
        try takeAll()
        try pull([])
        try store.sync.epochChanged(F.epoch2)
        return (try #require(try store.db.inkRows().first).mutationID, accept)
    }

    /// The Hub copies the handwriting it holds as it accepts.
    @Test func anAcceptThatGoesAgainAfterARestoreWaitsForTheHandwritingThatWasBeforeIt() throws {
        let (ink, accept) = try carriedAndRestored()
        #expect(try store.batch() == [ink])
        try store.retry(ink, missing: [strokes([1]), drawing([1]), page.target])
        #expect(try store.batch().isEmpty, "the accept goes while the handwriting waits for its files")
        try upload()
        #expect(try store.batch() == [ink])
        try take(ink)
        #expect(try store.batch() == [accept])
    }

    @Test func aSecondRestoreBeforeTheFeedIsReadAgainOrBeforeTheAnswerToTheAcceptChangesNothingOfIt() throws {
        let (ink, accept) = try carriedAndRestored()
        try store.sync.epochChanged(F.epoch)
        #expect(try store.batch() == [ink])
        try take(ink)
        try take(accept)
        try store.sync.epochChanged(F.epoch2)
        #expect(try store.batch() == [ink])
        try take(ink)
        #expect(try store.batch() == [accept])
    }

    // PR #276 review 2, rows 1 and 2: what stands behind a waiting accept and rests on it, or on what it copies, waits too

    /// The mutation_id of the accept of the Suggestion id.
    private func acceptOf(_ id: String) throws -> String {
        try #require(try store.db.lastOutbox(entity: "suggestion", entityID: id)).mutationID
    }

    private func lastInk(_ op: String) throws -> String {
        try #require(try store.db.inkRows().last { $0.op == op }).mutationID
    }

    /// The layer the last adopt made.
    private func adoptedLayer() throws -> String {
        try #require(try store.db.inkRows().last { $0.op == layerAdopt }).entityID
    }

    /// Three editions, both cards accepted with handwriting on the first not sent yet. Gives the save and the accepts.
    private func chain() throws -> (ink: String, first: String, second: String) {
        let new = try secondEdition(), third = Self.sha("a third edition")
        let (one, two) = (Self.carry(from: page.target, to: new.target), Self.carry(from: new.target, to: third))
        try pull([layer("b", [7], on: new)] + [one, two].map { Change(entity: .suggestion, id: $0.0, rev: 1, deleted: false, data: $0.1) })
        _ = try write([1], from: nil)
        #expect(try review.accept(one.0) && review.accept(two.0))
        return (try lastInk(layerSave), try acceptOf(one.0), try acceptOf(two.0))
    }

    @Test func theAcceptsOfAChainOfEditionsGoInTheirOrder() throws {
        let (ink, first, second) = try chain()
        let item = try store.create("합성 과목")
        #expect(try store.batch() == [item])
        try take(item)
        try upload()
        #expect(try store.batch() == [ink], "the second goes while the first waits")
        try take(ink)
        #expect(try store.batch() == [first, second])
    }

    @Test func theAcceptsOfAChainGoInTheirOrderToARestoredHubToo() throws {
        let (ink, first, second) = try chain()
        try upload(); try takeAll(); try takeAll()
        try pull([layer(save(ink).layer.id, [1])])
        for epoch in [F.epoch2, F.epoch] {
            try store.sync.epochChanged(epoch)
            #expect(try store.batch() == [ink])
            try store.retry(ink, missing: [strokes([1])])
            #expect(try store.batch().isEmpty)
            try upload()
            #expect(try store.batch() == [ink])
            try take(ink)
            #expect(try store.batch() == [first, second])
            try takeAll()
        }
    }

    @Test func aChoiceOrAnAdoptOnTheNewEditionGoesAfterTheAcceptThatMadeWhatItIsOf() throws {
        let new = try secondEdition(), fourth = InkPage(target: new.target, number: 4)
        let first = try #require(try write([1], from: nil))
        try upload(); try takeAll()
        let accept = try accepted(to: new, besides: [layer(first.layerID, [1])])
        try takeAll()
        try pull([
            layer("copy", [1], on: new), layer("beside", [2], by: Self.other, on: new, conflictOf: "copy"),
            layer("theirs", [3], by: Self.other, on: fourth),
        ])
        let (sibling, original) = try #require(try ink.shown(on: new).conflicts.first)
        #expect(try ink.resolve(sibling, original, keep: .original, seen: [sibling.strokes, original.strokes]) == .done)
        let files = try written([3]), theirs = try #require(try ink.shown(on: fourth).layers.first)
        _ = try #require(try ink.adopt(theirs, drawing: files.0, strokes: files.1).done)
        let (choice, adopt) = (try lastInk(layerResolve), try lastInk(layerAdopt))
        try takeAll()
        try pull([layer(adoptedLayer(), [3], on: fourth)])
        try store.sync.epochChanged(F.epoch2)
        let saved = try #require(try store.db.inkRows().first).mutationID
        #expect(try store.batch() == [saved])
        try take(saved)
        #expect(try store.batch() == [accept, choice, adopt])
    }

    /// What this iPad writes on the new edition meanwhile is there at once and goes as one save, behind the accept.
    @Test func aSaveOnTheNewEditionWaitsForTheAcceptToo() throws {
        let new = try secondEdition()
        _ = try write([1], from: nil)
        let before = try lastInk(layerSave), accept = try accepted(to: new, besides: [layer("copy", [1], on: new)])
        func uploadAllButTheFirst() throws {
            for blob in try store.sync.uploads() where ![strokes([1]), drawing([1])].contains(blob.sha256) { try store.storeBlob(blob.sha256) }
        }
        var canvas = try ink.shown(on: new).canvas, had = [1]
        for more in 2...5 {
            had.append(more)
            canvas = try write(had, on: new, from: canvas)
            if more == 3 { try uploadAllButTheFirst() }
        }
        try uploadAllButTheFirst()
        #expect(try store.batch().isEmpty)
        #expect(try ink.shown(on: new).layers.map(\.strokes) == [strokes([1, 2, 3, 4, 5])])
        let saves = try store.db.inkRows().filter { $0.entityID == "copy" }.map(\.mutationID)
        #expect(saves.count <= 2)
        try upload()
        #expect(try store.batch() == [before])
        try take(before)
        #expect(try store.batch() == [accept] + saves.prefix(1))
        try takeAll(); try takeAll()
        #expect(try store.batch().isEmpty)
    }

    /// A save that comes to a restored Hub before the accept leaves the copy without its conflict, and the choice changes nothing.
    @Test func whatIWroteInACopiedConflictGoesAfterTheAcceptThatMadeItToARestoredHub() throws {
        let new = try secondEdition()
        let first = try #require(try write([2], from: nil))
        let old = try lastInk(layerSave)
        try upload(); try takeAll()
        let accept = try accepted(to: new, besides: [layer("root", [1], by: Self.other), layer(first.layerID, [2], conflictOf: "root")])
        try takeAll()
        try pull([layer("root copy", [1], by: Self.other, on: new), layer("copy", [2], on: new, conflictOf: "root copy")])
        _ = try write([2, 3], on: new, from: ink.shown(on: new).canvas)
        let save = try lastInk(layerSave)
        try upload(); try takeAll()
        try pull([layer("copy", [2, 3], on: new, conflictOf: "root copy")])
        let (sibling, original) = try #require(try ink.shown(on: new).conflicts.first)
        #expect(try ink.resolve(sibling, original, keep: .sibling, seen: [sibling.strokes, original.strokes]) == .done)
        try takeAll()

        try store.sync.epochChanged(F.epoch2)
        try upload()
        #expect(try store.batch() == [old])
        try take(old)
        var sent: [String] = []
        while let next = try store.batch().first {
            sent.append(next)
            try take(next)
        }
        #expect(sent == [accept, save, try lastInk(layerResolve)])
    }

    /// What the Hub copied as the user accepted is what it copies again: no later stroke, and nothing erased, chosen against
    /// or gone on in by an adopt since.
    @Test func whatWasDoneOnTheOldEditionAfterTheAcceptGoesAfterItToARestoredHubToo() throws {
        let new = try secondEdition()
        func on(_ number: Int64) -> InkPage { InkPage(target: page.target, number: number) }
        let first = try #require(try write([1], from: nil)), there = try #require(try write([5], on: on(4), from: nil))
        try upload(); try takeAll()
        let accept = try accepted(to: new, besides: [
            layer(first.layerID, [1]), layer(there.layerID, [5], on: on(4)), layer("theirs", [6], by: Self.other, on: on(5)),
            layer("a", [7], by: Self.other, on: on(6)), layer("b", [8], by: Self.other, on: on(6), conflictOf: "a"),
        ])
        try takeAll()
        _ = try write([], on: on(4), from: there)
        let erased = try lastInk(layerSave)
        let files = try written([6]), theirs = try #require(try ink.shown(on: on(5)).layers.first)
        _ = try #require(try ink.adopt(theirs, drawing: files.0, strokes: files.1).done)
        let (sibling, original) = try #require(try ink.shown(on: on(6)).conflicts.first)
        #expect(try ink.resolve(sibling, original, keep: .original, seen: [sibling.strokes, original.strokes]) == .done)
        try upload()
        while try !store.batch().isEmpty { try takeAll() }
        try pull([layer(adoptedLayer(), [6], on: on(5))])
        try store.sync.epochChanged(F.epoch2)
        let before = try store.db.inkRows().prefix(2).map(\.mutationID)
        #expect(try store.batch() == before)
        for each in before { try take(each) }
        #expect(try store.batch() == [accept, erased, lastInk(layerAdopt)])
        for each in try store.batch() { try take(each) }
        #expect(try store.batch() == [lastInk(layerSave), lastInk(layerResolve)], "the copy as seen goes behind its adopt")
    }

    /// A save on the new edition waits for its files, the user accepts, the accept waits for nothing and is answered, and only then
    /// is more written on that page. In the place of the save that waits it would go before the accept once the Hub is restored
    /// (OUTBOX_ORDERS=1075-1076).
    @Test func whatIsWrittenAfterAnAnsweredAcceptTakesNoPlaceBeforeItThoughASaveStillWaitsThere() throws {
        let new = try secondEdition()
        let first = try #require(try write([1], from: nil))
        let old = try lastInk(layerSave)
        try upload(); try takeAll()
        _ = try write([7], on: new, from: nil)
        let early = try lastInk(layerSave), accept = try accepted(to: new, besides: [layer(first.layerID, [1])])
        #expect(try store.batch() == [accept], "the save waits for its files")
        try take(accept)
        _ = try write([7, 8], on: new, from: ink.shown(on: new).canvas)
        let after = try lastInk(layerSave)
        #expect(after != early)
        try upload()
        while try !store.batch().isEmpty { try takeAll() }

        try store.sync.epochChanged(F.epoch2)
        try upload()
        var sent: [String] = []
        while let next = try store.batch().first {
            sent.append(next)
            try take(next)
        }
        #expect(sent == [old, early, accept, after])
    }

    /// The next save of a page takes the place of the last one that was never sent. It may not where an accept stands
    /// between: the Hub would copy what the user wrote, or not what the user erased, since.
    @Test(arguments: [[1, 2], []]) func aSaveAfterTheAcceptTakesNoPlaceBeforeIt(_ then: [Int]) throws {
        let new = try secondEdition()
        let first = try #require(try write([1], from: nil))
        let accept = try accepted(to: new)
        let second = try #require(try write(then, from: first))
        #expect(try ink.shown(on: page).canvas == second)
        _ = try write([3], from: second)
        try upload()
        #expect(try store.batch().map { try save($0).layer.strokesBlob } == [strokes([1])])
        try takeAll()
        #expect(try store.batch() == [accept, lastInk(layerSave)])
        #expect(try save(lastInk(layerSave)).layer.strokesBlob == strokes([3]))
        #expect(try save(lastInk(layerSave)).baseStrokes == strokes([1]))
    }

    @Test(arguments: [false, true]) func aSaveTakesThePlaceOfTheLastOneAcrossAnAcceptThatCarriesOtherPDFsAlone(ontoThisOne: Bool) throws {
        let new = try secondEdition()
        let first = try #require(try write([1], from: nil))
        let (id, data) = Self.carry(from: new.target, to: ontoThisOne ? page.target : Self.sha("a third edition"))
        try pull([Change(entity: .suggestion, id: id, rev: 1, deleted: false, data: data)])
        #expect(try review.accept(id))
        _ = try write([1, 2], from: first)
        #expect(try rows().map(\.layer.strokesBlob) == (ontoThisOne ? [strokes([1]), strokes([1, 2])] : [strokes([1, 2])]))
    }

    /// As the user undoes it before it went: it is two saves then, and the first is what the Hub copies.
    @Test func whatIsTakenBackAfterTheAcceptWasThereAsTheUserAccepted() throws {
        let new = try secondEdition()
        let first = try #require(try write([1], from: nil))
        try upload(); try takeAll()
        let second = try write([1, 2], from: first)
        let accept = try accepted(to: new, besides: [layer(first.layerID, [1])])
        _ = try write([1], from: second)
        try upload()
        #expect(try store.batch().map { try save($0).layer.strokesBlob } == [strokes([1, 2])])
        try takeAll()
        #expect(try store.batch() == [accept, lastInk(layerSave)])
        #expect(try save(lastInk(layerSave)).layer.strokesBlob == strokes([1]))
    }

    /// Handwriting behind the accept goes on too when that before it never reaches the Hub.
    @Test(arguments: Ends.allCases) func whatWaitsBehindAnAcceptGoesOnceTheHandwritingBeforeItIsRefusedForGood(_ end: Ends) throws {
        let new = try secondEdition()
        _ = try write([1], from: nil)
        let ink = try lastInk(layerSave)
        let accept = try accepted(to: new)
        _ = try write([2], on: InkPage(target: page.target, number: 4), from: nil)
        let behind = try lastInk(layerSave)
        for blob in [strokes([2]), drawing([2])] { try store.storeBlob(blob) }
        #expect(try store.batch().isEmpty)
        try fail(ink, end)
        #expect(try store.batch() == [accept, behind])
    }

    private func fail(_ save: String, _ end: Ends) throws {
        switch end {
        case .refused:
            try upload()
            try refuse(save, .linkTargetMissing)
        case .askedInVain:
            try upload()
            try askInVain(save)
        case .filesGone:
            try store.deleteBlobFile(strokes([1]))
            try store.sync.onUpload(sha256: strokes([1]), event: .copyLost)
        }
        #expect(try store.state(of: save) == .rejected)
    }

    /// The Hub was restored before the accept was sent at all.
    @Test func anAcceptThatWasNotSentYetAsTheHubWasRestoredWaitsToo() throws {
        let new = try secondEdition()
        let first = try #require(try write([1], from: nil))
        try upload(); try takeAll()
        let accept = try accepted(to: new, besides: [layer(first.layerID, [1])])
        #expect(try store.batch() == [accept])
        try store.sync.epochChanged(F.epoch2)
        try store.retry(#require(try store.db.inkRows().first).mutationID, missing: [strokes([1])])
        #expect(try store.batch().isEmpty)
        try upload(); try takeAll()
        #expect(try store.batch() == [accept])
    }

    /// The card says so, for each accept of a chain, and no more once the accept may go.
    @Test func theCardOfAnAcceptThatWaitsTellsIt() throws {
        let (ink, first, second) = try chain()
        func waiting() throws -> [Bool] {
            let shown = try review.shown()
            return try [first, second].map { id in
                let row = try #require(try store.db.outbox(mutationID: id))
                let card = try #require(shown.card(row.entityID))
                return try #require(card.carry).isWaiting
            }
        }
        #expect(try waiting() == [true, true])
        try upload()
        #expect(try waiting() == [true, true], "it is not answered yet")
        try take(ink)
        #expect(try waiting() == [false, false])
        try takeAll()
        #expect(try waiting() == [false, false])
    }

    @Test func aDismissOfACarryWaitsForNothing() throws {
        let new = try secondEdition()
        _ = try write([1], from: nil)
        let (id, data) = Self.carry(from: page.target, to: new.target)
        try pull([Change(entity: .suggestion, id: id, rev: 1, deleted: false, data: data)])
        #expect(try review.dismiss(id))
        #expect(try store.batch() == [acceptOf(id)])
    }

    enum Ends: CaseIterable { case refused, askedInVain, filesGone }

    /// What the Hub never takes holds the accept back no longer than until that is known.
    @Test(arguments: Ends.allCases) func anAcceptGoesOnceTheHandwritingBeforeItIsRefusedForGood(_ end: Ends) throws {
        let (ink, accept) = try carriedAndRestored()
        #expect(try store.batch() == [ink])
        switch end {
        case .refused: try refuse(ink, .linkTargetMissing)
        case .askedInVain: try askInVain(ink)
        case .filesGone:
            try store.retry(ink, missing: [strokes([1])])
            #expect(try store.batch().isEmpty)
            try store.deleteBlobFile(strokes([1]))
            try store.sync.onUpload(sha256: strokes([1]), event: .copyLost)
        }
        #expect(try store.state(of: ink) == .rejected)
        #expect(try store.batch() == [accept])
    }

    /// It holds back nothing but the accept, and nothing of another PDF holds the accept.
    @Test func onlyTheHandwritingOnTheOldEditionHoldsAnAcceptAndTheAcceptHoldsNothing() throws {
        let new = try secondEdition()
        _ = try write([1], from: nil)
        _ = try write([2], on: InkPage(target: page.target, number: 4), from: nil)
        let accept = try accepted(to: new)
        let item = try store.create("합성 과목")
        #expect(try store.batch() == [item])
        for blob in [strokes([1]), drawing([1])] { try store.storeBlob(blob) }
        #expect(try store.batch().count == 2, "the first page went up")
        try take(try #require(try store.batch().first))
        try take(item)
        #expect(try store.batch().isEmpty, "the fourth page has not")
        try upload()
        try take(try #require(try store.batch().first))
        #expect(try store.batch() == [accept])
        try take(accept)

        _ = try write([3], on: new, from: nil)
        let (id, data) = Self.carry(from: page.target, to: Self.sha("another"))
        try pull([Change(entity: .suggestion, id: id, rev: 1, deleted: false, data: data)])
        #expect(try review.accept(id))
        #expect(try store.batch().count == 1, "what waits is on the new edition")
    }

    /// The card says that it does not go over, and a restored Hub gets the two in the order they were made too.
    @Test func whatIsWrittenOnTheOldEditionAfterTheAcceptHoldsItNotAndIsNotCarriedByItAgain() throws {
        let new = try secondEdition()
        let accept = try accepted(to: new)
        _ = try write([1], from: nil)
        #expect(try store.batch() == [accept])
        try upload()
        #expect(try store.batch().first == accept)
        while let next = try store.batch().first { try take(next) }
        try pull([])
        try store.sync.epochChanged(F.epoch2)
        #expect(try store.batch().first == accept)
    }

    /// It is on the disk and not in the Outbox yet as the user accepts.
    @Test func whatWasWrittenWhileAPassRanBeforeTheAcceptHoldsItToo() throws {
        let new = try secondEdition()
        try whileAPassRuns { _ = try write([1], from: nil) }
        let accept = try accepted(to: new)
        try store.sync.queueWrittenInk()
        #expect(try store.batch().isEmpty)
        try upload()
        #expect(try store.batch().count == 1)
        try takeAll()
        #expect(try store.batch() == [accept])
    }

    /// The card says so before the user accepts, wherever the handwriting is on its way: on the disk, waiting for its files,
    /// or refused.
    @Test func theCardOfACarryTellsOfHandwritingOnTheOldEditionThatIsNotOnTheHub() throws {
        let new = try secondEdition()
        let (id, data) = Self.carry(from: page.target, to: new.target), (back, other) = Self.carry(from: new.target, to: page.target)
        try pull([(id, data), (back, other)].map { Change(entity: .suggestion, id: $0.0, rev: 1, deleted: false, data: $0.1) })
        func told(_ id: String) throws -> [Bool] {
            let carry = try #require(try review.shown().card(id)?.carry)
            return [carry.isUnsent, carry.isRefused]
        }
        #expect(try told(id) == [false, false])
        try whileAPassRuns { _ = try write([1], from: nil) }
        #expect(try told(id) == [true, false], "it is on the disk")
        try store.sync.queueWrittenInk()
        #expect(try told(id) == [true, false], "its files wait")
        try upload()
        #expect(try told(id) == [true, false])
        try refuse(try #require(try store.batch().first), .linkTargetMissing)
        #expect(try told(id) == [false, true])
        #expect(try told(back) == [false, false])
        _ = try ink.saveAgain(refusedFirst())
        #expect(try told(id) == [true, false])
        while let next = try store.batch().first { try take(next) }
        #expect(try told(id) == [false, false])
    }

    @Test func anAcceptWaitsForTheCopyAsSeenOfAnAdoptAfterARestore() throws {
        let new = try secondEdition()
        let (copy, adopt) = try adopted([5])
        try take(adopt)
        let accept = try accepted(to: new, besides: [layer(copy.layerID, [5]), layer("source", [5], by: Self.other, adoptedBy: copy.layerID)])
        try takeAll()
        try pull([])
        try store.sync.epochChanged(F.epoch2)
        #expect(try store.batch() == [adopt])
        try refuse(adopt, .deleted)
        #expect(try !store.batch().contains(accept), "the copy as seen goes first")
        try upload(); try takeAll()
        #expect(try store.batch() == [accept])
    }

    /// As before: with no accept of a carry among them, what is ready goes in the order it was made.
    @Test func anAcceptOfAnotherKindGoesWhateverHandwritingWaits() throws {
        _ = try write([1], from: nil)
        let id = newID()
        try pull([Change(entity: .suggestion, id: id, rev: 1, deleted: false, data: [
            "id": .string(id), "source_artifact_id": .string(newID()), "action": .string("create_item"),
            "proposed": .object(["kind": .string("note"), "title": .string("합성 공지"), "fields": .object([:])]), "evidence": .array([]),
            "fingerprint": .string(page.target), "state": .string("open"),
        ])])
        let first = try store.create("합성 과목")
        #expect(try review.accept(id))
        let accept = try #require(try store.db.lastOutbox(entity: "suggestion", entityID: id)).mutationID
        #expect(try store.batch() == [first, accept])
        try takeAll()
        try pull([])
        try store.sync.epochChanged(F.epoch2)
        #expect(try store.batch() == [first, accept])
    }

    @Test func theFilesOfACarriedCopyStayWhenTheOldEditionGoes() throws {
        let new = try secondEdition()
        let first = try #require(try write([1], from: nil))
        try upload(); try takeAll()
        try pull([layer(first.layerID, [1]), layer("copy", [1], on: new)])
        try pull([gone(first.layerID)])

        try clean()

        #expect(try stored().isSuperset(of: [drawing([1]), strokes([1])]))
        #expect(try ink.shown(on: new).canvas?.layerID == "copy")
    }

    @Test func aLayerOfTheFormerDeviceOrOfAnotherIsNotGoneOnWith() throws {
        try pull([layer("a", [1], by: Self.other)])
        #expect(try ink.shown(on: page).canvas == nil)
        #expect(try ink.shown(on: page).layers.map(\.isOwn) == [false])
    }

    @Test func theOriginalOfACopyIsDrawnNoMore() throws {
        try pull([layer("copy", [1, 2]), layer("source", [1], by: Self.other, adoptedBy: "copy")])
        #expect(try ink.shown(on: page).layers.map(\.id) == ["copy"])
    }

    @Test func aRowThisBuildCannotReadHidesNoOtherHandwriting() throws {
        let first = try #require(try write([1], from: nil))
        try store.db.addOutbox(
            mutationID: "later", op: layerSave, entity: EntityName.annotationLayer.rawValue, entityID: "a", body: "{", state: .settled
        )
        #expect(try ink.shown(on: page).canvas == first)
        #expect(try ink.shown(on: InkPage(target: page.target, number: 2)).canvas == nil)
        try clean()
        #expect(try stored() == [drawing([1]), strokes([1])])
    }

    // MARK: the PDF written on

    /// The copies past the most bytes go, and so do others when room is short; the PDF of handwriting may be asked for.
    @Test(arguments: [false, true]) func thePDFWrittenOnIsHeldAtOnce(adopts: Bool) throws {
        if adopts { _ = try adopted([5]) } else { _ = try write([1], from: nil) }
        try makeRoom()
        #expect(store.copies.holds(page.target))
    }

    @Test func aPDFNoHandwritingHereNeedsIsHeldNoLonger() throws {
        _ = try write([1], from: nil)
        try upload(); try takeAll()
        try pull([])
        try clean()
        try fetch(Self.slides)
        try makeRoom()
        #expect(!store.copies.holds(page.target))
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

    /// Whatever became of the save the Hub asked with: replaced, undone, or counted afresh after a restore.
    @Test(arguments: ["written on", "restored", "undone", "undone, and another page is written on"])
    func aPDFThatWaitsIsNeverSentBeforeTheHubIsAskedAgain(since: String) throws {
        let first = try #require(try write([1], from: nil))
        try upload()
        let undoes = since.hasPrefix("undone")
        if undoes {
            try takeAll()
            _ = try write([1, 2], from: first)
            if since == "undone, and another page is written on" {
                _ = try write([2], on: InkPage(target: page.target, number: 2), from: nil)
            }
            try upload()
        }
        try store.retry(try #require(try store.batch().first), missing: [page.target])
        switch since {
        case "written on":
            _ = try write([1, 2], from: first)
            for sha256 in [drawing([1, 2]), strokes([1, 2])] { try store.storeBlob(sha256) }
        case "restored": try store.sync.epochChanged(F.epoch2)
        default: _ = try write([1], from: Handwriting.Canvas(layerID: first.layerID, strokes: strokes([1, 2])))
        }
        #expect(try store.sync.uploads().map(\.sha256) == [page.target])

        try store.sync.askAgainForPDFs()

        #expect(try store.sync.uploads().isEmpty)
        #expect(try store.batch().count == (since == "undone" ? 0 : 1))
    }

    /// Asked again for one PDF, the Hub's retries of a save on another go on being counted: it is told of at the third.
    @Test func askingAgainForOnePDFForgetsNoRetryOfAnother() throws {
        let slides = "%PDF-1.7 other synthetic slides"
        try fetch(slides)
        _ = try write([1], from: nil)
        _ = try write([2], on: InkPage(target: Self.sha(slides), number: 1), from: nil)
        try upload()
        let two = try store.batch()
        for (id, target) in zip(two, [page.target, Self.sha(slides)]) { try store.retry(id, missing: [target]) }

        try store.sync.onUpload(sha256: page.target, event: .sessionLost)

        #expect(try two.map { try store.db.outbox(mutationID: $0)?.retries } == [0, 1])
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

    /// The answer was lost: the Hub that remembers the adopt is the one the user saw the layer of.
    @Test func anAdoptAskedAboutTwiceSendsNoCopyAsSeen() throws {
        let (canvas, adopt) = try adopted([5, 6])
        try remember(adopt)
        #expect(try store.batch().isEmpty)
        try pull([layer(canvas.layerID, [5, 6])])
        #expect(try store.batch().isEmpty)
        try store.sync.epochChanged(F.epoch2)
        #expect(try store.batch() == [adopt], "both are kept for a restore")
        try take(adopt)
        #expect(try store.batch().count == 1)
    }

    /// It may have copied an older look of the source since, and the answer to that was lost.
    @Test(arguments: [false, true]) func aRestoredHubThatRemembersTheAdoptGetsTheCopyAsSeen(wasTaken: Bool) throws {
        let (canvas, adopt) = try adopted([5, 6])
        if wasTaken {
            try take(adopt)
            try pull([layer(canvas.layerID, [5, 6])])
        }
        try store.sync.epochChanged(F.epoch2)
        try remember(adopt)
        let copy = try save(try #require(try store.batch().first))
        #expect(copy.isCopyAsSeen && copy.layer.id == canvas.layerID && copy.layer.strokesBlob == strokes([5, 6]))
        try take(copy.mutationID)
        try pull([layer(canvas.layerID, [5]), layer(copy.mutationID, [5, 6], conflictOf: canvas.layerID)])
        #expect(try ink.shown(on: page).conflicts.count == 1 && store.batch().isEmpty)
    }

    /// The strokes go with the save that was made from them. The copy would come back beside it on a Hub that has both. One
    /// that made the copy anew has neither, and gets both in their order.
    @Test(arguments: [true, false]) func aCopyAsSeenThatWasWrittenOnGoesOnlyToAHubThatMadeTheCopyAnew(isRemembered: Bool) throws {
        let (canvas, adopt) = try adopted([5])
        try take(adopt)
        _ = try write([5, 6], from: canvas)
        try upload()
        let next = try #require(try store.batch().first)
        try take(next)
        try pull([layer(canvas.layerID, [5, 6])])
        try store.sync.epochChanged(F.epoch2)

        if isRemembered { try remember(adopt) } else { try take(adopt) }

        let first = try #require(try store.batch().first)
        #expect(try save(first).isCopyAsSeen != isRemembered)
        if !isRemembered { try take(first) }
        #expect(try store.batch() == [next])
    }

    /// Neither a refused save nor one of other strokes brings what the user saw to the Hub.
    @Test(arguments: [true, false]) func aCopyAsSeenGoesThoughASaveOfItsLayerDoesNotHoldIt(isRefused: Bool) throws {
        let (canvas, adopt) = try adopted([5])
        try take(adopt)
        if isRefused {
            _ = try write([5, 6], from: canvas)
            try upload()
            try refuse(try #require(try store.batch().first), .schema)
        } else {
            _ = try write([7, 8], from: Handwriting.Canvas(layerID: canvas.layerID, strokes: strokes([7])))
            try upload(); try takeAll()
        }
        try store.sync.epochChanged(F.epoch2)
        try remember(adopt)
        #expect(try save(try #require(try store.batch().first)).isCopyAsSeen)
    }

    /// The other Device wrote [5, 6], and the restored Hub copied the [5] it had and lost that answer. The stroke the user wrote
    /// on is not up yet, and is taken back.
    @Test(arguments: [true, false]) func anUndoOnACopyLeavesWhatTheUserSawSomewhere(wasTaken: Bool) throws {
        let (canvas, adopt) = try adopted([5, 6])
        if wasTaken {
            try take(adopt)
            try pull([layer(canvas.layerID, [5, 6])])
        }
        try store.sync.epochChanged(F.epoch2)
        let next = try #require(try write([5, 6, 7], from: canvas))
        try remember(adopt)
        _ = try write([5, 6], from: next)
        #expect(try ink.shown(on: page).layers.map(\.strokes) == [strokes([5, 6])])
        try upload()

        #expect(try sendAll() == [strokes([5, 6])], "stroke 6 is on no Hub, and on no page once the feed came")
    }

    /// The files were up and the save not sent yet as the Hub was restored. The restored Hub has none of them and asks for
    /// them, and the user takes the stroke back meanwhile.
    @Test func anUndoOfASaveWhoseFilesARestoredHubAsksForLeavesWhatTheUserSaw() throws {
        let (canvas, adopt) = try adopted([5, 6])
        try take(adopt)
        try pull([layer(canvas.layerID, [5, 6])])
        let next = try #require(try write([5, 6, 7], from: canvas))
        try upload()
        let later = try #require(try store.batch().first)
        try store.sync.epochChanged(F.epoch2)
        try remember(adopt)
        var sent: [String] = []
        while let mutation = try store.batch().first, mutation != later {
            sent.append(try save(mutation).layer.strokesBlob)
            try take(mutation)
        }
        try store.retry(later, missing: [strokes([5, 6, 7])])

        _ = try write([5, 6], from: next)
        try upload()

        #expect(try (sent + sendAll()).contains(strokes([5, 6])))
    }

    /// The same, and what the user wrote on is refused and dropped.
    @Test func whatIsDroppedOnACopyTakesNothingAnotherDeviceWrote() throws {
        let (canvas, adopt) = try adopted([5, 6])
        try take(adopt)
        try pull([layer(canvas.layerID, [5, 6])])
        try store.sync.epochChanged(F.epoch2)
        _ = try write([5, 6, 7], from: canvas)
        try upload()
        try remember(adopt)

        let copy = try #require(try store.batch().first)
        #expect(try save(copy).isCopyAsSeen)
        try take(copy)
        while let mutation = try store.batch().first { try refuse(mutation, .schema) }
        try pull([layer(canvas.layerID, [5]), layer(copy, [5, 6], conflictOf: canvas.layerID)])
        #expect(try ink.discard(try #require(try ink.refused().first)) == .dropped)

        #expect(try ink.shown(on: page).layers.map(\.strokes).contains(strokes([5, 6])))
    }

    /// README, "Hub를 복원한 뒤". The Hub took the save and the answer was lost, and the backup has both: the look before is
    /// asked about again, and nothing is lost.
    @Test func aCopyAsSeenGoesBesideASaveWhoseAnswerWasLost() throws {
        let (canvas, adopt) = try adopted([5])
        try take(adopt)
        _ = try write([5, 6], from: canvas)
        try upload()
        let next = try #require(try store.batch().first)
        try store.sync.epochChanged(F.epoch2)
        try remember(adopt)
        let copy = try #require(try store.batch().first)
        #expect(try save(copy).isCopyAsSeen)
        try take(copy)
        try remember(next)
        try pull([layer(canvas.layerID, [5, 6]), layer(copy, [5], conflictOf: canvas.layerID)])

        let shown = try ink.shown(on: page)
        #expect(Set(shown.layers.map(\.strokes)) == [strokes([5, 6]), strokes([5])] && shown.conflicts.count == 1)
        #expect(try store.batch().isEmpty && ink.refused().isEmpty)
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
        #expect(try choose(keep, conflict) == .done)

        let body = try #require(try store.sync.nextBatch().first).body
        guard case .resolveLayer(let sent) = try WireJSON.decode(Mutation.self, from: Data(body.utf8)) else { throw StoreError.corrupt(body) }
        #expect(sent.siblingID == "b" && sent.siblingStrokes == strokes([2]) && sent.originalID == "a" && sent.originalStrokes == strokes([1]))
        let shown = try ink.shown(on: page)
        #expect(shown.conflicts.isEmpty)
        #expect(shown.layers.map(\.id) == (keep == .both ? ["a", "b"] : keep == .sibling ? ["b"] : ["a"]))
    }

    /// Another device wrote on in one of the two before the choice reached the Hub, which will not take it.
    @Test(arguments: [("a", [1, 3], [2]), ("b", [1], [2, 3])])
    func aChoiceOnWhatChangedSinceIsAskedForAgain(changed: String, a: [Int], b: [Int]) throws {
        try pull([layer("a", [1]), layer("b", [2], conflictOf: "a")])
        let conflict = try #require(try ink.shown(on: page).conflicts.first)
        #expect(try choose(.original, conflict) == .done)

        try pull([layer("a", a), layer("b", b, conflictOf: "a")])

        #expect(try ink.shown(on: page).layers.map(\.strokes) == [strokes(a), strokes(b)])
        #expect(try ink.shown(on: page).conflicts.count == 1)
    }

    /// What is written in the original waits for the answer to the choice, and an adopt of what was chosen comes after it.
    @Test func whatIsWrittenInAChosenLayerAndAnAdoptOfOneComeAfterTheChoice() throws {
        try pull([layer("a", [1]), layer("b", [2], by: Self.other, conflictOf: "a")])
        let conflict = try #require(try ink.shown(on: page).conflicts.first)
        #expect(try choose(.both, conflict) == .done)
        _ = try write([1, 3], from: Handwriting.Canvas(layerID: "a", strokes: strokes([1])))
        let files = try written([2])
        _ = try ink.adopt(try #require(try ink.shown(on: page).layers.first { $0.id == "b" }), drawing: files.0, strokes: files.1)

        try upload()
        #expect(try store.db.inkRows().filter { $0.isIn(unsentStates) }.map(\.op) == [layerResolve, layerSave, layerAdopt])
        #expect(try sendWholeBatches() == [[layerResolve], [layerSave, layerAdopt]])
    }

    // The handwriting of a page goes in the order it was made (#277).

    /// Written in a layer the choice does not name, it still waits for the answer, as it is of the same page.
    @Test func whatIsWrittenInAnotherLayerAfterAChoiceWaitsForItsAnswer() throws {
        try pull([layer("a", [1]), layer("b", [2], by: Self.other, conflictOf: "a"), layer("c", [3])])
        let conflict = try #require(try ink.shown(on: page).conflicts.first)
        #expect(try choose(.original, conflict) == .done)
        _ = try write([3, 4], from: Handwriting.Canvas(layerID: "c", strokes: strokes([3])))
        try upload()
        #expect(try sendWholeBatches() == [[layerResolve], [layerSave]])
    }

    /// Two canvases wrote from one look, so the second save waits for the answer to the first, and the user goes on in the
    /// other device's layer of the same strokes.
    @Test func anAdoptGoesAfterTheSecondOfTwoSavesFromOneLook() throws {
        let first = try #require(try write([2, 4], from: nil))
        try upload(); try takeAll()
        try pull([layer(first.layerID, [2, 4]), layer("theirs", [2, 4], by: Self.other)])
        try fetch(Self.slides)
        _ = try write([2, 4, 7], from: first)
        _ = try write([2, 8], from: first)
        try upload()
        try goOn(in: "theirs", [2, 4])
        #expect(try sendWholeBatches() == [[layerSave], [layerSave, layerAdopt]])
    }

    /// The other device went on in this one's layer, and the user, who had erased a stroke there before that was told of,
    /// goes on in that copy.
    @Test func anAdoptGoesAfterASaveWhoseFileIsNotUp() throws {
        let first = try #require(try write([1, 4], from: nil))
        try upload(); try takeAll()
        try pull([layer(first.layerID, [1, 4])])
        try fetch(Self.slides)
        _ = try write([1, 2], from: first)
        try pull([layer(first.layerID, [1, 4], adoptedBy: "copy"), layer("copy", [1, 4], by: Self.other)])
        try goOn(in: "copy", [1, 4])
        let item = try store.create("합성 과목")
        #expect(try store.batch() == [item])
        try take(item)
        try upload()
        #expect(try sendWholeBatches() == [[layerSave, layerAdopt]])
    }

    /// The choice names neither the layer of the save nor what it may have become, only the page is the same.
    @Test func aChoiceGoesAfterASaveInAnotherLayerThatARestoredHubAsksTheFilesOf() throws {
        try pull([layer("a", [1]), layer("b", [2], by: Self.other, conflictOf: "a"), layer("c", [3])])
        _ = try write([3, 4], from: Handwriting.Canvas(layerID: "c", strokes: strokes([3])))
        try upload(); try takeAll()
        try pull([layer("a", [1]), layer("b", [2], by: Self.other, conflictOf: "a"), layer("c", [3, 4])])
        try choose(.original, ["b", "a"])
        try store.sync.epochChanged(F.epoch2)
        let sent = try store.batch()
        #expect(try ops(sent) == [layerSave, layerResolve])
        try store.sync.onResults([
            MutationResult(mutationID: sent[0], result: .retry, missingBlobs: [strokes([3, 4])]),
            MutationResult(mutationID: sent[1], result: .notAttempted),
        ])
        #expect(try store.batch().isEmpty)
        try upload()
        #expect(try store.batch() == sent)
    }

    /// The row of a build that noted the PDF of an adopt and not its page.
    @Test func anAdoptWhoseRowDoesNotTellItsPageStillGoes() throws {
        let (_, adopt) = try adopted([5])
        try store.db.connection.run(
            "UPDATE mutation_outbox SET result = json_object('editions', json_object('on', json_object('_0', ?))) WHERE mutation_id = ?",
            [.text(page.target), .text(adopt)]
        )
        #expect(try store.batch() == [adopt])
        #expect(try sendWholeBatches() == [[layerAdopt]])
    }

    // A choice names its two by their strokes (#17 PR6b decision 7).

    enum Ahead: CaseIterable { case held, pending, answered, pulling }

    /// A save on its way may be joined with what is written next: the Hub never has its strokes then, and the choice is void.
    @Test(arguments: Ahead.allCases) func aChoiceWaitsUntilTheHubToldOfWhatWasWritten(save: Ahead) throws {
        let first = try #require(try write([1], from: nil))
        try upload(); try takeAll()
        try pull([layer(first.layerID, [1]), layer("b", [2], by: Self.other, conflictOf: first.layerID)])
        let canvas = try #require(try write([1, 3], from: first))
        if save != .held { try upload() }
        if save == .answered || save == .pulling { try takeAll() }
        if save == .pulling { try store.sync.beginPull() }
        let state = try #require(try store.db.inkRows().last).state
        #expect(state == [.held: "held", .pending: "pending", .answered: "acked", .pulling: "pulling"][save])
        let conflict = try #require(try ink.shown(on: page).conflicts.first)
        let rows = try inkRows()

        for keep in LayerKept.allCases { #expect(try choose(keep, conflict) == .isAhead) }
        #expect(try ink.shown(on: page).isAhead && ink.matters(on: page).isAhead)
        #expect(try inkRows() == rows && ink.shown(on: page).layers.count == 2)

        try upload(); try takeAll()
        try pull([layer(first.layerID, [1, 3]), layer("b", [2], by: Self.other, conflictOf: first.layerID)])
        #expect(try !ink.matters(on: page).isAhead)
        #expect(try choose(.original, conflict) == .done, "asked on the same screen")
        _ = try write([1, 3, 9], from: canvas)
        #expect(try ink.shown(on: page).layers.map(\.strokes) == [strokes([1, 3, 9])])
    }

    /// The press waits for a pass to end, and the user writes in the meantime.
    @Test func whatIsWrittenWhileAChoiceWaitsForAPassKeepsItBack() throws {
        struct Waits: StoreGate, @unchecked Sendable {
            let meanwhile: () -> Void
            func betweenPasses<T>(_ body: () throws -> T) throws -> T { meanwhile(); return try body() }
        }
        try pull([layer("a", [1]), layer("b", [2], conflictOf: "a")])
        let conflict = try #require(try ink.shown(on: page).conflicts.first)
        let asked = Handwriting(
            db: store.db, files: store.files, copies: store.copies,
            gate: Waits { _ = try? self.write([1, 3], from: Handwriting.Canvas(layerID: "a", strokes: self.strokes([1]))) }, deviceID: { Self.device }
        )
        #expect(try asked.resolve(conflict.sibling, conflict.original, keep: .both, seen: []) == .isAhead)
        #expect(try store.db.inkRows().map(\.op) == [layerSave])
    }

    /// What is written once the choice took the Outbox waits in its folder still.
    @Test func whatWaitsInItsFolderKeepsAChoiceBackToo() throws {
        try pull([layer("a", [1]), layer("b", [2], conflictOf: "a")])
        let conflict = try #require(try ink.shown(on: page).conflicts.first)
        let inAPass = Handwriting(db: store.db, files: store.files, copies: store.copies, gate: PassRuns(), deviceID: { Self.device })
        let from = Handwriting.Canvas(layerID: "b", strokes: strokes([2])), next = file([2, 3]), drawing = drawingFile([2, 3]), page = page
        let asked = Handwriting(db: store.db, files: store.files, copies: store.copies, deviceID: {
            _ = try? inAPass.save(next, drawing: drawing, on: page, from: from)
            return Self.device
        })
        #expect(try asked.resolve(conflict.sibling, conflict.original, keep: .both, seen: []) == .isAhead)
        #expect(try inkRows() == 0 && folders().count == 1)
    }

    /// The Hub gave the sibling an id of its own, and no pull has told of it.
    @Test(arguments: [LayerKept.sibling, .both]) func aSiblingIsChosenOnceTheFeedToldOfItAndWrittenOnAsItself(keep: LayerKept) throws {
        let first = try #require(try write([1], from: nil))
        try upload(); try takeAll()
        try pull([layer(first.layerID, [1])])
        for ink in [[1, 2], [1, 3]] { _ = try write(ink, from: first) }
        for _ in 0..<2 { try upload(); try takeAll() }
        let untold = try #require(try ink.shown(on: page).conflicts.first)
        #expect(try choose(keep, untold) == .isAhead)
        let sibling = try #require(try store.db.inkRows().last).mutationID
        try pull([layer(first.layerID, [1, 2]), layer(sibling, [1, 3], conflictOf: first.layerID)])

        #expect(try choose(keep, try #require(try ink.shown(on: page).conflicts.first)) == .done)
        _ = try write([1, 3, 9], from: Handwriting.Canvas(layerID: sibling, strokes: strokes([1, 3])))

        #expect(try rows().last?.layer.id == sibling)
        #expect(try Set(ink.shown(on: page).layers.map(\.strokes)) == Set([[1, 3, 9]].map(strokes) + (keep == .both ? [strokes([1, 2])] : [])))
        #expect(try ink.shown(on: page).conflicts.isEmpty)
    }

    /// The choice is on its way still.
    @Test(arguments: LayerKept.allCases) func whatIsWrittenOnAfterAChoiceNeitherUndoesItNorIsAskedAbout(keep: LayerKept) throws {
        try pull([layer("a", [1]), layer("b", [2], conflictOf: "a")])
        #expect(try choose(keep, try #require(try ink.shown(on: page).conflicts.first)) == .done)
        let kept = try ink.shown(on: page)
        let canvas = try #require(kept.canvas), base = canvas.layerID == "a" ? [1] : [2]

        let next = try write(base + [9], from: canvas)
        #expect(try ink.shown(on: page).layers.map(\.id) == kept.layers.map(\.id) && ink.shown(on: page).conflicts.isEmpty)
        #expect(try rows().map(\.layer.id) == [canvas.layerID])
        _ = try write(base, from: next)

        #expect(try ink.shown(on: page).layers == kept.layers)
        #expect(try store.db.inkRows().map(\.op) == [layerResolve])
    }

    /// Neither is a save: what the user chose between is on the Hub, or will be once it took the adopt.
    @Test func aChoiceMayFollowAChoiceOrAnAdoptOnItsWay() throws {
        try pull([layer("a", [1]), layer("b", [2], conflictOf: "a"), layer("c", [3], by: Self.other, conflictOf: "a")])
        #expect(try choose(.sibling, try #require(try ink.shown(on: page).conflicts.first { $0.sibling.id == "b" })) == .done)
        #expect(try choose(.sibling, try #require(try ink.shown(on: page).conflicts.first)) == .done)
        #expect(try ink.shown(on: page).layers.map(\.id) == ["c"] && !ink.matters(on: page).isAhead)
        let files = try written([3])
        let left = try #require(try ink.shown(on: page).layers.first)
        let copy = try #require(try ink.adopt(left, drawing: files.0, strokes: files.1).done)
        #expect(try ink.shown(on: page).layers.map(\.id) == [copy.layerID])

        try pull([layer("d", [4], by: Self.other), layer("e", [5], conflictOf: "d")])
        let more = try written([4])
        let source = try #require(try ink.shown(on: page).layers.first { $0.id == "d" })
        let next = try #require(try ink.adopt(source, drawing: more.0, strokes: more.1).done)
        let conflict = try #require(try ink.shown(on: page).conflicts.first { $0.sibling.id == "e" })
        #expect(try choose(.original, conflict) == .done)
        guard case .resolveLayer(let sent)? = try store.db.inkRows().last.map({ try jsonValue(Mutation.self, from: $0.body) }) else { throw StoreError.corrupt("no choice") }
        #expect(sent.originalID == next.layerID && sent.siblingID == "e")
    }

    @Test func aChoiceIsSentAtOnceAndAPressThatDoesNothingSendsNothing() throws {
        try pull([layer("a", [1]), layer("b", [2], by: Self.other, conflictOf: "a")])
        let conflict = try #require(try ink.shown(on: page).conflicts.first)
        let before = wrote.times
        #expect(try choose(.original, conflict) == .done)
        #expect(wrote.times == before + 1)
        #expect(try choose(.original, conflict) != .done)
        #expect(wrote.times == before + 1)
    }

    private func gone(on source: Handwriting.Layer, hasLeft: Bool = false, _ open: (String) -> MaterialFiles.Opened) throws -> Handwriting.Adopted {
        try ink.adopt(source, hasLeft: { hasLeft }, open: open)
    }

    /// A second window, or the same button pressed twice, acts on what is there no more.
    @Test func aChoiceOrAnAdoptPressedAgainChangesNothing() throws {
        try pull([layer("a", [1]), layer("b", [2], by: Self.other, conflictOf: "a")])
        let conflict = try #require(try ink.shown(on: page).conflicts.first)
        #expect(try choose(.original, conflict) == .done)
        #expect(try choose(.sibling, conflict) == .changed)
        #expect(try inkRows() == 1 && ink.shown(on: page).layers.map(\.id) == ["a"])

        try pull([layer("a", [1]), layer("c", [3], by: Self.other)])
        let source = try #require(try ink.shown(on: page).layers.first { $0.id == "c" })
        let files = try written([3])
        #expect(try ink.adopt(source, drawing: files.0, strokes: files.1).done != nil)
        let rows = try inkRows()
        #expect(try ink.adopt(source, drawing: files.0, strokes: files.1) == .changed)
        #expect(try inkRows() == rows)
    }

    /// The pass brought other handwriting between the look and the press.
    @Test(arguments: LayerKept.allCases) func aChoiceBetweenWhatIsNotShownAnyMoreIsNotQueued(keep: LayerKept) throws {
        try pull([layer("a", [1]), layer("b", [2], conflictOf: "a")])
        let conflict = try #require(try ink.shown(on: page).conflicts.first)
        for changed in [[layer("a", [1, 3]), layer("b", [2], conflictOf: "a")], [layer("a", [1]), layer("b", [2])]] {
            try pull(changed)
            #expect(try choose(keep, conflict) == .changed)
        }
        #expect(try inkRows() == 0 && ink.shown(on: page).layers.count == 2)
    }

    /// A canvas may still hand over strokes that go on from the layer that would go.
    @Test func aPageWrittenOnIsNeitherChosenOnNorAdoptedFrom() throws {
        try pull([layer("a", [1]), layer("b", [2], by: Self.other, conflictOf: "a")])
        let conflict = try #require(try ink.shown(on: page).conflicts.first)
        let files = try written([2])
        var writing: Handwriting.Writing? = ink.write(on: page)

        #expect(try choose(.both, conflict) == .isWrittenOn)
        #expect(try ink.adopt(conflict.sibling, drawing: files.0, strokes: files.1) == .isWrittenOn)
        #expect(try gone(on: conflict.sibling) { _ in
            Issue.record("fetched for nothing")
            return .unavailable(.offline)
        } == .isWrittenOn)
        #expect(try inkRows() == 0)

        withExtendedLifetime(writing) {}
        writing = nil
        #expect(try choose(.both, conflict) == .done)
    }

    @Test(arguments: [LayerKept.sibling, .original]) func aLayerIsNotGivenUpForAnotherUnlessBothWereSeen(keep: LayerKept) throws {
        try pull([layer("a", [1]), layer("b", [2], conflictOf: "a")])
        let (sibling, original) = try #require(try ink.shown(on: page).conflicts.first)
        for seen in [[], [sibling.strokes], [original.strokes]] {
            #expect(try ink.resolve(sibling, original, keep: keep, seen: Set(seen)) == .unseen)
        }
        #expect(try inkRows() == 0)
        #expect(try ink.resolve(sibling, original, keep: .both, seen: []) == .done)
    }

    @Test func anAdoptWaitsForItsFilesAndForTheUser() throws {
        try pull([layer("a", [1], by: Self.other)])
        let source = try #require(try ink.shown(on: page).layers.first)
        let files = try written([1])
        func here(_ sha256: String) -> MaterialFiles.Opened { .ready(sha256 == source.drawing ? files.0 : files.1) }

        #expect(try gone(on: source) { $0 == source.strokes ? .unavailable(.notOnHub) : here($0) } == .unavailable(.notOnHub))
        #expect(try gone(on: source, hasLeft: true, here) == .left)
        #expect(try gone(on: source, hasLeft: true) { _ in .unavailable(.offline) } == .left)
        let newer = store.root.appending(path: "newer.json")
        try Data(#"{"v":2,"page_box":{"w":1,"h":1,"rotation":0},"strokes":[]}"#.utf8).write(to: newer)
        #expect(try gone(on: source) { $0 == source.strokes ? .ready(newer) : here($0) } == .newer)
        #expect(try inkRows() == 0 && ink.shown(on: page).layers == [source])

        #expect(try gone(on: source, here).done?.strokes == source.strokes)
        #expect(try ink.shown(on: page).layers.map(\.isOwn) == [true])
    }

    // The Hub has what stood beside a layer stand beside the one that takes its place, and so does the page at once.

    @Test(arguments: [LayerKept.original, .sibling]) func whatIsLeftToAskIsAskedOfTheOneThatStays(keep: LayerKept) throws {
        try pull([layer("a", [1]), layer("b", [2], conflictOf: "a"), layer("c", [3], by: Self.other, conflictOf: "a")])
        let conflict = try #require(try ink.shown(on: page).conflicts.first { $0.sibling.id == "b" })

        #expect(try choose(keep, conflict) == .done)

        let left = try ink.shown(on: page).conflicts
        #expect(left.map(\.sibling.id) == ["c"] && left.map(\.original.id) == [keep == .original ? "a" : "b"])
    }

    @Test func whatStandsBesideAnAdoptedLayerStandsBesideTheCopy() throws {
        try pull([layer("a", [1], by: Self.other), layer("b", [2], by: Self.other, conflictOf: "a")])
        let files = try written([1])
        let source = try #require(try ink.shown(on: page).layers.first { $0.id == "a" })
        let copy = try #require(try ink.adopt(source, drawing: files.0, strokes: files.1).done)

        let conflicts = try ink.shown(on: page).conflicts
        #expect(conflicts.map(\.sibling.id) == ["b"] && conflicts.map(\.original.id) == [copy.layerID])
    }

    /// Another device goes on in this one's layer while this one writes on: the page told of no conflict until the Hub had it.
    @Test func whatIsWrittenInALayerAnotherDeviceWentOnInStandsBesideItsCopy() throws {
        let first = try #require(try write([1], from: nil))
        try upload(); try takeAll()
        let second = try #require(try write([1, 2], from: first))
        try pull([layer(first.layerID, [1], adoptedBy: "copy"), layer("copy", [1, 3], by: Self.other)])

        let conflict = try #require(try ink.shown(on: page).conflicts.first)
        #expect(conflict.sibling.strokes == strokes([1, 2]) && conflict.original.id == "copy")
        #expect(try ink.shown(on: page).layers.count == 2)
        let sent = try #require(try store.db.inkRows(in: unsentStates).last)
        #expect(conflict.sibling.id == sent.mutationID)
        #expect(try write([1, 2, 4], from: second) != nil)
        #expect(try ink.shown(on: page).conflicts.map(\.sibling.strokes) == [strokes([1, 2, 4])])
    }

    /// The copy may have been gone on in too, and may stand beside another itself.
    @Test(arguments: [nil, "root"]) func theCopyMeantIsTheOneDrawnNow(besides root: String?) throws {
        let first = try #require(try write([1], from: nil))
        try upload(); try takeAll()
        _ = try write([1, 2], from: first)
        try pull([
            layer(first.layerID, [1], adoptedBy: "copy"), layer("copy", [1], by: Self.other, adoptedBy: "copy of it"),
            layer("copy of it", [1, 3], by: Self.other, conflictOf: root), layer("root", [9], by: Self.other),
        ])
        let conflicts = try ink.shown(on: page).conflicts.filter { $0.sibling.isOwn }
        #expect(conflicts.map(\.sibling.strokes) == [strokes([1, 2])] && conflicts.map(\.original.id) == [root ?? "copy of it"])
    }

    @Test func aLayerOfThisDevicesOwnIsNotAdopted() throws {
        try pull([layer("a", [1])])
        let files = try written([1])
        #expect(try ink.adopt(try #require(try ink.shown(on: page).layers.first), drawing: files.0, strokes: files.1) == .changed)
        #expect(try inkRows() == 0)
    }

    /// The other device went on in the layer first, while the adopt was on its way.
    @Test func aCopyOfWhatAnotherDeviceWentOnInStandsBesideItsCopy() throws {
        let (copy, _) = try adopted([1])
        try pull([layer("source", [1], by: Self.other, adoptedBy: "theirs"), layer("theirs", [1, 2], by: Self.other)])
        let conflicts = try ink.shown(on: page).conflicts
        #expect(conflicts.map(\.sibling.id) == [copy.layerID] && conflicts.map(\.original.id) == ["theirs"])
    }

    /// The other device kept both while the choice was on its way, and the Hub then takes no other.
    @Test(arguments: [LayerKept.original, .sibling]) func aChoiceHidesNothingOnceTheTwoDoNotConflict(keep: LayerKept) throws {
        try pull([layer("a", [1]), layer("b", [2], conflictOf: "a")])
        #expect(try choose(keep, try #require(try ink.shown(on: page).conflicts.first)) == .done)
        #expect(try ink.shown(on: page).layers.count == 1)
        try pull([layer("a", [1]), layer("b", [2])])
        #expect(try ink.shown(on: page).layers.map(\.id) == ["a", "b"])
    }

    // MARK: what the user is asked

    @Test func eachSideIsToldWithWhoWroteItAndWhenTheHubFirstDrewIt() throws {
        try pull([
            layer("a", [1], by: Self.other), layer("b", [2], conflictOf: "a"), layer("c", [], by: Self.other, conflictOf: "a"),
            overlay("again", of: [1], at: "2026-03-04T00:00:00.000Z"), overlay("first", of: [1], at: "2026-03-03T00:00:00.000Z"),
        ])

        let matters = try ink.matters(on: page)

        let conflict = try #require(matters.conflict)
        #expect(matters.conflicts == 2)
        #expect(!conflict.original.layer.isOwn && conflict.original.look == .overlay(Self.sha("again")))
        #expect(try conflict.original.drawnAt == Instant(parsing: "2026-03-03T00:00:00.000Z"))
        #expect(conflict.sibling.layer.isOwn && conflict.sibling.look == .notDrawn && conflict.sibling.drawnAt == nil)
        #expect(matters.others.map(\.id) == ["a"], "there is nothing to go on in on a page that was erased")
    }

    @Test func aSideThatWasErasedIsSaidToBe() throws {
        let first = try #require(try write([1], from: nil))
        _ = try write([], from: first)
        let own = try #require(try ink.shown(on: page).layers.first)
        try upload(); try takeAll()
        try pull([layer(own.id, []), layer("b", [2], by: Self.other, conflictOf: own.id)])
        #expect(try ink.matters(on: page).conflict?.original.look == nil)
        #expect(try ink.matters(on: page).conflict?.sibling.look == .notDrawn)
    }

    /// The Hub took the choice and changed nothing, as another device had written on.
    @Test func aConflictThatOutlivedItsChoiceSaysThatItIsAskedAgain() throws {
        try pull([layer("a", [1]), layer("b", [2], conflictOf: "a")])
        #expect(try ink.matters(on: page).conflict?.isAskedAgain == false)
        #expect(try choose(.original, try #require(try ink.shown(on: page).conflicts.first)) == .done)
        #expect(try ink.matters(on: page).conflict == nil)
        try takeAll()

        try pull([layer("a", [1]), layer("b", [2, 3], conflictOf: "a")])

        #expect(try ink.matters(on: page).conflict?.isAskedAgain == true)
    }

    /// The Hub has not judged the choice yet, so nothing says that it changed nothing.
    @Test func aConflictIsNotSaidToBeAskedAgainWhileItsChoiceIsOnItsWay() throws {
        try pull([layer("a", [1]), layer("b", [2], conflictOf: "a")])
        #expect(try choose(.original, try #require(try ink.shown(on: page).conflicts.first)) == .done)
        try pull([layer("a", [1]), layer("b", [2, 3], conflictOf: "a")])
        #expect(try ink.matters(on: page).conflict?.isAskedAgain == false)
    }

    @Test func anotherSiblingOfTheSameOriginalIsNotSaidToBeAskedAgain() throws {
        try pull([layer("a", [1]), layer("b", [2], conflictOf: "a"), layer("c", [3], conflictOf: "a")])
        #expect(try choose(.both, try #require(try ink.shown(on: page).conflicts.first { $0.sibling.id == "b" })) == .done)
        try takeAll()
        try pull([layer("a", [1]), layer("b", [2]), layer("c", [3], conflictOf: "a")])
        let next = try #require(try ink.matters(on: page).conflict)
        #expect(next.sibling.layer.id == "c" && !next.isAskedAgain)
    }

    // MARK: written while a pass runs, and not queued yet

    /// The process died after the Outbox had the Mutation and before the folder went.
    @Test(arguments: ["an adopt", "an undo"]) func whatWasQueuedBeforeTheAppDiedIsNotQueuedAgain(what: String) throws {
        if what == "an adopt" {
            try pull([layer("source", [1], by: Self.other)])
            let files = try written([1])
            let source = try #require(try ink.shown(on: page).layers.first)
            try whileAPassRuns { _ = try ink.adopt(source, drawing: files.0, strokes: files.1) }
        } else {
            let first = try write([1], from: nil)
            try upload(); try takeAll()
            let second = try write([1, 2], from: first)
            try whileAPassRuns { _ = try write([1], from: second) }
        }
        let aside = store.root.appending(path: "aside")
        try FileManager.default.copyItem(at: waiting, to: aside)
        try store.sync.queueWrittenInk()
        let queued = try store.db.inkRows().map(\.mutationID)
        #expect(try folders().isEmpty && !queued.isEmpty)

        try FileManager.default.removeItem(at: waiting)
        try FileManager.default.moveItem(at: aside, to: waiting)
        try store.sync.queueWrittenInk()

        #expect(try store.db.inkRows().map(\.mutationID) == queued && folders().isEmpty)
    }

    @Test func whatCannotBeQueuedAsTheDiskIsFullStaysAndIsQueuedLater() throws {
        try whileAPassRuns { _ = try write([1], from: nil) }
        try store.db.connection.execute(script: "CREATE TRIGGER full BEFORE INSERT ON mutation_outbox BEGIN SELECT RAISE(ABORT, 'full'); END")
        #expect(throws: (any Error).self) { try store.sync.queueWrittenInk() }
        #expect(try ink.shown(on: page).layers.map(\.strokes) == [strokes([1])])

        try store.db.connection.execute(script: "DROP TRIGGER full")
        try store.sync.queueWrittenInk()

        #expect(try rows().map(\.layer.strokesBlob) == [strokes([1])])
    }

    /// More saves than nine in one pass, and the app starts again in between.
    @Test(arguments: [0, 1, 11]) func whatWaitsIsQueuedInTheOrderItWasWritten(before: Int) throws {
        var canvas: Handwriting.Canvas?
        let all = Array(1...13)
        try whileAPassRuns {
            for count in all.prefix(before) { canvas = try write(Array(1...count), from: canvas) }
        }
        let own = ink
        ink = Handwriting(
            db: store.db, files: BlobFiles(directory: store.files.directory), copies: store.copies, gate: PassRuns(), deviceID: { Self.device }
        )
        for count in all.dropFirst(before) { canvas = try write(Array(1...count), from: canvas) }
        ink = own

        try store.sync.queueWrittenInk()

        #expect(try only().layer.strokesBlob == strokes(all) && only().baseStrokes == nil)
    }

    /// The device was paired again since the page was opened: the layer is another Device's now.
    @Test func aLayerOfAnotherDeviceWithTheSameStrokesTakesNothing() throws {
        try pull([layer("old", [7], by: Self.other)])
        _ = try write([7], from: Handwriting.Canvas(layerID: "old", strokes: strokes([1])))
        #expect(try only().layer.strokesBlob == strokes([7]))
    }

    @Test func whatOnlyWaitsIsTold() throws {
        let before = wrote.times
        try whileAPassRuns { _ = try write([1], from: nil) }
        #expect(wrote.times == before + 1)
    }

    @Test func aLayerThatIsShownNoMoreIsNotAdopted() throws {
        try pull([layer("source", [1], by: Self.other)])
        let files = try written([1])
        let source = try #require(try ink.shown(on: page).layers.first)
        try pull([layer("source", [1, 2], by: Self.other)])

        #expect(try ink.adopt(source, drawing: files.0, strokes: files.1) == .changed)

        #expect(try inkRows() == 0)
    }

    /// The copies could not be marked as it was written, as on a full disk.
    @Test func whatIsQueuedHoldsItsPDFThoughWritingItDidNot() throws {
        let none = store.root.appending(path: "no folder")
        try Data().write(to: none)
        let ink = Handwriting(
            db: store.db, files: store.files, copies: HubCopies(directory: none, now: { 0 }), gate: PassRuns(), deviceID: { Self.device }
        )
        _ = try ink.save(file([1]), drawing: drawingFile([1]), on: page, from: nil)

        try store.sync.queueWrittenInk()
        try makeRoom()

        #expect(store.copies.holds(page.target))
    }

    /// The pass reads and writes on one connection; the page is read on another, and sees nothing that is not committed.
    @Test func aPageIsReadWhileThePassWrites() async throws {
        _ = try write([1], from: nil)
        let shown = try store.db.inTransaction {
            for row in try store.db.inkRows() { try store.db.removeOutbox(seq: row.seq) }
            let read = Counted()
            let thread = Thread { [ink, page] in read.times = (try? ink.shown(on: page).layers.count) ?? -1 }
            thread.start()
            for _ in 0..<500 where !thread.isFinished { usleep(10_000) }
            return read.times
        }
        #expect(shown == 1)
    }

    /// The Hub is restored and its feed read between the look and the epoch, had they been read one after the other: a commit
    /// that waits for a reader goes before the next read.
    @Test func theCopyAsSeenIsOfTheEpochItWasSeenIn() throws {
        try pull([layer("source", [5], by: Self.other)])
        let files = try written([5])
        let source = try #require(try ink.shown(on: page).layers.first)
        let own = ink
        let reader = try #require(store.db.reader)
        nonisolated(unsafe) let sync = store.sync
        let restore = Thread { try? sync.epochChanged(F.epoch2) }
        nonisolated(unsafe) var ended = false
        reader.connection.ended = {
            if ended { return }
            ended = true
            restore.start()
            usleep(300_000)
        }
        ink = Handwriting(db: store.db, files: store.files, copies: store.copies, gate: PassRuns(), deviceID: { Self.device })
        _ = try ink.adopt(source, drawing: files.0, strokes: files.1)
        reader.connection.ended = nil
        for _ in 0..<500 where !restore.isFinished { usleep(10_000) }
        ink = own
        #expect(ended && restore.isFinished)
        #expect(try store.db.meta()?.epoch == F.epoch2)

        try store.sync.queueWrittenInk()

        let seen = try #require(try store.db.inkRows().last)
        #expect(seen.savedLayer?.isCopyAsSeen == true && seen.isIn(unsentStates))
    }

    @Test func aDamagedFolderHoldsUpNothingAndStays() throws {
        let second = InkPage(target: page.target, number: 2)
        try whileAPassRuns {
            _ = try write([1], from: nil)
            _ = try write([2], on: second, from: nil)
        }
        let damaged = try #require(try folders().min())
        try FileManager.default.removeItem(at: waiting.appending(path: damaged).appending(path: strokes([1])))

        try store.sync.queueWrittenInk()

        #expect(try rows().map(\.layer.pageNumber) == [2])
        #expect(try folders() == [damaged])
        #expect(try Rejected(db: store.db, ink: store.ink).unreadableInk() == 1, "the user is told")
    }

    @Test(arguments: ["its note", "its strokes"]) func whatDoesNotReadIsCountedAndWhatWaitsIsNot(gone: String) throws {
        let rejected = Rejected(db: store.db, ink: store.ink)
        #expect(try rejected.unreadableInk() == 0)
        try whileAPassRuns { _ = try write([1], from: nil) }
        #expect(try rejected.unreadableInk() == 0)
        let folder = waiting.appending(path: try #require(try folders().first))
        let file = folder.appending(path: gone == "its note" ? "note.json" : strokes([1]))
        if gone == "its note" { try Data(count: 40).write(to: file) } else { try FileManager.default.removeItem(at: file) }

        #expect(try rejected.unreadableInk() == 1)
    }

    @Test func whatWasHalfWrittenAsTheAppDiedGoesAsItStarts() throws {
        try whileAPassRuns { _ = try write([1], from: nil) }
        let whole = try folders()
        let half = waiting.appending(path: "7-half.part", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: half, withIntermediateDirectories: false)
        try Data("half".utf8).write(to: half.appending(path: strokes([2])))

        try store.files.dropParts()

        #expect(try folders() == whole)
    }

    /// Two layers of this Device's on a page, neither a sibling of the other, hold the same strokes for a while.
    @Test(arguments: [[], [7]], [false, true]) func whatIsWrittenGoesToTheLayerItBeganOnAndToNoOther(same: [Int], waits: Bool) throws {
        try pull([layer("one", waits ? [1] : same), layer("two", [7, 8])])
        if waits { _ = try write(same, from: Handwriting.Canvas(layerID: "one", strokes: strokes([1]))) }

        let canvas = try write(same, from: Handwriting.Canvas(layerID: "two", strokes: strokes([7, 8])))

        #expect(canvas == Handwriting.Canvas(layerID: "two", strokes: strokes(same)))
        #expect(try ink.shown(on: page).layers.map(\.strokes) == [strokes(same), strokes(same)])
        #expect(try rows().last?.layer.id == "two" && rows().last?.baseStrokes == strokes([7, 8]))
    }

    @Test(arguments: [false, true]) func aLayerWithTheSameStrokesTakesNothingWrittenOnInAnother(passRuns: Bool) throws {
        try pull([layer("one", [1]), layer("two", [7])])
        _ = try write([7], from: Handwriting.Canvas(layerID: "one", strokes: strokes([1])))
        let two = Handwriting.Canvas(layerID: "two", strokes: strokes([7]))

        if passRuns {
            try whileAPassRuns {
                _ = try write([], from: two)
                #expect(try ink.shown(on: page).layers.map(\.strokes) == [strokes([7]), strokes([])])
            }
            try store.sync.queueWrittenInk()
        } else {
            #expect(try write([], from: two)?.layerID == "two")
        }

        #expect(try ink.shown(on: page).layers.map(\.strokes) == [strokes([7]), strokes([])])
        #expect(try rows().map(\.layer.id) == ["one", "two"])
    }

    /// The Hub had put the strokes into a sibling; the open canvas still names the root.
    @Test func whatIsWrittenOnGoesWhereTheWaitingSaveOfItsStrokesWent() throws {
        try pull([layer("root", [9]), layer("sibling", [1, 2], conflictOf: "root")])
        var canvas: Handwriting.Canvas?
        try whileAPassRuns { canvas = try write([1, 2, 3], from: Handwriting.Canvas(layerID: "root", strokes: strokes([1, 2]))) }

        let next = try write([1, 2, 3, 4], from: canvas)

        #expect(next?.layerID == "sibling")
        #expect(try only().layer.id == "sibling" && only().baseStrokes == strokes([1, 2]))
    }

    @Test func aRefusedSaveIsToldOfNoMoreOnceTheUserWroteOnInIt() throws {
        let first = try write([1], from: nil)
        try upload()
        try refuse(try only().mutationID, .linkTargetMissing)
        #expect(try ink.refused().count == 1)

        try whileAPassRuns {
            _ = try write([1, 2], from: first)
            #expect(try ink.refused().isEmpty && ink.shown(on: page).refused.isEmpty)
        }
    }

    @Test func thePDFJustWrittenOnIsNoneOfTheCopiesTheUserMayFree() throws {
        let commit = try store.commitOf(store.sealedCapture(Self.slides))
        try upload(); try take(commit); try pull([])
        let cleanup = LocalCleanup(db: store.db, files: store.files, gate: Ungated(), now: { self.store.clock.now }, retentionDays: { 7 })
        #expect(try cleanup.plan().copies == [page.target])

        try whileAPassRuns { _ = try write([1], from: nil) }

        #expect(try cleanup.plan().copies.isEmpty)
    }

    /// Until "다시 저장" or "버리기" the page is drawn under refused handwriting too. A purged PDF is not kept for its sake.
    @Test(arguments: [RejectReason.linkTargetMissing, .deleted, .schema, nil], [false, true])
    func aPDFIsHeldByTheHandwritingOnItUnlessItWasPurged(reason: RejectReason?, duplicate: Bool) throws {
        _ = try write([1], from: nil)
        try upload()
        #expect(try store.db.attachmentNames(sha256: page.target, waiting: []))
        let id = try only().mutationID

        if let reason, duplicate {
            let first = FirstResult(mutationID: id, result: .rejected, reason: reason)
            try store.sync.onResults([MutationResult(mutationID: id, result: .duplicate, original: first)])
        } else if let reason {
            try refuse(id, reason)
        } else {
            try askInVain(id)
        }
        try pull([])
        try makeRoom()

        let holds = reason != .linkTargetMissing && reason != .deleted
        #expect(try ink.refused().count == 1)
        #expect(try store.db.attachmentNames(sha256: page.target, waiting: []) == holds)
        #expect(try store.db.inkBlobs(waiting: []).contains(page.target) == holds)
        #expect(store.copies.holds(page.target) == holds)
        #expect(try store.db.attachmentNames(sha256: strokes([1]), waiting: []))
    }

    /// Nothing asks for the PDF once the save is refused. Saved again, the Hub asks for it and gets it.
    @Test func thePDFOfRefusedHandwritingGoesUpOnlyOnceItIsSavedAgain() throws {
        _ = try write([1], from: nil)
        try upload()
        try askInVain(try only().mutationID)
        try pull([])

        try store.sync.askAgainForPDFs()
        #expect(try store.sync.uploads().isEmpty)

        _ = try ink.saveAgain(try refusedFirst())
        try store.retry(try #require(try store.batch().first), missing: [page.target])
        try store.sync.askAgainForPDFs()
        try store.retry(try #require(try store.batch().first), missing: [page.target])
        #expect(try store.sync.uploads().map(\.sha256) == [page.target])
    }

    /// Two windows wrote on in one layer, and both saves are refused: the one is not made from the other.
    @Test(arguments: [false, true]) func droppingWhatOneWindowWroteLeavesWhatTheOtherDid(fromTheGeneralList: Bool) throws {
        let first = try write([1], from: nil)
        try upload(); try takeAll()
        for ink in [[1, 2], [1, 3]] {
            _ = try write(ink, from: first)
            try upload()
            try refuse(try #require(try store.batch().first), .deleted)
        }
        let rejected = Rejected(db: store.db, ink: store.ink)
        let last = try #require(try ink.refused().first { $0.strokes == strokes([1, 3]) })

        if fromTheGeneralList {
            #expect(try rejected.discard(#require(rejected.shown().first { $0.seq == last.seq })) == .dropped)
        } else {
            #expect(try ink.discard(last) == .dropped)
        }

        #expect(try ink.refused().map(\.strokes) == [strokes([1, 2])])
        #expect(try ink.file(strokes([1, 2])) != nil)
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

        let again = try #require(try ink.saveAgain(told.seq).canvas)
        #expect(again.layerID != first.layerID && again.strokes == first.strokes)
        #expect(try ink.refused().isEmpty)
        let sent = try save(try #require(try store.batch().first))
        #expect(sent.baseStrokes == nil && sent.layer.id == again.layerID)
        #expect(try ink.saveAgain(told.seq) == .gone)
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
        #expect(try Rejected(db: store.db, ink: store.ink).shown().count == 1)
        let told = try #require(try ink.refused().first)
        #expect(try ink.discard(told) == .dropped)
        #expect(try rows().isEmpty && stored().isEmpty)
    }

    @Test func aSaveOfAnotherPageMadeFromTheSameStrokesHidesNoRefusedHandwriting() throws {
        _ = try write([1], from: nil)
        try upload()
        try refuse(try only().mutationID, .deleted)
        let second = InkPage(target: page.target, number: 2)
        let same = try #require(try write([1], on: second, from: nil))
        #expect(try same.strokes == strokes([1]))

        _ = try write([1, 2], on: second, from: same)

        #expect(try ink.refused().map(\.page) == [page])
    }

    @Test func whatIsSavedAgainStartsANewLayerFromNothing() throws {
        let first = try #require(try write([1], from: nil))
        try upload(); try takeAll()
        _ = try write([1, 2], from: first)
        try upload()
        try refuse(try #require(try store.batch().first), .deleted)

        let told = try #require(try ink.refused().first)
        let again = try #require(try ink.saveAgain(told.seq).canvas)

        let sent = try save(try #require(try store.batch().first))
        #expect(sent.layer.id == again.layerID && sent.layer.id != first.layerID && sent.baseStrokes == nil)
    }

    @Test(arguments: [false, true]) func droppingRefusedHandwritingDropsAllItWasMadeFrom(fromTheGeneralList: Bool) throws {
        var canvas: Handwriting.Canvas?
        for strokes in [[1], [1, 2], [1, 2, 3], [1, 2, 3, 4]] {
            canvas = try write(strokes, from: canvas)
            try upload()
            try refuse(try #require(try store.batch().first), .deleted)
        }
        #expect(try store.sync.backlog().rejectedMutations == 1, "as many as the user is told of")
        let rejected = Rejected(db: store.db, ink: store.ink)
        let discarded = try fromTheGeneralList
            ? rejected.discard(#require(rejected.shown().first)) : ink.discard(#require(ink.refused().first))
        #expect(discarded == .dropped)
        #expect(try rows().isEmpty && ink.refused().isEmpty)
    }

    @Test func theQuestionSaysHowManySavesBehindItGoToo() throws {
        var canvas: Handwriting.Canvas?
        for (strokes, behind) in [([1], 0), ([1, 2], 1), ([1, 2, 3], 2)] {
            canvas = try write(strokes, from: canvas)
            try upload()
            try refuse(try #require(try store.batch().first), .deleted)

            let warning = try #require(try ink.refused().first).warning
            #expect(warning.contains("되찾을 수 없습니다"))
            #expect(warning.contains("열린 필기에 그 획이 보이면, 더 쓸 때 다시 저장됩니다."))
            #expect(warning.contains("필기 \(behind)개도 지워집니다") == (behind > 0))
            #expect(warning.contains("개도 지워집니다") == (behind > 0))
        }
    }

    /// "확인 필요" tells of refused handwriting as handwriting, on which page of what, and saves it again from there.
    @Test func theGeneralListTellsOfRefusedHandwritingAndSavesItAgain() throws {
        try pull([Change(entity: .attachment, id: "a", rev: 1, deleted: false, data: [
            "id": .string("a"), "capture_id": .string("c"), "role": .string("file"), "blob_sha256": .string(page.target),
            "cloud_policy": .string("local_only"), "original_filename": .string("4주차.pdf"),
        ])])
        _ = try write([1], from: nil)
        try upload()
        try refuse(try only().mutationID, .schema)
        let rejected = Rejected(db: store.db, ink: store.ink)

        let entry = try #require(try rejected.shown().first)
        #expect(entry.ink == (try ink.refused().first) && entry.document == "4주차.pdf")
        #expect(entry.why == entry.ink?.text && entry.ink?.isSavable == true)

        #expect(try rejected.saveAgain(entry) != .gone)
        #expect(try rejected.shown().isEmpty && store.batch().count == 1)
        #expect(try rejected.saveAgain(entry) == .gone, "it is refused no more")
    }

    /// The strokes are gone from this iPad: there is nothing to save again, and it can still be dropped.
    @Test func refusedHandwritingWhoseFileIsGoneIsNotOfferedToBeSavedAgain() throws {
        _ = try write([1], from: nil)
        try upload()
        try refuse(try only().mutationID, .schema)
        try store.deleteBlobFile(strokes([1]))

        let told = try #require(try ink.refused().first)
        #expect(!told.isSavable)
        #expect(try ink.discard(told) == .dropped)
    }

    /// A refused save whose body does not read is no handwriting to show, but still a row the user is told of.
    @Test func aRefusedSaveThatDoesNotReadIsStillListed() throws {
        _ = try write([1], from: nil)
        try store.db.connection.run("UPDATE mutation_outbox SET state = 'rejected', body = '{}'", [])

        #expect(try Rejected(db: store.db, ink: store.ink).shown().map { $0.ink == nil } == [true])
    }

    /// The save the shown one was made from was refused too since, by a restored Hub, and would go with it unasked.
    @Test(arguments: [false, true]) func whatWouldGoUnaskedKeepsRefusedHandwriting(fromTheGeneralList: Bool) throws {
        let first = try write([1, 2], from: nil)
        try upload(); try takeAll()
        _ = try write([1], from: first)
        try upload()
        try refuse(try #require(try store.batch().first), .schema)
        let rejected = Rejected(db: store.db, ink: store.ink)
        let shown = try #require(try rejected.shown().first), told = try #require(try ink.refused().first)
        try store.sync.epochChanged(F.epoch2)
        try refuse(try #require(try store.batch().first), .schema)
        #expect(try rejected.shown().map(\.seq) == [shown.seq], "the list shows the last alone")

        #expect(try (fromTheGeneralList ? rejected.discard(shown) : ink.discard(told)) == .changed)

        #expect(try rows().count == 2)
        #expect(try ink.discard(#require(ink.refused().first)) == .dropped)
        #expect(try rows().isEmpty && ink.discard(told) == .gone)
    }

    /// Written on in a window while a pass runs, and "다시 저장" or "버리기" pressed in another.
    @Test(arguments: [false, true]) func whatWasWrittenOnSinceIsNotSavedAgainBesideItNorSaidToBeDropped(discards: Bool) throws {
        let first = try write([1], from: nil)
        try upload()
        try refuse(try only().mutationID, .schema)
        let told = try #require(try ink.refused().first)
        try whileAPassRuns { _ = try write([1, 2], from: first) }

        if discards {
            #expect(try ink.discard(told) == .changed)
        } else {
            #expect(try ink.saveAgain(told.seq) == .gone)
        }

        #expect(try ink.shown(on: page).layers.map(\.strokes) == [strokes([1, 2])])
    }

    @Test func aRefusalSaysThatAFileIsMissingOnlyWhenItIs() throws {
        _ = try write([1], from: nil)
        try upload()
        let save = try only().mutationID
        for _ in 0..<3 {
            try upload()
            try store.retry(save, missing: [strokes([1])])
        }
        let told = try #require(try ink.refused().first)
        #expect(told.refusal == .blobs)
        #expect(told.text.contains("받지 못했습니다") && !told.text.contains("기기에 없습니다"))

        try store.deleteBlobFile(strokes([1]))
        #expect(try #require(try ink.refused().first).text.contains("기기에 없습니다"))
    }

    @Test func aRefusalOfAWholeBatchDoesNotSayThatAFileIsMissing() throws {
        _ = try write([1], from: nil)
        try upload()
        try store.sync.refuse(mutationID: try only().mutationID)
        let told = try #require(try ink.refused().first)
        #expect(told.refusal == .unanswered && !told.text.contains("기기에 없습니다"))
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
        let rejected = Rejected(db: store.db, ink: store.ink)
        let told = try #require(try rejected.shown().first)
        #expect(try rejected.discard(told) == .dropped)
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

    /// The PDF was purged and added again, and another device wrote on the page before this one read the feed.
    @Test func aPurgeTakesTheHandwritingThoughThePageHasALayerAgain() throws {
        let (canvas, adopt) = try adopted([5])
        try take(adopt)
        _ = try write([5, 6], from: canvas)
        try upload(); try takeAll()
        let second = InkPage(target: page.target, number: 2)
        let stays = try #require(try write([7], on: second, from: nil))
        try upload(); try takeAll()

        try pull([gone("source"), layer("new", [9], by: Self.other), layer(stays.layerID, [7])])
        try clean()

        #expect(try rows().map(\.layer.id) == [stays.layerID])
        #expect(try inkRows() == 1, "the adopt goes with its copy")
        #expect(try stored() == [drawing([7]), strokes([7])])
    }

    /// The save became a sibling of the layer it names, and both are in the feed.
    @Test func aSaveTheHubKeptAsASiblingStaysForTheNextRestore() throws {
        let first = try #require(try write([1], from: nil))
        try upload(); try takeAll()
        _ = try write([1, 2], from: first)
        try upload()
        let sent = try #require(try store.batch().first)
        try takeAll()
        try pull([layer(first.layerID, [9]), layer(sent, [1, 2], conflictOf: first.layerID)])
        #expect(try rows().count == 2)
    }

    /// A resolve takes the layer that was not chosen from the feed too: what made the chosen one goes again after a restore.
    @Test(arguments: [LayerKept.sibling, .both, .original]) func whatTheUserChoseGoesAgainAfterARestore(keep: LayerKept) throws {
        let first = try #require(try write([1], from: nil))
        try upload(); try takeAll()
        let sibling = try twoWindows(from: first)
        try pull([layer(first.layerID, [1, 2]), layer(sibling, [1, 3], conflictOf: first.layerID)])

        try choose(keep, [sibling, first.layerID])

        try pull([
            keep == .sibling ? gone(first.layerID) : layer(first.layerID, [1, 2]),
            keep == .original ? gone(sibling) : layer(sibling, [1, 3]),
        ])
        #expect(try sentAgain() == [strokes([1]), strokes([1, 2]), strokes([1, 3])])
    }

    /// The page is opened again before the restored Hub told of anything (seeds 5522, 7990 and 12866 of the random orders).
    @Test(arguments: [LayerKept.sibling, .both]) func afterARestoreWhatIsWrittenInTheKeptSiblingIsNotAskedAboutAgain(keep: LayerKept) throws {
        let (first, sibling) = try chosenAndRestored(keep)

        let canvas = try #require(try ink.shown(on: page).canvas)
        #expect(canvas == Handwriting.Canvas(layerID: sibling, strokes: strokes([1, 3])))
        for ink in [[1, 3, 4], [1, 3, 5]] {
            _ = try write(ink, from: canvas)
            try upload()
        }

        let untied = try ink.shown(on: page).layers.filter { $0.conflictOf == nil }.map(\.strokes)
        #expect(Set(untied) == Set([strokes([1, 3, 4])] + (keep == .both ? [strokes([1, 2])] : [])))
        #expect(try ink.shown(on: page).conflicts.map(\.original.id) == [sibling], "the two late saves are, and nothing beside \(first)")
    }

    /// The Hub that lost all but the first save refuses the second, so the third goes on in the original and makes no sibling.
    /// What is written on in that sibling is a layer of its own there, and the older look stays beside it.
    @Test(arguments: [LayerKept.sibling, .both]) func aRestoredHubThatRefusesTheOriginalsSaveLeavesTheOlderLookOfTheSibling(keep: LayerKept) throws {
        let (first, sibling) = try chosenAndRestored(keep)
        let next = try #require(try write([1, 3, 4], from: try ink.shown(on: page).canvas))
        try upload()

        var sent: [String] = []
        while let mutation = try store.batch().first {
            let strokes = try store.db.outbox(mutationID: mutation)?.savedLayer?.layer.strokesBlob
            if strokes == self.strokes([1, 2]) { try refuse(mutation, .schema) } else { try take(mutation) }
            sent.append(strokes ?? "the choice")
        }
        #expect(sent == [strokes([1]), strokes([1, 2]), strokes([1, 3]), "the choice", strokes([1, 3, 4])])
        #expect(next.layerID == sibling)
        try pull([layer(first, [1, 3]), layer(sibling, [1, 3, 4])])

        let shown = try ink.shown(on: page)
        #expect(Set(shown.layers.map(\.strokes)) == [strokes([1, 3]), strokes([1, 3, 4])] && shown.conflicts.isEmpty)
        #expect(try ink.refused().map(\.strokes) == [strokes([1, 2])], "it is told of, with its files")
        #expect(try stored().isSuperset(of: [strokes([1, 2]), drawing([1, 2])]))
    }

    /// The save names the layer the canvas named, and the Hub went on with it in the sibling, of which no feed had told.
    @Test(arguments: [false, true]) func whatWasWrittenOnInAnUntoldSiblingGoesAgainAfterItIsChosen(theFirstIsForgotten: Bool) throws {
        let first = try #require(try write([1], from: nil))
        try upload(); try takeAll()
        let sibling = try twoWindows(from: first)
        if theFirstIsForgotten { try store.clock.advance(days: 1) }
        _ = try write([1, 3, 4], from: Handwriting.Canvas(layerID: first.layerID, strokes: strokes([1, 3])))
        try upload(); try takeAll()
        try pull([layer(first.layerID, [1, 2]), layer(sibling, [1, 3, 4], conflictOf: first.layerID)])
        try choose(.sibling, [sibling, first.layerID])
        if theFirstIsForgotten {
            try store.clock.advance(days: 59)
            try store.clock.advance(milliseconds: 1)
            try store.sync.forgetSent()
            #expect(try rows().map(\.layer.strokesBlob) == [strokes([1, 3, 4])])
        }

        try pull([gone(first.layerID), layer(sibling, [1, 3, 4])])

        #expect(try rows().last?.layer.strokesBlob == strokes([1, 3, 4]))
    }

    /// Two conflicts one after the other: the feed keeps the last sibling alone, two steps from the layer that began it.
    @Test func whatLedToTheChosenSiblingGoesAgainThoughNoneOfItsLayersIsLeft() throws {
        let first = try #require(try write([1], from: nil))
        try upload(); try takeAll()
        let sibling = try twoWindows(from: first)
        try pull([layer(first.layerID, [1, 2]), layer(sibling, [1, 3], conflictOf: first.layerID)])
        let on = Handwriting.Canvas(layerID: sibling, strokes: strokes([1, 3]))
        for ink in [[1, 3, 4], [1, 3, 5]] {
            _ = try write(ink, from: on)
            try upload(); try takeAll()
        }
        let chosen = try #require(try store.db.inkRows().last).mutationID

        try pull([gone(first.layerID), gone(sibling), layer(chosen, [1, 3, 5])])

        #expect(try rows().map(\.layer.strokesBlob) == [[1], [1, 2], [1, 3], [1, 3, 4], [1, 3, 5]].map(strokes))
    }

    /// A canvas opened before the choice is on the layer that went. Its strokes are in the sibling the user chose.
    @Test func aCanvasOfTheLayerNotChosenGoesOnInTheOneThatHoldsItsStrokes() throws {
        let first = try #require(try write([1], from: nil))
        try upload(); try takeAll()
        let sibling = try twoWindows(from: first)
        try pull([layer(sibling, [1, 3])])

        _ = try write([1, 3, 4], from: Handwriting.Canvas(layerID: first.layerID, strokes: strokes([1, 3])))

        #expect(try rows().last?.layer.id == sibling)
        #expect(try ink.shown(on: page).layers.map(\.strokes) == [strokes([1, 3, 4])])
    }

    /// A sibling that a save of another layer made is none of this one's, though it holds the strokes the canvas went on from.
    @Test func aSiblingOfAnotherLayerTakesNothingWrittenOnInThisOne() throws {
        let first = try #require(try write([1], from: nil))
        try upload(); try takeAll()
        let sibling = try twoWindows(from: first)
        try pull([layer(first.layerID, [1, 2]), layer(sibling, [1, 3], conflictOf: first.layerID), layer("one", [5])])

        let canvas = try write([1, 3, 4], from: Handwriting.Canvas(layerID: "one", strokes: strokes([1, 3])))

        #expect(canvas?.layerID == "one")
    }

    /// The same, and the layer the canvas names is still in the feed: both were kept, or another device had gone on in it.
    @Test(arguments: ["both kept", "adopted"]) func aCanvasGoesOnInTheSiblingItsSaveMadeThoughItsLayerIsThere(how: String) throws {
        let first = try #require(try write([1], from: nil))
        try upload(); try takeAll()
        let sibling = try twoWindows(from: first)
        let kept = how == "both kept"
        try pull([layer(first.layerID, [1, 2], adoptedBy: kept ? nil : "copy"), layer(sibling, [1, 3])])

        let canvas = try write([1, 3, 4], from: Handwriting.Canvas(layerID: first.layerID, strokes: strokes([1, 3])))

        #expect(canvas?.layerID == sibling)
        #expect(try rows().last?.layer.id == sibling)
        #expect(try Set(ink.shown(on: page).layers.filter { $0.strokes != strokes([1, 2]) }.map(\.strokes)) == [strokes([1, 3, 4])])
        #expect(try ink.shown(on: page).layers.contains { $0.strokes == strokes([1, 2]) } == kept)
    }

    /// The process died between the two steps of queuing: the handwriting is in the Outbox, and its folder is still there.
    @Test func whatIsQueuedWithItsFolderStillThereIsDrawnOnce() throws {
        let first = try #require(try write([1], from: nil))
        try upload(); try takeAll()
        let sibling = try twoWindows(from: first)
        try pull([layer(first.layerID, [1, 2]), layer(sibling, [1, 3], conflictOf: first.layerID)])
        try whileAPassRuns { _ = try write([1, 3, 4], from: Handwriting.Canvas(layerID: first.layerID, strokes: strokes([1, 3]))) }
        let folder = waiting.appending(path: try #require(try folders().first)), aside = store.root.appending(path: "aside")
        try FileManager.default.copyItem(at: folder, to: aside)
        try store.sync.queueWrittenInk()
        try FileManager.default.moveItem(at: aside, to: folder)

        #expect(try Set(ink.shown(on: page).layers.map(\.strokes)) == [strokes([1, 2]), strokes([1, 3, 4])])
    }

    /// The copy as seen became a sibling of an older copy, and the user chose it. The adopt goes again with it: without it
    /// a Hub restored to before both draws the original beside the copy.
    @Test func anAdoptGoesAgainAfterItsCopyAsSeenWasChosen() throws {
        let (canvas, adopt) = try adopted([5])
        try take(adopt)
        try pull([layer("source", [5], by: Self.other, adoptedBy: canvas.layerID), layer(canvas.layerID, [5])])
        try store.sync.epochChanged(F.epoch2)
        try upload(); try take(adopt)
        let seen = try #require(try store.batch().last)
        try take(seen)
        try pull([
            layer("source", [4], by: Self.other, adoptedBy: canvas.layerID), layer(canvas.layerID, [4]),
            layer(seen, [5], conflictOf: canvas.layerID),
        ])
        try choose(.sibling, [seen, canvas.layerID])

        try pull([gone(canvas.layerID), layer(seen, [5])])

        #expect(try store.db.inkRows().map(\.mutationID).prefix(2) == [adopt, seen])
    }

    /// An erased page: every layer without ink holds the same strokes, another device's too.
    @Test func aPurgeTakesErasedHandwritingThoughAnotherDeviceErasedThePageSince() throws {
        let first = try write([1], from: nil)
        try upload(); try takeAll()
        _ = try write([], from: first)
        try upload(); try takeAll()
        try pull([layer("new", [], by: Self.other)])
        #expect(try rows().isEmpty)
    }

    /// Another device saved the same strokes again on the PDF added anew. They are not what this one wrote.
    @Test func aPurgeTakesTheHandwritingThoughAnotherDeviceHoldsTheSameStrokesSince() throws {
        let first = try write([1, 2], from: nil)
        try upload(); try takeAll()
        _ = try write([1, 2, 9], from: first)
        try upload(); try takeAll()

        try pull([layer("new", [1, 2], by: Self.other)])

        #expect(try rows().isEmpty)
    }

    /// The Keychain could not be read as the feed ended. What this Device wrote cannot be told then, and nothing is forgotten.
    @Test func nothingIsForgottenWhileTheDeviceIsNotKnown() throws {
        _ = try write([1], from: nil)
        try upload(); try takeAll()
        let vault = Vault()
        let sync = SyncStore(
            db: store.db, files: store.files, copies: store.copies, deviceID: { vault.deviceID }, now: { [clock = store.clock] in clock.now }
        )
        try pull([gone(#require(try rows().first).layer.id)], with: sync)
        #expect(try rows().count == 1)

        vault.deviceID = Self.device
        try pull([], with: sync)
        #expect(try rows().isEmpty)
    }

    /// Handwriting wholly erased on the way holds the strokes that every erased page holds: it leads to no other.
    @Test(arguments: [false, true])
    func aPurgeTakesErasedHandwritingThoughThisDeviceErasedSomeOnThePageSince(isErasedNow: Bool) throws {
        for ink in [1, 2] {
            var canvas = try write([ink], from: nil)
            try upload(); try takeAll()
            for strokes in isErasedNow ? [[ink, 3], []] : [[], [ink, 3]] {
                canvas = try write(strokes, from: canvas)
                try upload(); try takeAll()
            }
        }
        let new = try #require(try rows().last).layer.id
        #expect(try rows().count == 6)

        try pull([layer(new, isErasedNow ? [] : [2, 3])])

        #expect(try rows().map(\.layer.id) == [new, new, new])
    }

    /// The copy as seen waits for the answer of its adopt, which the feed cannot have yet.
    @Test func aCopyAsSeenWithoutAnAnswerStaysThoughTheFeedHasNoSuchLayer() throws {
        let (canvas, _) = try adopted([5])
        try pull([layer("source", [5, 6], by: Self.other)])
        #expect(try rows().map(\.layer.id) == [canvas.layerID])
    }

    @Test func refusedHandwritingStaysThoughThePDFWasPurged() throws {
        let first = try #require(try write([1], from: nil))
        try upload(); try takeAll()
        _ = try write([1, 2], from: first)
        try upload()
        try refuse(try #require(try store.batch().first), .deleted)

        try pull([gone(first.layerID)])

        #expect(try ink.refused().map(\.strokes) == [strokes([1, 2])])
        #expect(try rows().count == 1)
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

    /// Which layer the strokes of a canvas are in is known from the feed, which goes at the move: what was written as a pass ran
    /// is queued before.
    @Test func whatWaitsAtAMoveStaysInTheLayerItWasWrittenOn() throws {
        let first = try #require(try write([1], from: nil))
        try upload(); try takeAll()
        let sibling = try twoWindows(from: first)
        try pull([layer(first.layerID, [1, 2]), layer(sibling, [1, 3], conflictOf: first.layerID)])
        try whileAPassRuns {
            _ = try write([1, 3, 5], from: Handwriting.Canvas(layerID: first.layerID, strokes: strokes([1, 3])))
        }
        #expect(try ink.shown(on: page).layers.first { $0.id == sibling }?.strokes == strokes([1, 3, 5]))

        try store.sync.changeHub()

        let after = try ink.shown(on: page).layers.map { [$0.id, $0.strokes] }
        #expect(after == [[sibling, strokes([1, 3, 5])]])
    }

    /// What the previous Hub answered means nothing to the new one, which has neither the source nor the files.
    @Test(arguments: [false, true]) func anotherHubGetsWhatWasSeenOfACopyThoughTheUserTakesBackWhatIsOnIt(isAdoptAnswered: Bool) throws {
        let (canvas, adopt) = try adopted([5, 6])
        try take(adopt)
        let next = try #require(try write([5, 6, 7], from: canvas))
        try upload()
        let later = try #require(try store.batch().first)
        try take(later)
        try pull([layer(canvas.layerID, [5, 6, 7])])
        try store.sync.epochChanged(F.epoch2)
        if isAdoptAnswered { try remember(adopt) }

        try store.sync.changeHub()
        try store.sync.knowHub(hubID: F.otherHubID, epoch: F.epoch2)
        if !isAdoptAnswered { try refuse(adopt, .linkTargetMissing) }
        var sent: [String] = []
        while let mutation = try store.batch().first, mutation != later {
            sent.append(try save(mutation).layer.strokesBlob)
            try take(mutation)
        }
        try store.retry(later, missing: [strokes([5, 6, 7])])
        _ = try write([5, 6], from: next)
        try upload()

        #expect(try (sent + sendAll()).contains(strokes([5, 6])))
        #expect(try store.db.inkRows(in: unsentStates).isEmpty)
    }

    @Test func refusedHandwritingDoesNotGoToAnotherHubUntilTheUserSavesItAgain() throws {
        _ = try write([1], from: nil)
        try upload()
        try refuse(try only().mutationID, .linkTargetMissing)
        let item = try store.create("자료구조")
        try store.answer(item, .rejected)

        try store.sync.changeHub()
        try store.sync.knowHub(hubID: F.otherHubID, epoch: F.epoch2)

        #expect(try store.batch() == [item], "what else was refused goes")
        #expect(try ink.refused().map(\.strokes) == [strokes([1])])
        #expect(try ink.saveAgain(try refusedFirst()) != .gone)
        try upload()
        #expect(try store.batch().count == 2)
    }

    @Test func handwritingAnOldHubDoesNotApplyStaysAndTheRestGoes() throws {
        _ = try write([1], from: nil)
        try upload()
        let item = try store.create("자료구조")
        #expect(try store.sync.nextBatch(withholding: [layerSave]).map(\.mutationID) == [item])
        #expect(try store.sync.firstPending(withholding: [layerSave]) == item)
        #expect(try store.sync.hasInkToSend())
    }

    // MARK: what a page draws, and where its canvas starts

    private func overlay(_ id: String, of strokes: [Int], at created: String = "2026-03-02T00:00:00.000Z") -> Change {
        Change(entity: .artifact, id: id, rev: 1, deleted: false, data: [
            "id": .string(id), "artifact_type": .string("overlay"), "subject_ref": .string("blob:\(self.strokes(strokes))"),
            "job_key": .string(id), "pipeline_version": .string("1"), "input_hashes": .array([]),
            "content_blob": .string(Self.sha(id)), "created_at": .string(created),
        ])
    }

    @Test func aPageDrawsItsOwnFromTheDrawingAndTheRestFromTheHubsOverlayInTheOrderOfTheirIds() throws {
        try pull([
            layer("c", [1], by: Self.other), layer("a", [2], by: Self.other), layer("b", [3], by: Self.other),
            layer("e", [], by: Self.other), layer("f", [4], by: Self.other, adoptedBy: "x"),
            overlay("old", of: [1]), overlay("new", of: [1], at: "2026-03-03T00:00:00.000Z"), overlay("other", of: [2]),
        ])
        let own = try #require(try write([5], from: nil))

        let shown = try ink.ink(on: page)

        let expected: [String: PageInk.Look] = [
            "a": .overlay(Self.sha("other")), "b": .notDrawn, "c": .overlay(Self.sha("new")), own.layerID: .drawing(drawing([5])),
        ]
        #expect(shown.layers.map(\.id) == expected.keys.sorted())
        #expect(Dictionary(uniqueKeysWithValues: shown.layers.map { ($0.id, $0.look) }) == expected)
        #expect(shown.own == own.layerID && shown.conflicts == 0 && shown.refused == 0)
        #expect(shown.others == 3, "the erased one and its own are not gone on in")
    }

    /// What this device wrote is drawn as soon as it is written, also while a pass holds the store.
    @Test func whatIsWrittenWhileAPassRunsIsDrawnAtOnce() throws {
        try whileAPassRuns {
            _ = try write([1], from: nil)
            #expect(try ink.ink(on: page).layers.map(\.look) == [.drawing(drawing([1]))])
        }
    }

    /// Its strokes are another Device's, whatever files are here: the Hub's look of them is what every screen draws.
    @Test func anothersLayerIsDrawnFromTheOverlayThoughItsDrawingIsHere() throws {
        _ = try write([1], on: InkPage(target: page.target, number: 2), from: nil)
        try pull([layer("a", [1], by: Self.other), overlay("drawn", of: [1])])
        #expect(try ink.ink(on: page).layers.map(\.look) == [.overlay(Self.sha("drawn"))])
    }

    /// The files of an answered save go after their time: the layer is drawn as any other then.
    @Test func ownHandwritingWhoseFilesAreGoneIsDrawnFromTheOverlay() throws {
        try pull([layer("a", [1]), overlay("drawn", of: [1])])
        #expect(try ink.ink(on: page).layers.map(\.look) == [.overlay(Self.sha("drawn"))])
        #expect(try ink.ink(on: page).own == "a")
    }

    @Test func aPageCountsWhatWaitsForAChoiceAndWhatWasRefused() throws {
        try pull([layer("a", [1], by: Self.other), layer("b", [2], by: Self.other, conflictOf: "a")])
        _ = try write([3], from: nil)
        try upload()
        try refuse(try only().mutationID, .schema)

        let shown = try ink.ink(on: page)

        #expect(shown.conflicts == 1 && shown.refused == 1)
        #expect(shown.layers.map(\.id) == ["a", "b"])
    }

    private struct NotAsked: Error {}

    @Test func aCanvasStartsEmptyOnAPageThisDeviceHasNotWrittenOn() throws {
        try pull([layer("a", [1], by: Self.other)])
        #expect(try ink.start(on: page) { _ in throw NotAsked() } == .ready(nil, drawing: nil))
    }

    @Test func aCanvasStartsFromWhatThisDeviceKeeps() throws {
        let canvas = try write([1], from: nil)
        #expect(try ink.start(on: page) { _ in throw NotAsked() } == .ready(canvas, drawing: drawingFile([1])))
    }

    /// Never an empty canvas over handwriting that did not come: the first stroke would take its place.
    @Test func aCanvasFetchesOwnHandwritingWhoseFilesAreGoneOrDoesNotStart() throws {
        try pull([layer("a", [1])])
        #expect(try ink.start(on: page) { _ in .unavailable(.offline) } == .unavailable(.offline))

        let files = try written([1])
        let started = try ink.start(on: page) { sha256 in .ready(sha256 == self.drawing([1]) ? files.0 : files.1) }

        #expect(started == .ready(Handwriting.Canvas(layerID: "a", strokes: strokes([1])), drawing: drawingFile([1])))
    }

    @Test(arguments: [#"{"v":2,"page_box":{"w":1,"h":1,"rotation":0},"strokes":[]}"#,
                      #"{"v":1,"page_box":{"w":1,"h":1,"rotation":0},"strokes":[],"notes":[]}"#])
    func aCanvasDoesNotStartOnWhatANewerAppWrote(newer: String) throws {
        for isHere in [false, true] { try aCanvasDoesNotStart(on: newer, isHere: isHere) }
    }

    private func aCanvasDoesNotStart(on newer: String, isHere: Bool) throws {
        var change = layer("a", [1])
        change.data?["strokes_blob"] = .string(Self.sha(newer))
        try pull([change])
        let files = try written([1])
        try Data(newer.utf8).write(to: files.1)

        if isHere {
            for file in [files.0, files.1] { _ = try store.files.put(try #require(InputStream(url: file))) }
        }
        #expect(try ink.start(on: page) { sha256 in .ready(sha256 == self.drawing([1]) ? files.0 : files.1) } == .newer)
        #expect(try inkRows() == 0)
    }

    @Test func aSaveWhileTheUserStillWritesAsksForNoPassUntilItIsSent() throws {
        _ = try ink.save(file([1]), drawing: drawingFile([1]), on: page, from: nil, sends: false)
        #expect(wrote.times == 0)
        #expect(try rows().count == 1, "it is queued all the same")
        ink.send()
        #expect(wrote.times == 1)
    }

    // MARK: helpers

    struct PassRuns: StoreGate {
        func betweenPasses<T>(_ body: () throws -> T) throws -> T { try body() }
    }

    /// What ink writes in body is on the disk and not queued yet.
    private func whileAPassRuns(_ body: () throws -> Void) throws {
        let own = ink
        defer { ink = own }
        ink = Handwriting(db: store.db, files: store.files, copies: store.copies, gate: PassRuns(), deviceID: { Self.device }, wrote: { [wrote] in wrote.times += 1 })
        try body()
    }

    private var waiting: URL { store.files.directory.appending(path: "written", directoryHint: .isDirectory) }
    private func folders() throws -> [String] { try FileManager.default.contentsOfDirectory(atPath: waiting.path).sorted() }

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

    private func goOn(in id: String, _ strokes: [Int]) throws {
        let files = try written(strokes)
        let source = try #require(try ink.shown(on: page).layers.first { $0.id == id })
        _ = try #require(try ink.adopt(source, drawing: files.0, strokes: files.1).done)
    }

    /// Goes on in a layer of another device, and gives the adopt's mutation_id.
    private func adopted(_ strokes: [Int]) throws -> (Handwriting.Canvas, String) {
        try pull([layer("source", strokes, by: Self.other)])
        try fetch(Self.slides)
        let files = try written(strokes)
        let source = try #require(try ink.shown(on: page).layers.first)
        let canvas = try #require(try ink.adopt(source, drawing: files.0, strokes: files.1).done)
        return (canvas, try #require(try store.db.inkRows().first { $0.op == layerAdopt }).mutationID)
    }

    /// Two windows write on from first, and the Hub makes the second a sibling. Gives its id.
    private func twoWindows(from first: Handwriting.Canvas) throws -> String {
        _ = try write([1, 2], from: first)
        try upload(); try takeAll()
        _ = try write([1, 3], from: first)
        try upload()
        let sibling = try #require(try store.batch().first)
        try takeAll()
        return sibling
    }

    private func choose(_ keep: LayerKept, _ conflict: (sibling: Handwriting.Layer, original: Handwriting.Layer)) throws -> Handwriting.Chosen {
        try ink.resolve(conflict.sibling, conflict.original, keep: keep, seen: [conflict.sibling.strokes, conflict.original.strokes])
    }

    /// The user chooses between the two layers, and the Hub takes it.
    private func choose(_ keep: LayerKept, _ ids: [String]) throws {
        let shown = try ink.shown(on: page).layers
        let two = try ids.map { id in try #require(shown.first { $0.id == id }) }
        #expect(try ink.resolve(two[0], two[1], keep: keep, seen: [two[0].strokes, two[1].strokes]) == .done)
        try takeAll()
    }

    /// The user keeps the sibling [1, 3] of [1, 2], and the Hub is restored from before. Gives the ids of the two.
    private func chosenAndRestored(_ keep: LayerKept) throws -> (String, String) {
        let first = try #require(try write([1], from: nil))
        try upload(); try takeAll()
        let sibling = try twoWindows(from: first)
        try pull([layer(first.layerID, [1, 2]), layer(sibling, [1, 3], conflictOf: first.layerID)])
        try choose(keep, [sibling, first.layerID])
        try pull([keep == .sibling ? gone(first.layerID) : layer(first.layerID, [1, 2]), layer(sibling, [1, 3])])
        try store.sync.epochChanged(F.epoch2)
        return (first.layerID, sibling)
    }

    /// The strokes of the saves a restored Hub gets again, as they are queued.
    private func sentAgain() throws -> [String] {
        try store.sync.epochChanged(F.epoch2)
        return try store.db.inkRows(in: unsentStates).compactMap(\.savedLayer?.layer.strokesBlob)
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

    /// The Hub takes all there is to send, one by one. Gives the strokes of the saves.
    private func sendAll() throws -> [String] {
        var sent: [String] = []
        while let mutation = try store.batch().first {
            if let save = try store.db.outbox(mutationID: mutation)?.savedLayer { sent.append(save.layer.strokesBlob) }
            try take(mutation)
        }
        return sent
    }

    private func ops(_ batch: [String]) throws -> [String] {
        try batch.map { try #require(try store.db.outbox(mutationID: $0)).op }
    }

    /// The Hub takes all there is to send, each batch at once as the engine sends it. Gives the ops of the batches.
    private func sendWholeBatches() throws -> [[String]] {
        var sent: [[String]] = []
        while case let batch = try store.batch(), !batch.isEmpty {
            sent.append(try ops(batch))
            try store.sync.onResults(batch.map { MutationResult(mutationID: $0, result: .applied) })
        }
        return sent
    }

    private func refuse(_ mutationID: String, _ reason: RejectReason) throws {
        try store.sync.onResults([MutationResult(mutationID: mutationID, result: .rejected, reason: reason)])
    }

    /// The Hub asks for the PDF once more often than it may.
    private func askInVain(_ mutationID: String) throws {
        for _ in 0..<SyncStore.commitRetries {
            try store.retry(mutationID, missing: [page.target])
            try upload()
        }
        #expect(try store.state(of: mutationID) == .rejected)
    }

    private func remember(_ mutationID: String) throws {
        let first = FirstResult(mutationID: mutationID, result: .applied)
        try store.sync.onResults([MutationResult(mutationID: mutationID, result: .duplicate, original: first)])
    }

    private func pull(_ changes: [Change], with other: SyncStore? = nil) throws {
        seq += 1
        let sync = other ?? store.sync
        try sync.beginPull()
        try sync.applyPage(store.lastPage(cursor: seq, changes))
    }

    private func clean() throws {
        try LocalCleanup(db: store.db, files: store.files, gate: Ungated(), now: { self.store.clock.now }, retentionDays: { 7 }).sweepUnnamed()
    }

    private func layer(
        _ id: String, _ strokes: [Int], by device: String = device, on other: InkPage? = nil, conflictOf: String? = nil,
        adoptedBy: String? = nil
    ) -> Change {
        let page = other ?? page
        var data: [String: JSONValue] = [
            "id": .string(id), "rev": .integer(1), "target_blob_sha256": .string(page.target), "page_number": .integer(page.number),
            "author_device_id": .string(device), "drawing_blob": .string(drawing(strokes)),
            "strokes_blob": .string(self.strokes(strokes)), "has_ink": .bool(!strokes.isEmpty),
        ]
        if let conflictOf { data["conflict_of"] = .string(conflictOf) }
        if let adoptedBy { data["adopted_by"] = .string(adoptedBy) }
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

    private func refusedFirst() throws -> Int64 { try #require(try ink.refused().first).seq }

    /// Another copy is fetched into a folder that may hold no more than it.
    private func makeRoom() throws {
        try fetch("%PDF-1.7 another", into: HubCopies(directory: store.copies.directory, now: { 0 }, mostBytes: 1))
    }

    private func fetch(_ content: String, into copies: HubCopies? = nil) throws {
        _ = try (copies ?? store.copies).fetching(Self.sha(content)) { fetch in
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

    /// As aLateStrokeStaysInSightAsTheOpenCanvasGoesBackToWhatWasSent, with a pull after the open canvas wrote first.
    @Test func aLateStrokeStaysInSightThoughTheOpenCanvasGoesBackToWhatTheFeedTold() throws {
        let one = try #require(try write([1], from: nil))
        try upload(); try takeAll()
        try pull([layer(one.layerID, [1])])
        let two = try #require(try write([1, 3], from: one))
        try upload(); try takeAll()
        try pull([layer(one.layerID, [1, 3])])
        #expect(try store.db.inkRows(in: overlaidStates).isEmpty)
        _ = try write([1, 2], from: one)
        try upload(); try takeAll()
        #expect(try Set(ink.shown(on: page).layers.map(\.strokes)) == [strokes([1, 2]), strokes([1, 3])], "before")
        let three = try #require(try write([1, 3, 4], from: two))
        try upload(); try takeAll()
        #expect(try Set(ink.shown(on: page).layers.map(\.strokes)) == [strokes([1, 2]), strokes([1, 3, 4])], "a stroke more")
        _ = try write([1, 3], from: three)
        #expect(try Set(ink.shown(on: page).layers.map(\.strokes)) == [strokes([1, 2]), strokes([1, 3])], "held")
        try upload(); try takeAll()
        #expect(try Set(ink.shown(on: page).layers.map(\.strokes)) == [strokes([1, 2]), strokes([1, 3])], "taken, and not pulled yet")
    }

    /// It goes to a restored Hub before what the user writes on in it.
    @Test(arguments: [false, true]) func theCopyAsSeenStaysThoughTheUserWritesOnBeforeItWent(wasTaken: Bool) throws {
        let (canvas, adopt) = try adopted([5])
        if wasTaken { try take(adopt) }
        try store.sync.epochChanged(StoreFixture.epoch2)
        _ = try write([5, 6], from: canvas)
        #expect(try store.db.inkRows().contains { $0.savedLayer?.isCopyAsSeen == true })
    }

    /// The strokes a save was made from are in another Device's layer alone.
    @Test func whatIsTakenBackToAnotherDevicesStrokesIsStillSaved() throws {
        let (root, other) = ("10000000-0000-4000-8000-000000000001", "20000000-0000-4000-8000-000000000002")
        try pull([layer(root, [1, 3]), layer(other, [1], by: Self.other)])
        let from = Handwriting.Canvas(layerID: root, strokes: strokes([1]))
        let next = try write([1, 2], from: from)
        _ = try write([1], from: next)
        let shown = try ink.shown(on: page).layers
        #expect(shown.filter(\.isOwn).map(\.strokes).contains(strokes([1])), "\(shown.map { ($0.isOwn, $0.conflictOf ?? "-") })")
    }
}

extension Handwriting.Adopted {
    var done: Handwriting.Canvas? {
        if case .done(let done) = self { done } else { nil }
    }
}
