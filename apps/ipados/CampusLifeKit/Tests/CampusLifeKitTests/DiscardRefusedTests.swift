import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// "버리기" of a Capture the Hub refused, which may delete the only original (#253 decisions 4 and 5): what the question
/// says goes, and that nothing goes unless the Capture is still as the user was asked.
final class DiscardRefusedTests {
    typealias F = StoreFixture

    static let lecture = "6d1f0a52-7c3e-4b8f-9a21-5e4d3c2b1a01"
    static let note = "6d1f0a52-7c3e-4b8f-9a21-5e4d3c2b1a04"
    static let originalsGo = "Hub가 받지 않은 기록입니다. 이 iPad에 있는 원본도 지워지고, 다른 곳에 사본이 없으면 되찾을 수 없습니다."
    static let wordsGo = "Hub가 받지 않은 기록입니다. 적어 둔 링크나 메모가 지워집니다."
    static let filesStay = "Hub가 받지 않은 기록입니다. 이 기록만 지워집니다. 파일은 다른 기록이 쓰고 있어 남습니다."
    static let noFile = "Hub가 받지 않은 기록입니다. 이 기록만 지워집니다. 이 iPad에 원본이 없습니다."
    static let waiting = "이어 줄 대상이 아직 Hub에 없습니다. 돌아오면 저절로 다시 보냅니다."
    static let unlessDropped = "버리지 않으면, 이어 줄 대상이 Hub에 돌아올 때 저절로 다시 보냅니다."

    let store: StoreFixture

    init() throws {
        store = try StoreFixture()
        try store.sync.knowHub(hubID: F.hubID, epoch: F.epoch)
    }

    // MARK: what the question says

    @Test func itSaysThatTheOriginalsOnThisIPadGo() throws {
        let id = try capture([F.abc, F.nist448])
        try refuse(id, .schema)

        let asked = try asked(id)

        #expect(asked.originals == [F.abcSHA, F.nist448SHA])
        #expect(asked.warning == Self.originalsGo)
    }

    /// Not as its row says it: once dropped, nothing goes again.
    @Test func oneWhoseTargetIsNotBackSaysThatItGoesAgainUnlessItIsDropped() throws {
        let id = try capture([F.abc], about: Self.lecture)
        try refuse(id, .linkTargetMissing)

        #expect(try asked(id).warning == "\(Self.originalsGo)\n\(Self.unlessDropped)")
    }

    /// Its sha256 is known whether its file is here or not: only the files are the user's.
    @Test func itSaysTheOriginalsGoWhileOneIsHereAndNamesOnlyThose() throws {
        let id = try capture([F.abc, F.nist448])
        try refuse(id, .schema)
        try store.deleteBlobFile(F.abcSHA)

        let asked = try asked(id)

        #expect(asked.originals == [F.nist448SHA])
        #expect(asked.warning == Self.originalsGo)
    }

    @Test(arguments: [false, true]) func withNoOriginalHereItSaysThatTheLinkGoes(hadAFile: Bool) throws {
        let id = try capture(hadAFile ? [F.abc] : [], url: "https://example.invalid/a")
        try refuse(id, .schema)
        if hadAFile { try store.deleteBlobFile(F.abcSHA) }

        let asked = try asked(id)

        #expect(asked.originals.isEmpty)
        #expect(asked.warning == Self.wordsGo)
    }

    @Test func withNoOriginalHereItSaysThatTheMemoGoes() throws {
        let id = try store.captures.open(origin: Origin(type: .manual), userNote: "합성 메모")
        try store.captures.seal(captureID: id)
        try refuse(id, .schema)

        #expect(try asked(id).warning == Self.wordsGo)
    }

    /// Nor is a link or a memo spoken of that it does not hold. Another Capture that names the lost file changes nothing.
    @Test(arguments: [false, true]) func oneWhoseOnlyFileIsLostSaysThatNoOriginalIsHere(isShared: Bool) throws {
        let id = try capture([F.abc])
        if isShared { _ = try capture([F.abc]) }
        try refuse(id, .schema)
        try store.deleteBlobFile(F.abcSHA)

        #expect(try asked(id).warning == Self.noFile)
    }

    /// Two refused Captures of one file: neither question says that a link or a memo goes, nor that the file does.
    @Test func aFileAnotherCaptureHoldsIsSaidToStay() throws {
        let one = try capture([F.abc]), two = try capture([F.abc])
        try refuse(one, .schema)
        try refuse(two, .schema)

        #expect(try asked(one).warning == Self.filesStay)
        #expect(try asked(two).warning == Self.filesStay)

        #expect(try store.captures.discardRejected(asked(one)) == .dropped)
        #expect(store.files.has(F.abcSHA))
        #expect(try asked(two).warning == Self.originalsGo)
    }

    /// Nor one the Hub took whose delete it refused, as for another device's edit.
    @Test func onlyARefusedCommitIsAskedAbout() throws {
        let waiting = try capture([F.abc])
        let taken = try capture([F.nist448])
        try store.answer(try store.commitOf(taken), .applied)
        let delete = newID()
        try store.db.enqueue(.delete(Delete(mutationID: delete, entity: .capture, id: taken)), state: .pending)
        try refuse(mutation: delete, .schema)

        #expect(try store.captures.recent().map(\.id) == [taken, waiting])
        #expect(try store.captures.recent().allSatisfy { $0.refused == nil })
    }

    // MARK: what changes while it is asked

    @Test func oneSentAgainWhileItWasAskedKeepsItsRowAndItsOriginals() throws {
        let id = try capture([F.abc], about: Self.lecture)
        try refuse(id, .linkTargetMissing)
        let asked = try asked(id)

        try pull([item(Self.lecture)])
        #expect(try store.captures.discardRejected(asked) == .changed)
        #expect(try store.batch() == [store.commitOf(id)])

        try store.answer(try store.commitOf(id), .applied)
        #expect(try store.captures.discardRejected(asked) == .changed)
        #expect(try store.captures.recent().map(\.transfer) == [.committed])
        #expect(store.files.has(F.abcSHA))
    }

    /// It went again and was refused again, for another reason or the same: the user was asked about the refusal before.
    @Test(arguments: [RejectReason.schema, .linkTargetMissing]) func oneRefusedAgainWhileItWasAskedIsAskedAboutAnew(_ reason: RejectReason) throws {
        let id = try capture([F.abc], about: Self.lecture)
        try refuse(id, .linkTargetMissing)
        let before = try asked(id)
        try pull([item(Self.lecture)])
        try refuse(id, reason)

        #expect(try store.captures.discardRejected(before) == .changed)
        #expect(store.files.has(F.abcSHA))

        #expect(try store.captures.discardRejected(asked(id)) == .dropped)
        #expect(!store.files.has(F.abcSHA))
        #expect(try store.db.outboxRows(in: TransferState.allCases).isEmpty)
    }

    /// It went to another Hub in another window, under the mutation_id it had, and that Hub refused it too.
    @Test func oneThatAnotherHubRefusedWhileItWasAskedIsAskedAboutAnew() throws {
        let id = try capture([F.abc])
        try refuse(id, .schema)
        let before = try asked(id)
        try store.sync.changeHub()
        try store.sync.knowHub(hubID: F.otherHubID, epoch: F.epoch2)
        try store.clock.advance(milliseconds: 1000)
        try refuse(id, .schema)

        #expect(try store.captures.discardRejected(before) == .changed)
        #expect(store.files.has(F.abcSHA))
    }

    /// Neither refusal has the time of an answer: the commit was set aside here, or the Hub kept asking for its file.
    @Test(arguments: ["set aside", "asked for again"]) func aRefusalOfAnotherHubIsAnotherWithoutATimeToo(how: String) throws {
        let id = try capture([F.abc])
        func refuse() throws {
            if how == "set aside" { return try store.sync.refuse(mutationID: store.commitOf(id)) }
            for _ in 0..<3 {
                try store.retry(try store.commitOf(id), missing: [F.abcSHA])
                if try store.db.blob(sha256: F.abcSHA)?.state != TransferState.stored.column { try store.storeBlob(F.abcSHA) }
            }
        }
        try refuse()
        let before = try asked(id)
        try store.sync.changeHub()
        try store.sync.knowHub(hubID: F.otherHubID, epoch: F.epoch2)
        try refuse()

        #expect(try store.captures.discardRejected(before) == .changed)
        #expect(store.files.has(F.abcSHA))
        #expect(try store.captures.discardRejected(asked(id)) == .dropped)
    }

    /// As many originals go as the user was told of, and one is another: the file told of was lost, and the other Capture
    /// that held the second was dropped.
    @Test func anotherOriginalThanTheOneSaidToGoDoesNotGo() throws {
        let id = try capture([F.abc, F.nist448])
        let other = try capture([F.abc])
        try refuse(id, .schema)
        try refuse(other, .schema)
        let before = try asked(id)
        #expect(before.originals == [F.nist448SHA])
        #expect(try store.captures.discardRejected(asked(other)) == .dropped)
        try store.deleteBlobFile(F.nist448SHA)
        #expect(try asked(id).originals == [F.abcSHA])

        #expect(try store.captures.discardRejected(before) == .changed)
        #expect(store.files.has(F.abcSHA))
    }

    /// What is only said decides nothing: the user agreed to what goes.
    @Test func aYesHoldsWhileOnlyTheWordsChange() throws {
        let id = try capture([F.abc])
        _ = try capture([F.abc])
        try refuse(id, .schema)
        let before = try asked(id)
        _ = try relation("item:\(Self.note)", "capture:\(id)")
        try store.deleteBlobFile(F.abcSHA)
        #expect(try asked(id).warning != before.warning)

        #expect(try store.captures.discardRejected(before) == .dropped)
    }

    /// Two windows: the file stayed with the other Capture as this one was asked about, and then that one was dropped.
    @Test func anOriginalThatWasNotSaidToGoDoesNotGo() throws {
        let id = try capture([F.abc])
        let other = try capture([F.abc])
        try refuse(id, .schema)
        try refuse(other, .schema)
        let before = try asked(id)
        #expect(try store.captures.discardRejected(asked(other)) == .dropped)

        #expect(try store.captures.discardRejected(before) == .changed)
        #expect(store.files.has(F.abcSHA))

        #expect(try asked(id).warning == Self.originalsGo)
        #expect(try store.captures.discardRejected(asked(id)) == .dropped)
        #expect(!store.files.has(F.abcSHA))
    }

    /// A double tap, or the same question answered in two windows.
    @Test func theSecondYesToOneQuestionFindsItGone() throws {
        let id = try capture([F.abc])
        try refuse(id, .schema)
        let asked = try asked(id)

        #expect(try store.captures.discardRejected(asked) == .dropped)
        #expect(try store.captures.discardRejected(asked) == .gone)
    }

    /// While a pass holds the store nothing goes: an upload may be reading the file.
    @Test func nothingGoesWhileThePassHoldsTheStore() throws {
        struct Held: StoreGate {
            func betweenPasses<T>(_ body: () throws -> T) throws -> T { throw StoreError.notNow("a pass runs") }
        }
        let id = try capture([F.abc])
        try refuse(id, .schema)
        let asked = try asked(id)
        let now = store.clock.now
        let held = CaptureOutbox(db: store.db, files: store.files, now: { now }, gate: Held())

        #expect(throws: StoreError.self) { try held.discardRejected(asked) }

        #expect(try self.asked(id) == asked)
        #expect(store.files.has(F.abcSHA))
    }

    /// As an earlier build left them, with an answer or none.
    @Test func whatAnEarlierBuildLeftRefusedIsAskedAboutAndDropped() throws {
        let answered = try capture([F.abc], about: Self.lecture)
        let unanswered = try capture([F.nist448])
        let first = try #require(try store.db.lastOutbox(entity: "capture", entityID: answered))
        let second = try #require(try store.db.lastOutbox(entity: "capture", entityID: unanswered))
        let result = #"{"mutation_id":"\#(first.mutationID)","result":"rejected","reason":"link_target_missing"}"#
        try store.db.decided(seq: first.seq, to: .rejected, result: result, nowMs: 5)
        try store.db.move(seq: second.seq, to: .rejected)
        try store.reopen()

        #expect(try asked(answered).warning == "\(Self.originalsGo)\n\(Self.unlessDropped)")
        #expect(try asked(unanswered).warning == Self.originalsGo)
        #expect(try store.captures.discardRejected(asked(answered)) == .dropped)
        #expect(try store.captures.discardRejected(asked(unanswered)) == .dropped)
        #expect(try store.files.stored().isEmpty)
    }

    /// The Capture is gone all the same, and the cleanup deletes the file later.
    @Test func aFileThatCannotBeDeletedDoesNotKeepItsCapture() throws {
        let id = try capture([F.abc])
        try refuse(id, .schema)
        let asked = try asked(id)
        let stuck = BlobFiles(directory: store.files.directory) { _ in throw StoreError.refused("the file cannot be deleted") }
        let clock = store.clock
        let captures = CaptureOutbox(db: store.db, files: stuck, now: { clock.now })

        #expect(try captures.discardRejected(asked) == .dropped)

        #expect(store.files.has(F.abcSHA))
        #expect(try store.captures.recent().isEmpty)
        #expect(try store.db.namedBlobs(waiting: []).isEmpty)
    }

    // MARK: the links to it

    /// Those that still wait to go, refused or not; not one the user deleted, nor one to another Capture.
    @Test func itSaysHowManyLinksHereGoNowhereAndTheyStayWithoutWaiting() throws {
        let id = try capture([F.abc])
        let other = try capture([F.nist448])
        let refused = try relation("item:\(Self.note)", "capture:\(id)")
        try refuse(mutation: refused.mutationID, .linkTargetMissing)
        try refuse(id, .schema)
        #expect(try asked(id).warning == "\(Self.originalsGo)\n이 기록에 이어 둔 연결 1개도 보내지 못합니다.")
        let pending = try relation("item:\(Self.lecture)", "capture:\(id)")
        let elsewhere = try relation("item:\(Self.note)", "capture:\(other)")
        try refuse(mutation: elsewhere.mutationID, .linkTargetMissing)
        let deleted = try relation("capture:\(id)", "item:\(Self.note)")
        try refuse(mutation: deleted.mutationID, .linkTargetMissing)
        try store.db.enqueue(.delete(Delete(mutationID: newID(), entity: .relation, id: deleted.id)), state: .pending)
        #expect(try asked(id).warning == "\(Self.originalsGo)\n이 기록에 이어 둔 연결 2개도 보내지 못합니다.")

        #expect(try store.captures.discardRejected(asked(id)) == .dropped)

        let rows = Dictionary(uniqueKeysWithValues: try Rejected(db: store.db, ink: store.ink).shown().map { ($0.entityID, $0) })
        #expect(Set(rows.keys) == [refused.id, pending.id, elsewhere.id, deleted.id])
        #expect(rows.values.filter(\.waits).map(\.entityID) == [elsewhere.id])
        #expect(rows[refused.id]?.why == "이어 줄 대상이 Hub에 없습니다.")
        #expect(rows[pending.id]?.why == "이어 줄 대상이 Hub에 없습니다.")
        #expect(try Rejected(db: store.db, ink: store.ink).discard(#require(rows[pending.id])) == .dropped)
    }

    /// The links are set aside with the Capture alone: a yes that dropped nothing leaves them waiting.
    @Test func aYesThatDropsNothingLeavesItsLinksWaiting() throws {
        let id = try capture([F.abc], about: Self.lecture)
        let link = try relation("item:\(Self.note)", "capture:\(id)")
        try refuse(id, .linkTargetMissing)
        try refuse(mutation: link.mutationID, .linkTargetMissing)
        let before = try asked(id)
        try pull([item(Self.lecture)])

        #expect(try store.captures.discardRejected(before) == .changed)

        #expect(try Rejected(db: store.db, ink: store.ink).shown().map(\.waits) == [true])
    }

    /// The new Hub gets it from nobody here: the link stays refused and says nothing of going again, one to a Capture of
    /// which nothing is known the same. Those to a Capture that is still here, or that the feed had from another device, go to the new Hub.
    @Test func afterAMoveToAnotherHubALinkToADroppedCaptureStillDoesNotSayThatItGoes() throws {
        let dropped = try capture([F.abc]), here = try capture([F.nist448]), elsewhere = newID(), unknown = newID()
        try refuse(dropped, .schema)
        try pull([Change(entity: .capture, id: elsewhere, rev: 1, deleted: false, data: [:])])
        let links = try [dropped, unknown, here, elsewhere].map { try relation("item:\(Self.note)", "capture:\($0)") }
        for link in links { try refuse(mutation: link.mutationID, .linkTargetMissing) }
        #expect(try store.captures.discardRejected(asked(dropped)) == .dropped)

        try store.sync.changeHub()
        try store.sync.knowHub(hubID: F.otherHubID, epoch: F.epoch2)

        let rejected = Rejected(db: store.db, ink: store.ink)
        #expect(try Set(rejected.shown().map(\.entityID)) == [links[0].id, links[1].id])
        #expect(try rejected.shown().map(\.waits) == [false, false])
        #expect(try Set(store.batch()).isSuperset(of: links.dropFirst(2).map(\.mutationID)))

        try pull([Change(entity: .capture, id: dropped, rev: 1, deleted: false, data: [:]), item(Self.note)])
        #expect(try rejected.shown().map(\.entityID) == [links[1].id], "the new Hub has the first after all")
    }

    // MARK: what handwriting needs

    /// How the handwriting on the PDF stands as the user is asked about its Capture, and what comes after the yes. `stays`:
    /// whether the original is here once a whole feed is read and a pass has cleaned up.
    struct Later: Sendable, CustomTestStringConvertible {
        enum Ink: String { case waits, held, kept, askedInVain, purged }
        enum Event: String { case none, taken, forgotten, erased, purged, askedInVain, dropped, savedAgain, captured, restored, moved }
        let ink: Ink, event: Event, stays: Bool
        init(_ ink: Ink, _ event: Event, _ stays: Bool) { (self.ink, self.event, self.stays) = (ink, event, stays) }
        var testDescription: String { "\(ink.rawValue), then \(event.rawValue)" }
        static let all: [Later] = [Ink.waits, .held].flatMap { ink in
            [
                Later(ink, .none, true), Later(ink, .taken, true), Later(ink, .forgotten, false), Later(ink, .erased, true),
                Later(ink, .purged, false), Later(ink, .askedInVain, true), Later(ink, .captured, true), Later(ink, .restored, true),
                Later(ink, .moved, true),
            ]
        } + [
            Later(.kept, .none, true), Later(.kept, .forgotten, false), Later(.kept, .purged, false), Later(.kept, .askedInVain, true),
            Later(.kept, .captured, true), Later(.kept, .restored, true), Later(.kept, .moved, false),
            Later(.askedInVain, .none, true), Later(.askedInVain, .dropped, false), Later(.askedInVain, .savedAgain, true),
            Later(.askedInVain, .captured, true), Later(.askedInVain, .restored, true), Later(.askedInVain, .moved, true),
            Later(.purged, .none, false), Later(.purged, .dropped, false), Later(.purged, .restored, false), Later(.purged, .moved, false),
        ]
    }

    static let inkHolds = """
        Hub가 받지 않은 기록입니다. 이 기록만 지워집니다.
        이 iPad의 필기가 쓰는 원본은 그 필기에 필요한 동안만 남습니다. 그 뒤에는 원본도 지워지고, 다른 곳에 사본이 없으면 되찾을 수 없습니다.
        """

    /// No original goes that the question did not name, whatever follows. writesOn: the user writes on the page while the pass
    /// runs that sees it, so none goes that is here still.
    @Test(arguments: Later.all, [false, true])
    func whatIsSaidOfAPDFWithHandwritingIsTrueWhateverFollows(_ later: Later, writesOn: Bool) throws {
        struct PassRuns: StoreGate { func betweenPasses<T>(_ body: () throws -> T) throws -> T { try body() } }
        let id = try capture([F.abc])
        try refuse(id, .schema)
        let ink = Handwriting(db: store.db, files: store.files, copies: store.copies, deviceID: { F.deviceID })
        let page = InkPage(target: F.abcSHA, number: 1)
        let inkInAPass = Handwriting(db: store.db, files: store.files, copies: store.copies, gate: PassRuns(), deviceID: { F.deviceID })
        var canvas = try (later.ink == .waits ? inkInAPass : ink).save(strokes(1), drawing: Data("d".utf8), on: page, from: nil)
        func save() throws -> OutboxRow { try #require(try store.db.inkRows().last) }
        func upload() throws { for blob in try store.sync.uploads() { try store.storeBlob(blob.sha256) } }
        func take() throws {
            try upload()
            try store.answer(save().mutationID, .applied)
            let layer = try #require(try save().savedLayer).layer
            try pull([Change(entity: .annotationLayer, id: layer.id, rev: 1, deleted: false, data: [
                "id": .string(layer.id), "rev": .integer(1), "target_blob_sha256": .string(F.abcSHA), "page_number": .integer(1),
                "author_device_id": .string(F.deviceID), "drawing_blob": .string(layer.drawingBlob),
                "strokes_blob": .string(layer.strokesBlob), "has_ink": .bool(true),
            ])])
        }
        func askInVain() throws {
            try upload()
            for _ in 0..<SyncStore.commitRetries {
                try store.retry(save().mutationID, missing: [F.abcSHA])
                try upload()
            }
        }
        func refusePurged() throws { try upload(); try refuse(mutation: save().mutationID, .deleted) }
        switch later.ink {
        case .waits, .held: break
        case .kept: try take()
        case .askedInVain: try askInVain()
        case .purged: try refusePurged()
        }

        let asked = try asked(id)
        #expect(asked.warning == (later.ink == .purged ? Self.originalsGo : Self.inkHolds))
        #expect(try store.captures.discardRejected(asked) == .dropped)
        #expect(store.files.has(F.abcSHA) == (later.ink != .purged))

        try store.sync.queueWrittenInk()
        switch later.event {
        case .none: break
        case .taken: try take()
        case .forgotten:
            if later.ink != .kept { try take() }
            try store.clock.advance(days: 61)
            try store.sync.forgetSent()
        case .erased:
            canvas = try ink.save(strokes(), drawing: Data("f".utf8), on: page, from: canvas)
        case .purged:
            if later.ink == .kept {
                try pull([Change(entity: .annotationLayer, id: save().entityID, rev: 2, deleted: true)])
            } else {
                try refusePurged()
            }
        case .askedInVain:
            if later.ink == .kept { try store.sync.epochChanged(F.epoch2) }
            try askInVain()
        case .dropped: #expect(try ink.discard(#require(ink.refused().first)) == .dropped)
        case .savedAgain: #expect(try ink.saveAgain(#require(ink.refused().first).seq) != .gone)
        case .captured: _ = try capture([F.abc])
        case .restored: try store.sync.epochChanged(F.epoch2)
        case .moved:
            try store.sync.changeHub()
            try store.sync.knowHub(hubID: F.otherHubID, epoch: F.epoch2)
        }
        let isHere = store.files.has(F.abcSHA)
        if writesOn { _ = try inkInAPass.save(strokes(7), drawing: Data("h".utf8), on: page, from: nil) }
        try pull([])
        try LocalCleanup(db: store.db, files: store.files, gate: Ungated(), now: { [clock = store.clock] in clock.now }, retentionDays: { 7 })
            .sweepUnnamed()

        #expect(store.files.has(F.abcSHA) == (writesOn ? isHere : later.stays))
    }

    /// One original goes at once, and handwriting holds the other: the question names both.
    @Test func anOriginalThatHandwritingHoldsIsNamedBesideOneThatGoesAtOnce() throws {
        let id = try capture([F.abc, F.nist448], url: nil)
        try refuse(id, .schema)
        let before = try asked(id)
        #expect(before.originals == [F.abcSHA, F.nist448SHA])
        let ink = Handwriting(db: store.db, files: store.files, copies: store.copies, deviceID: { F.deviceID })
        _ = try ink.save(strokes(1), drawing: Data("d".utf8), on: InkPage(target: F.abcSHA, number: 1), from: nil)

        #expect(try store.captures.discardRejected(before) == .changed)

        let asked = try asked(id)
        #expect(asked.originals == [F.nist448SHA])
        #expect(asked.warning == Self.originalsGo + "\n" + Self.inkHolds.split(separator: "\n")[1])
        #expect(try store.captures.discardRejected(asked) == .dropped)
        #expect(store.files.has(F.abcSHA) && !store.files.has(F.nist448SHA))
    }

    /// The other Capture that held the file was dropped, and handwriting alone holds it now: the words were others.
    @Test func aYesToWordsThatPromisedTheFileDropsNothingOnceHandwritingAloneHoldsIt() throws {
        let id = try capture([F.abc]), other = try capture([F.abc])
        try refuse(id, .schema)
        try refuse(other, .schema)
        let ink = Handwriting(db: store.db, files: store.files, copies: store.copies, deviceID: { F.deviceID })
        _ = try ink.save(strokes(1), drawing: Data("d".utf8), on: InkPage(target: F.abcSHA, number: 1), from: nil)
        let before = try asked(id)
        #expect(before.warning == Self.filesStay)
        #expect(try store.captures.discardRejected(asked(other)) == .dropped)

        #expect(try store.captures.discardRejected(before) == .changed)

        #expect(try asked(id).warning == Self.inkHolds)
    }

    /// The other Capture of the file was taken, and the user purged the file since: it holds the file no more.
    @Test(arguments: [false, true]) func aFileThatOnlyAPurgedRecordHasIsNotSaidToStay(hasHandwriting: Bool) throws {
        let taken = try capture([F.abc])
        try store.answer(store.commitOf(taken), .applied)
        let id = try capture([F.abc], about: Self.lecture)
        try refuse(id, .linkTargetMissing)
        let ink = Handwriting(db: store.db, files: store.files, copies: store.copies, deviceID: { F.deviceID })
        if hasHandwriting { _ = try ink.save(strokes(1), drawing: Data("d".utf8), on: InkPage(target: F.abcSHA, number: 1), from: nil) }
        let before = try asked(id)
        #expect(before.warning.contains("다른 기록이 쓰고 있어 남습니다"))
        try pull([Change(entity: .capture, id: taken, rev: 1, deleted: false, data: [:])])

        let asked = try asked(id)

        #expect(asked.originals == (hasHandwriting ? [] : [F.abcSHA]) && asked.inked == (hasHandwriting ? [F.abcSHA] : []))
        #expect(!asked.warning.contains("다른 기록이 쓰고 있어 남습니다"))
        #expect(try store.captures.discardRejected(before) == .changed)
        #expect(try store.captures.discardRejected(asked) == .dropped)
        let cleanup = LocalCleanup(db: store.db, files: store.files, gate: Ungated(), now: { [clock = store.clock] in clock.now }, retentionDays: { 7 })
        try cleanup.auto()
        try cleanup.sweepUnnamed()
        #expect(store.files.has(F.abcSHA) == hasHandwriting)
    }

    /// What goes for good is said first, and what stays for the handwriting is said as well.
    @Test func theQuestionNamesTheMemoAndTheOriginalUnderHandwriting() throws {
        let id = try capture([F.abc], url: "https://example.com/a")
        try refuse(id, .schema)
        let ink = Handwriting(db: store.db, files: store.files, copies: store.copies, deviceID: { F.deviceID })
        _ = try ink.save(strokes(1), drawing: Data("d".utf8), on: InkPage(target: F.abcSHA, number: 1), from: nil)

        #expect(try asked(id).warning == "Hub가 받지 않은 기록입니다. 적어 둔 링크나 메모가 지워집니다.\n" + Self.inkHolds.split(separator: "\n")[1])
    }

    /// One file stays for another record and one for handwriting: that the files stay is not said of both.
    @Test func aFileOfAnotherRecordBesideOneUnderHandwritingPromisesNothing() throws {
        let id = try capture([F.abc, F.nist448])
        try refuse(id, .schema)
        _ = try capture([F.nist448])
        let ink = Handwriting(db: store.db, files: store.files, copies: store.copies, deviceID: { F.deviceID })
        _ = try ink.save(strokes(1), drawing: Data("d".utf8), on: InkPage(target: F.abcSHA, number: 1), from: nil)

        #expect(try asked(id).warning == Self.inkHolds)
    }

    private func strokes(_ count: Int...) -> Strokes {
        Strokes(pageBox: PageBox(w: 600, h: 800, rotation: 0), strokes: count.map { n in
            Stroke(ink: .pen, color: "#000000ff", width: 2, points: [StrokePoint(x: Double(n) / 100, y: 0.1)])
        })
    }

    /// Handwriting is thousands of rows (#17). A body that does not read stands for every row but the links.
    @Test func theListReadsNoRowButThoseOfTheCaptureAndItsLinks() throws {
        let id = try capture([F.abc])
        try refuse(id, .schema)
        _ = try relation("item:\(Self.note)", "capture:\(id)")
        _ = try store.create("자료구조")
        try store.db.connection.run("UPDATE mutation_outbox SET body = x'00' WHERE entity = 'item'")

        let asked = try asked(id)

        #expect(asked.warning.contains("연결 1개"))
        #expect(try store.captures.discardRejected(asked) == .dropped)
    }

    // MARK: "확인 필요"

    /// What a row says of going again is what the feed then does, for each kind of refused row.
    @Test func whatSaysThatItGoesAgainIsWhatGoesOnceItsTargetsAreBack() throws {
        let commit = try capture([F.abc], about: Self.lecture)
        try refuse(commit, .linkTargetMissing)
        let elsewhere = try capture([F.nist448], about: Self.lecture)
        try refuse(elsewhere, .schema)
        let link = try relation("item:\(Self.note)", "item:\(Self.lecture)")
        try refuse(mutation: link.mutationID, .linkTargetMissing)
        let other = try relation("item:\(Self.lecture)", "item:\(Self.note)")
        try refuse(mutation: other.mutationID, .deleted)
        let dropped = try relation("item:\(Self.note)", "capture:\(commit)")
        try refuse(mutation: dropped.mutationID, .linkTargetMissing)
        try store.db.enqueue(.delete(Delete(mutationID: newID(), entity: .relation, id: dropped.id)), state: .pending)
        let recall = newID()
        let answered = #"""
            {"mutation_id":"\#(recall)","op":"create","entity":"recall","id":"\#(newID())",
             "data":{"item_id":"\#(Self.note)","rating":"good","at":"2026-03-02T01:00:00.000Z"}}
            """#
        try store.db.enqueue(try WireJSON.decode(Mutation.self, from: Data(answered.utf8)), state: .pending)
        try refuse(mutation: recall, .linkTargetMissing)
        let rejected = Rejected(db: store.db, ink: store.ink)
        let before = try rejected.shown()
        #expect(before.count == 5, "the Relation deleted since is gone with the answer that came after")

        try pull([item(Self.lecture), item(Self.note), Change(entity: .capture, id: commit, rev: 1, deleted: false, data: [:])])

        let left = Set(try rejected.shown().map(\.entityID))
        #expect(Set(before.filter(\.waits).map(\.entityID)) == [commit, link.id])
        #expect(Set(before.map(\.entityID)).subtracting(left) == [commit, link.id])
        #expect(before.filter(\.waits).allSatisfy { $0.why == Self.waiting })
        let recalled = "그 카드가 Hub에서 지워졌습니다."
        #expect(before.filter { !$0.waits }.allSatisfy { $0.why == ($0.entity == "recall" ? recalled : $0.refusal.text) })
    }

    @Test func aLinkSentAgainWhileItWasAskedIsNotDropped() throws {
        let link = try relation("item:\(Self.note)", "item:\(Self.lecture)")
        try refuse(mutation: link.mutationID, .linkTargetMissing)
        let rejected = Rejected(db: store.db, ink: store.ink)
        let asked = try #require(try rejected.shown().first)
        try pull([item(Self.lecture), item(Self.note)])

        #expect(try rejected.discard(asked) == .changed)
        #expect(try store.batch().count == 1)
    }

    /// It went again in its old place and was refused for another reason, or for the same.
    @Test(arguments: [RejectReason.deleted, .linkTargetMissing]) func aLinkRefusedAgainWhileItWasAskedIsAskedAboutAnew(_ reason: RejectReason) throws {
        let link = try relation("item:\(Self.note)", "item:\(Self.lecture)")
        try refuse(mutation: link.mutationID, .linkTargetMissing)
        let rejected = Rejected(db: store.db, ink: store.ink)
        let before = try #require(try rejected.shown().first)
        try pull([item(Self.lecture), item(Self.note)])
        try refuse(mutation: #require(store.batch().first), reason)

        #expect(try rejected.discard(before) == .changed)

        let now = try #require(try rejected.shown().first)
        #expect(now.seq == before.seq)
        #expect(try rejected.discard(now) == .dropped)
    }

    @Test func aLinkThatAnotherHubRefusedWhileItWasAskedIsAskedAboutAnew() throws {
        let link = try relation("item:\(Self.note)", "item:\(Self.lecture)")
        try refuse(mutation: link.mutationID, .linkTargetMissing)
        let rejected = Rejected(db: store.db, ink: store.ink)
        let before = try #require(try rejected.shown().first)
        try store.sync.changeHub()
        try store.sync.knowHub(hubID: F.otherHubID, epoch: F.epoch2)
        try store.clock.advance(milliseconds: 1000)
        try refuse(mutation: link.mutationID, .linkTargetMissing)

        #expect(try rejected.discard(before) == .changed)
        #expect(try rejected.shown().count == 1)
    }

    // MARK: helpers

    /// A sealed Capture of contents, its files uploaded.
    private func capture(_ contents: [String], url: String? = nil, about item: String? = nil) throws -> String {
        let id = try store.captures.capture(
            origin: Origin(type: .import), files: contents.map { CaptureImportTests.file($0) }, url: url,
            place: { CaptureOutbox.Placement(links: item.map { [CaptureLink(type: .about, to: "item:\($0)")] } ?? []) }
        )
        for row in try store.db.attachments(captureID: id) where try store.db.blob(sha256: row.sha256)?.state == TransferState.waiting.column {
            try store.storeBlob(row.sha256)
        }
        return id
    }

    private func relation(_ from: String, _ to: String) throws -> CreateRelation {
        let create = CreateRelation(
            mutationID: newID(), id: "\(from)|evidence|\(to)", data: RelationData(from: from, type: .evidence, to: to)
        )
        try store.db.enqueue(.createRelation(create), state: .pending)
        return create
    }

    private func refuse(_ captureID: String, _ reason: RejectReason) throws {
        try refuse(mutation: try store.commitOf(captureID), reason)
    }

    private func refuse(mutation id: String, _ reason: RejectReason) throws {
        #expect(try store.batch().contains(id))
        try store.sync.onResults([MutationResult(mutationID: id, result: .rejected, reason: reason)])
        #expect(try store.state(of: id) == .rejected)
    }

    /// What "버리기" asks about the Capture id now.
    private func asked(_ id: String) throws -> CaptureOutbox.Refused {
        try #require(try store.captures.recent().first { $0.id == id }?.refused)
    }

    private func item(_ id: String) -> Change {
        Change(entity: .item, id: id, rev: 1, deleted: false, data: [:])
    }

    private func pull(_ changes: [Change]) throws {
        try store.sync.beginPull()
        try store.sync.applyPage(ChangesPage(hubID: F.hubID, epoch: F.epoch, changes: changes, nextSince: 1, hasMore: false))
    }
}
