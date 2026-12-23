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
    static let waiting = "이어 줄 대상이 아직 Hub에 없습니다. 돌아오면 저절로 다시 보냅니다."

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

    @Test func oneWhoseTargetIsNotBackSaysThatItGoesAgainByItself() throws {
        let id = try capture([F.abc], about: Self.lecture)
        try refuse(id, .linkTargetMissing)

        #expect(try asked(id).warning == "\(Self.originalsGo)\n\(Self.waiting)")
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

    @Test(arguments: [false, true]) func withNoOriginalHereItSaysThatTheLinkOrMemoGoes(hadAFile: Bool) throws {
        let id = try hadAFile ? capture([F.abc]) : capture([], url: "https://example.invalid/a")
        try refuse(id, .schema)
        if hadAFile { try store.deleteBlobFile(F.abcSHA) }

        let asked = try asked(id)

        #expect(asked.originals.isEmpty)
        #expect(asked.warning == Self.wordsGo)
    }

    @Test func aFileAnotherCaptureHoldsIsNotSaidToGo() throws {
        let id = try capture([F.abc])
        _ = try capture([F.abc])
        try refuse(id, .schema)

        let asked = try asked(id)

        #expect(asked.warning == Self.wordsGo)
        #expect(try store.captures.discardRejected(asked) == .dropped)
        #expect(store.files.has(F.abcSHA))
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
        let rejected = Rejected(db: store.db)
        let before = try rejected.shown()
        #expect(before.count == 6)

        try pull([item(Self.lecture), item(Self.note), Change(entity: .capture, id: commit, rev: 1, deleted: false, data: [:])])

        let left = Set(try rejected.shown().map(\.entityID))
        #expect(Set(before.filter(\.waits).map(\.entityID)) == [commit, link.id])
        #expect(Set(before.map(\.entityID)).subtracting(left) == [commit, link.id])
        #expect(before.filter(\.waits).allSatisfy { $0.why == Self.waiting })
        #expect(before.filter { !$0.waits }.allSatisfy { $0.why == $0.refusal.text })
    }

    @Test func aLinkSentAgainWhileItWasAskedIsNotDropped() throws {
        let link = try relation("item:\(Self.note)", "item:\(Self.lecture)")
        try refuse(mutation: link.mutationID, .linkTargetMissing)
        let rejected = Rejected(db: store.db)
        let asked = try #require(try rejected.shown().first)
        try pull([item(Self.lecture), item(Self.note)])

        #expect(try rejected.discard(asked.seq) == .changed)
        #expect(try store.batch().count == 1)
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
