import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// What the Hub refused for a target it did not hold goes again once the feed has every one (#253), case for case with
/// Android's SentAgainTest. After a restore link_target_missing says "not yet": the target comes back with the device that
/// made it, or with this one's originals.
final class SentAgainTests {
    typealias F = StoreFixture

    static let lecture = "6d1f0a52-7c3e-4b8f-9a21-5e4d3c2b1a01"
    static let course = "6d1f0a52-7c3e-4b8f-9a21-5e4d3c2b1a02"
    static let photo = "6d1f0a52-7c3e-4b8f-9a21-5e4d3c2b1a03"
    static let note = "6d1f0a52-7c3e-4b8f-9a21-5e4d3c2b1a04"

    let store: StoreFixture

    init() throws {
        store = try StoreFixture()
        try store.sync.knowHub(hubID: F.hubID, epoch: F.epoch)
    }

    // MARK: what goes again, and when

    @Test func aRelationRefusedForItsCaptureGoesAgainUnderANewIdOnceTheFeedHasIt() throws {
        let refused = try relation("item:\(Self.note)", "capture:\(Self.photo)")
        let id = refused.id
        try refuse(refused.mutationID)
        try pull([item(Self.note)])
        #expect(try store.batch() == [])
        #expect(try store.sync.backlog().rejectedMutations == 1)

        try pull([row(.capture, Self.photo)])

        let again = try only(.relation, id)
        #expect(try store.batch() == [again.mutationID])
        #expect(again.mutationID != refused.mutationID)
        let mutation = try WireJSON.decode(Mutation.self, from: Data(again.body.utf8))
        #expect(mutation == .createRelation(CreateRelation(mutationID: again.mutationID, id: id, data: refused.data)))
        #expect(again.state == TransferState.pending.column && again.result == nil && again.retries == 0)
        #expect(again.answeredAtMs == nil)
        #expect(try store.sync.backlog().rejectedMutations == 0)
    }

    @Test func aCommitRefusedForItsLectureGoesAgainWholeOnceTheFeedHasIt() throws {
        let id = try recording(about: [Self.lecture])
        let sent = try commit(id)
        try store.retry(sent.mutationID, missing: [F.abcSHA])
        try store.storeBlob(F.abcSHA)
        try refuse(sent.mutationID)
        #expect(try store.captures.recent().map(\.transfer) == [.needsAttention])

        try pull([item(Self.lecture)])

        let again = try commit(id)
        #expect(again.mutationID != sent.mutationID && again.capture == sent.capture)
        #expect(try store.batch() == [again.mutationID])
        #expect(try store.captures.recent().map(\.transfer) == [.uploading])
        #expect(try only(.capture, id).answeredAtMs == nil && only(.capture, id).retries == 0)
    }

    @Test func theTargetsAreLookedForOnlyOnceTheWholeFeedIsRead() throws {
        let refused = try relation("item:\(Self.note)", "capture:\(Self.photo)")
        try refuse(refused.mutationID)

        try store.sync.beginPull()
        try store.sync.applyPage(page([item(Self.note), row(.capture, Self.photo)], hasMore: true))
        #expect(try store.batch() == [])

        try store.sync.applyPage(page([]))
        #expect(try store.batch().count == 1)
    }

    @Test func aRelationWaitsForBothItsEnds() throws {
        let refused = try relation("item:\(Self.note)", "capture:\(Self.photo)")
        try refuse(refused.mutationID)

        try pull([row(.capture, Self.photo)])
        #expect(try store.state(of: refused.mutationID) == .rejected)

        try pull([item(Self.note)])
        #expect(try store.batch().count == 1)
    }

    @Test func aCommitWaitsForEveryItemItIsAbout() throws {
        let id = try recording(about: [Self.course, Self.lecture])
        let sent = try commit(id)
        try refuse(sent.mutationID)

        try pull([item(Self.course)])
        #expect(try store.state(of: sent.mutationID) == .rejected)

        try pull([item(Self.lecture)])
        #expect(try store.batch() == [commit(id).mutationID])
    }

    @Test func everyRowWhoseTargetsCameGoesWithTheSamePull() throws {
        let first = try relation("item:\(Self.note)", "capture:\(Self.photo)")
        let second = try relation("item:\(Self.note)", "item:\(Self.course)")
        try refuse(first.mutationID)
        try refuse(second.mutationID)

        try pull([item(Self.note), item(Self.course), row(.capture, Self.photo)])

        #expect(try store.batch() == [only(.relation, first.id).mutationID, only(.relation, second.id).mutationID])
    }

    /// The Hub takes a link to an Item in the trash and none to what a purge took, whose tombstone leaves no cached row.
    @Test func aTargetInTheTrashIsThereAndAPurgedOneIsNot() throws {
        let toTrashed = try relation("item:\(Self.note)", "item:\(Self.course)")
        let toPurged = try relation("item:\(Self.course)", "capture:\(Self.photo)")
        try refuse(toTrashed.mutationID)
        try refuse(toPurged.mutationID)

        try pull([
            item(Self.course), item(Self.note, ["deleted_at": .string("2026-03-02T01:00:00.000Z")]),
            Change(entity: .capture, id: Self.photo, rev: 3, deleted: true),
        ])

        #expect(try store.batch() == [only(.relation, toTrashed.id).mutationID])
        #expect(try store.state(of: toPurged.mutationID) == .rejected)
    }

    /// As when an earlier build left it refused although its target came back: the next pull is enough (decision 6).
    @Test func whatAnEarlierBuildLeftRefusedGoesAgainThoughItsTargetCameBefore() throws {
        try pull([item(Self.note), row(.capture, Self.photo)])
        let refused = try relation("item:\(Self.note)", "capture:\(Self.photo)")
        try refuse(refused.mutationID)

        try pull([])

        #expect(try store.batch() == [only(.relation, refused.id).mutationID])
    }

    @Test func aRefusalHeardAsADuplicateCountsAsTheRefusalItWas() throws {
        let refused = try relation("item:\(Self.note)", "capture:\(Self.photo)")
        let first = FirstResult(mutationID: refused.mutationID, result: .rejected, reason: .linkTargetMissing)
        try store.sync.onResults([MutationResult(mutationID: refused.mutationID, result: .duplicate, original: first)])
        #expect(try store.state(of: refused.mutationID) == .rejected)

        try pull([item(Self.note), row(.capture, Self.photo)])

        #expect(try store.batch() == [only(.relation, refused.id).mutationID])
    }

    // MARK: what does not

    @Test func whatIsRefusedForAnotherReasonOrIsOfAnotherKindStaysRefused() throws {
        let schema = try relation("item:\(Self.note)", "capture:\(Self.photo)")
        try refuse(schema.mutationID, .schema)
        let recording = try recording(about: [Self.lecture])
        try refuse(try commit(recording).mutationID, .idReuse)
        let recall = newID()
        let made = #"""
            {"mutation_id":"\#(recall)","op":"create","entity":"recall","id":"\#(newID())",
             "data":{"item_id":"\#(Self.note)","rating":"good","at":"2026-03-02T01:00:00.000Z"}}
            """#
        try store.db.enqueue(try WireJSON.decode(Mutation.self, from: Data(made.utf8)), state: .pending)
        try refuse(recall)

        try pull([item(Self.note), row(.capture, Self.photo), item(Self.lecture)])

        #expect(try store.batch() == [])
        #expect(try store.sync.backlog().rejectedMutations == 3)
    }

    @Test func aTargetThatNeverComesIsNotAskedForOverAndOver() throws {
        let refused = try relation("item:\(Self.note)", "capture:\(Self.photo)")
        try refuse(refused.mutationID)

        for _ in 0..<5 {
            try pull([item(Self.note)])
            #expect(try store.batch() == [])
        }

        #expect(try store.state(of: refused.mutationID) == .rejected)
    }

    @Test func oneRefusedAgainForATargetPurgedMeanwhileStaysRefused() throws {
        let refused = try relation("item:\(Self.note)", "capture:\(Self.photo)")
        try refuse(refused.mutationID)
        try pull([item(Self.note), row(.capture, Self.photo)])
        let again = try only(.relation, refused.id).mutationID

        try refuse(again)
        for _ in 0..<3 {
            try pull([Change(entity: .capture, id: Self.photo, rev: 3, deleted: true)])
        }

        #expect(try store.batch() == [])
        #expect(try store.state(of: again) == .rejected)
    }

    @Test func aRelationTheUserDeletedSinceIsNotMadeAgain() throws {
        let refused = try relation("item:\(Self.note)", "capture:\(Self.photo)")
        try refuse(refused.mutationID)
        try store.db.enqueue(.delete(Delete(mutationID: newID(), entity: .relation, id: refused.id)), state: .pending)

        try pull([item(Self.note), row(.capture, Self.photo)])

        #expect(try store.state(of: refused.mutationID) == .rejected)
        #expect(try store.batch().count == 1)
    }

    /// The last Mutation of its row tells what the user wants of it: an edit or a restore after the commit loses nothing.
    @Test func aCaptureTheUserDeletedSinceGoesAgainOnlyOnceTheyRestoredIt() throws {
        let id = try recording(about: [Self.lecture])
        try refuse(try commit(id).mutationID)
        let sent = try only(.capture, id)
        try store.db.enqueue(.delete(Delete(mutationID: newID(), entity: .capture, id: id)), state: .pending)
        try pull([item(Self.lecture)])
        #expect(try store.state(of: sent.mutationID) == .rejected)

        let restore = newID()
        try store.db.enqueue(.restore(Restore(mutationID: restore, entity: .capture, id: id)), state: .pending)
        try pull([])

        let again = try #require(try store.db.outbox(seq: sent.seq))
        #expect(again.state == TransferState.pending.column && again.mutationID != sent.mutationID)
        #expect(try store.batch().first == again.mutationID && store.batch().last == restore)
    }

    // MARK: a refused create the user deleted since

    /// The delete is forgotten after its retention and the refused create never was: once its ends were back the Relation
    /// the user deleted came again.
    @Test(arguments: [false, true])
    func aRelationTheUserDeletedStaysDeletedOnceItsDeleteIsForgotten(theDeleteIsAnsweredFirst: Bool) throws {
        let made = try relation("item:\(Self.note)", "capture:\(Self.photo)")
        let deleted = try delete(.relation, made.id)
        let refusals = [(made.mutationID, MutationOutcome.rejected), (deleted, .applied)]
        for (mutation, outcome) in theDeleteIsAnsweredFirst ? refusals.reversed() : refusals {
            try answer(mutation, outcome)
        }
        try pull([])
        try store.clock.advance(days: SyncStore.sentRetentionDays + 1)
        #expect(try store.sync.forgetSent() == 1)

        try pull([item(Self.note), row(.capture, Self.photo)])

        #expect(try store.batch().isEmpty)
        #expect(try store.db.outboxRows(in: TransferState.allCases).isEmpty)
    }

    @Test func aRefusedCreateOfAnyEntityGoesOnceItsRowsLastMutationIsADelete() throws {
        for (create, entity, id) in try someCreates() {
            try store.db.enqueue(create, state: .pending)
            try answer(create.mutationID, .rejected, .schema)
            #expect(try store.state(of: create.mutationID) == .rejected)
            let deleted = try delete(entity, id)

            try store.sync.onResults([])

            #expect(try store.state(of: create.mutationID) == nil, "\(entity), whose delete is not answered yet")
            try answer(deleted, .rejected, .linkTargetMissing)

            #expect(try store.state(of: deleted) == .rejected, "\(entity)")
        }
    }

    @Test func aRefusedCreateStaysWithoutALaterDeleteOfItsId() throws {
        let lone = try relation("item:\(Self.note)", "capture:\(Self.photo)")
        let earlier = try delete(.relation, "item:\(Self.course)|evidence|capture:\(Self.photo)")
        let again = try relation("item:\(Self.course)", "capture:\(Self.photo)")
        let other = try delete(.relation, "item:\(Self.lecture)|evidence|capture:\(Self.photo)")
        for mutation in [lone.mutationID, again.mutationID] { try answer(mutation, .rejected, .linkTargetMissing) }
        for mutation in [earlier, other] { try answer(mutation, .applied) }

        #expect(try store.state(of: lone.mutationID) == .rejected)
        #expect(try store.state(of: again.mutationID) == .rejected, "made after the delete")
    }

    /// Create, delete, restore: the refused create holds the only copy of what the user wrote.
    @Test func aRefusedCreateRestoredSinceItsDeleteStays() throws {
        let (create, entity, id) = try #require(try someCreates().first)
        try store.db.enqueue(create, state: .pending)
        let deleted = try delete(entity, id), restored = newID()
        try store.db.enqueue(.restore(Restore(mutationID: restored, entity: entity, id: id)), state: .pending)
        try answer(create.mutationID, .rejected, .schema)
        try answer(deleted, .rejected, .linkTargetMissing)
        try answer(restored, .rejected, .linkTargetMissing)
        try store.sync.forgetSent()

        #expect(try store.state(of: create.mutationID) == .rejected)
    }

    /// Where no answer is written, a delete still to be sent may yet be followed by a restore; an answered one tells.
    @Test(arguments: ["the last page", "another Hub", "the retention"], [false, true])
    func aRefusedCreateWaitsThereForTheAnswerOfItsDelete(place: String, answered: Bool) throws {
        let made = try relation("item:\(Self.note)", "capture:\(Self.photo)")
        try answer(made.mutationID, .rejected)
        let deleted = try delete(.relation, made.id)
        if answered { try store.db.decided(seq: try #require(try store.db.outbox(mutationID: deleted)).seq, to: .rejected, result: "{}", nowMs: 1) }

        switch place {
        case "the last page": try pull([])
        case "another Hub": try store.sync.changeHub()
        default: try store.sync.forgetSent()
        }

        #expect(try (store.state(of: made.mutationID) == nil) == answered)
    }

    @Test func aCreateSetAsideAfterItsDeleteGoes() throws {
        let made = try relation("item:\(Self.note)", "capture:\(Self.photo)")
        _ = try delete(.relation, made.id)
        try store.sync.refuse(mutationID: made.mutationID)
        #expect(try store.state(of: made.mutationID) == nil)
    }

    @Test func aCreateTheHubTookStaysAsSentThoughItWasDeletedSince() throws {
        let made = try relation("item:\(Self.note)", "capture:\(Self.photo)")
        try answer(made.mutationID, .applied)
        try answer(try delete(.relation, made.id), .applied)

        #expect(try store.state(of: made.mutationID) == .acked)
    }

    /// An earlier build left both, the delete already settled.
    @Test func aRefusedCreateAnEarlierBuildLeftGoesBeforeItsDeleteIsForgotten() throws {
        let made = try relation("item:\(Self.note)", "capture:\(Self.photo)")
        let deleted = try delete(.relation, made.id)
        let rows = try store.db.outboxRows(in: [.pending])
        try store.db.decided(seq: rows[0].seq, to: .rejected, result: #"{"reason":"link_target_missing"}"#, nowMs: 1)
        try store.db.decided(seq: rows[1].seq, to: .settled, result: "{}", nowMs: 1)

        try store.sync.forgetSent()

        #expect(try store.state(of: made.mutationID) == nil)
        #expect(try store.state(of: deleted) == nil)
    }

    // MARK: how it goes

    @Test func itGoesInItsOldPlaceAheadOfWhatWasMadeSince() throws {
        let refused = try relation("item:\(Self.note)", "capture:\(Self.photo)")
        try refuse(refused.mutationID)
        let since = try store.create("만든 과목")

        try pull([item(Self.note), row(.capture, Self.photo)])

        #expect(try store.batch() == [only(.relation, refused.id).mutationID, since])
    }

    /// The Relation of a Capture that goes again in the same pull waits for the pull after its commit: each step has a
    /// target that came, so it ends.
    @Test func aRelationOfACaptureThatGoesAgainTooFollowsItOnePullLater() throws {
        let recording = try recording(about: [Self.lecture])
        let evidence = try relation("item:\(Self.note)", "capture:\(recording)")
        try refuse(try commit(recording).mutationID)
        try refuse(evidence.mutationID)

        try pull([item(Self.lecture), item(Self.note)])
        #expect(try store.batch() == [commit(recording).mutationID])

        try store.answer(try commit(recording).mutationID, .applied)
        try pull([row(.capture, recording)])
        #expect(try store.batch() == [only(.relation, evidence.id).mutationID])

        try store.answer(try only(.relation, evidence.id).mutationID, .applied)
        try pull([])
        #expect(try store.batch() == [])
        #expect(try store.sync.backlog().rejectedMutations == 0)
    }

    /// The last page, what it settles and what goes again are one transaction.
    @Test func aProcessThatDiesAsItGoesAgainLeavesItRefusedAndThePageUnread() throws {
        let refused = try relation("item:\(Self.note)", "capture:\(Self.photo)")
        try refuse(refused.mutationID)
        try store.db.connection.execute(
            script: "CREATE TRIGGER cut BEFORE UPDATE OF mutation_id ON mutation_outbox BEGIN SELECT RAISE(ABORT, 'cut'); END"
        )

        #expect(throws: (any Error).self) { try self.pull([self.item(Self.note), self.row(.capture, Self.photo)]) }

        #expect(try store.sync.standing()?.cursor == 0)
        #expect(try store.db.cached(entity: "capture", id: Self.photo) == nil)
        #expect(try store.state(of: refused.mutationID) == .rejected)

        try store.db.connection.execute(script: "DROP TRIGGER cut")
        try store.reopen()
        try pull([item(Self.note), row(.capture, Self.photo)])
        #expect(try store.batch() == [only(.relation, refused.id).mutationID])
    }

    /// The first answer was from before the restore, 55 days ago. The Hub applied the new Mutation now, so it is kept from
    /// now, though the answer was lost and comes as a duplicate.
    @Test func theRetentionOfARelationSentAgainStartsAtItsNewAnswer() throws {
        let sent = try relation("item:\(Self.note)", "capture:\(Self.photo)")
        try store.answer(sent.mutationID, .applied)
        try pull([])
        try store.sync.epochChanged(F.epoch2)
        try refuse(sent.mutationID)
        try store.clock.advance(days: 55)
        try pull([item(Self.note), row(.capture, Self.photo)])
        let again = try only(.relation, sent.id).mutationID

        let first = FirstResult(mutationID: again, result: .applied)
        try store.sync.onResults([MutationResult(mutationID: again, result: .duplicate, original: first)])
        try pull([])
        try store.clock.advance(days: 60)

        #expect(try store.sync.forgetSent() == 0)
        try store.clock.advance(milliseconds: 1)
        #expect(try store.sync.forgetSent() == 1)
    }

    @Test func aRowWhoseBodyThisBuildCannotReadStaysRefusedAndDoesNotStopThePull() throws {
        let refused = try relation("item:\(Self.note)", "capture:\(Self.photo)")
        try refuse(refused.mutationID)
        try store.db.connection.execute(script: "UPDATE mutation_outbox SET body = '{\"op\":\"create\",\"entity\":\"relation\"}'")

        try pull([item(Self.note), row(.capture, Self.photo)])

        #expect(try store.sync.standing()?.cursor == 1)
        #expect(try store.state(of: refused.mutationID) == .rejected)
    }

    // MARK: whether a Hub took the commit before (#218 decision 7)

    /// A refusal writes answered_at_ms too. Read as "a Hub took it", a Capture whose original was lost by accident would go
    /// without it and without a word.
    @Test func aCommitNoHubTookIsNotReadAsTakenForHavingBeenRefused() throws {
        let id = try recording(about: [Self.lecture])
        try refuse(try commit(id).mutationID)
        try pull([item(Self.lecture)])
        let again = try commit(id)
        #expect(try store.batch() == [again.mutationID])
        try store.deleteBlobFile(F.abcSHA)

        try store.retry(again.mutationID, missing: [F.abcSHA, F.nist448SHA])

        #expect(try commit(id) == again)
        #expect(try store.state(of: again.mutationID) == .rejected)
        #expect(try store.db.attachments(captureID: id).count == 2)
    }

    @Test func anIDReuseOfACommitNoHubTookIsRefusedAfterItWentAgain() throws {
        let id = try recording(about: [Self.lecture])
        try refuse(try commit(id).mutationID)
        try pull([item(Self.lecture)])
        let again = try commit(id)

        try refuse(again.mutationID, .idReuse)

        #expect(try store.state(of: again.mutationID) == .rejected)
    }

    /// Taken, restored, refused for its lecture, sent again: that a Hub took it still holds, however often it is refused.
    @Test func aCommitAHubTookBeforeItsRefusalGoesOnWithoutAFileThatIsGone() throws {
        let id = try recording(about: [Self.lecture])
        try store.answer(try commit(id).mutationID, .applied)
        try pull([row(.capture, id), item(Self.lecture)])
        try store.deleteBlobFile(F.abcSHA)
        try store.sync.epochChanged(F.epoch2)
        for _ in 0..<2 {
            try refuse(try commit(id).mutationID)
            try pull([item(Self.lecture)])
        }
        let again = try commit(id)
        #expect(again.capture.attachments.map(\.blobSHA256) == [F.abcSHA, F.nist448SHA])

        try store.retry(again.mutationID, missing: [F.abcSHA, F.nist448SHA])

        let rest = try commit(id)
        #expect(rest.capture.attachments.map(\.blobSHA256) == [F.nist448SHA])
        #expect(try store.state(of: rest.mutationID) == .held)
    }

    /// The answer that refused it was lost, and the Hub tells it again as a duplicate's original.
    @Test func aRefusalHeardAsADuplicateStillSaysThatAHubTookTheCommitBefore() throws {
        let id = try recording(about: [Self.lecture])
        try store.answer(try commit(id).mutationID, .applied)
        try pull([row(.capture, id), item(Self.lecture)])
        try store.deleteBlobFile(F.abcSHA)
        try store.sync.epochChanged(F.epoch2)
        let sent = try commit(id).mutationID
        let first = FirstResult(mutationID: sent, result: .rejected, reason: .linkTargetMissing)
        try store.sync.onResults([MutationResult(mutationID: sent, result: .duplicate, original: first)])
        try pull([item(Self.lecture)])

        try store.retry(try commit(id).mutationID, missing: [F.abcSHA, F.nist448SHA])

        #expect(try commit(id).capture.attachments.map(\.blobSHA256) == [F.nist448SHA])
    }

    @Test func anIDReuseOfACommitAHubTookBeforeItsRefusalSaysThatTheHubHasIt() throws {
        let id = try recording(about: [Self.lecture])
        try store.answer(try commit(id).mutationID, .applied)
        try pull([row(.capture, id), item(Self.lecture)])
        try store.sync.epochChanged(F.epoch2)
        try refuse(try commit(id).mutationID)
        try pull([item(Self.lecture)])
        let again = try commit(id)

        try refuse(again.mutationID, .idReuse)

        #expect(try store.state(of: again.mutationID) == .acked)
    }

    /// An earlier build kept no word of whether a Hub took what it refused: such a commit counts as one no Hub took.
    @Test func aCommitAnEarlierBuildLeftRefusedCountsAsOneNoHubTook() throws {
        let id = try recording(about: [Self.lecture])
        let sent = try commit(id).mutationID
        let row = try only(.capture, id)
        try store.db.decided(
            seq: row.seq, to: .rejected, result: #"{"mutation_id":"\#(sent)","reason":"link_target_missing","result":"rejected"}"#, nowMs: 1
        )

        try pull([item(Self.lecture)])

        #expect(try only(.capture, id).state == TransferState.pending.column)
        #expect(try only(.capture, id).answeredAtMs == nil)
    }

    // MARK: retry answers and a restore

    /// Decision 3: a Hub restored before the commit ended knows nothing of the uploads to the one before it.
    @Test func aCommitStillToSendCountsItsRetryAnswersAfreshAfterEachRestore() throws {
        let id = try store.sealedCapture(F.abc)
        let commit = try store.commitOf(id)

        for epoch in [F.epoch2, F.epoch, F.epoch2, F.epoch] {
            try store.storeBlob(F.abcSHA)
            try store.retry(commit, missing: [F.abcSHA])
            try store.storeBlob(F.abcSHA)
            #expect(try store.batch() == [commit])
            try store.sync.epochChanged(epoch)
        }

        #expect(try store.db.outbox(mutationID: commit)?.retries == 0)
        #expect(try store.state(of: commit) == .pending)
    }

    // MARK: helpers

    private func delete(_ entity: MutableEntity, _ id: String) throws -> String {
        let delete = Delete(mutationID: newID(), entity: entity, id: id)
        try store.db.enqueue(.delete(delete), state: .pending)
        return delete.mutationID
    }

    private func answer(_ mutationID: String, _ outcome: MutationOutcome, _ reason: RejectReason? = nil) throws {
        let refused = outcome == .rejected ? reason ?? .linkTargetMissing : nil
        try store.sync.onResults([MutationResult(mutationID: mutationID, result: outcome, reason: refused)])
    }

    /// A create of each entity a delete names too, with the row's id.
    private func someCreates() throws -> [(Mutation, MutableEntity, String)] {
        let item = CreateItem(mutationID: newID(), id: newID(), data: store.course("자료구조"))
        let tagID = newID()
        let tag = ##"{"op":"create","entity":"tag","mutation_id":"\##(newID())","id":"\##(tagID)","data":{"name":"시험","color":"#ff0000"}}"##
        let ends = RelationData(from: "item:\(Self.note)", type: .evidence, to: "capture:\(Self.photo)")
        let relation = CreateRelation(mutationID: newID(), id: "\(ends.from)|evidence|\(ends.to)", data: ends)
        return [
            (.createItem(item), .item, item.id),
            (try WireJSON.decode(Mutation.self, from: Data(tag.utf8)), .tag, tagID), (.createRelation(relation), .relation, relation.id),
        ]
    }

    /// A Relation this device made, waiting to go.
    private func relation(_ from: String, _ to: String) throws -> CreateRelation {
        let data = RelationData(from: from, type: .evidence, to: to)
        let create = CreateRelation(mutationID: newID(), id: "\(from)|evidence|\(to)", data: data)
        try store.db.enqueue(.createRelation(create), state: .pending)
        return create
    }

    /// A sealed Capture of two files about items, its files uploaded.
    private func recording(about items: [String]) throws -> String {
        let id = try store.captures.open(
            origin: Origin(type: .record), links: items.map { CaptureLink(type: .about, to: "item:\($0)") }
        )
        for content in [F.abc, F.nist448] {
            _ = try store.captures.addFile(captureID: id, source: InputStream(data: Data(content.utf8)), file: F.photo)
        }
        try store.captures.seal(captureID: id)
        try store.storeBlob(F.abcSHA)
        try store.storeBlob(F.nist448SHA)
        return id
    }

    private func refuse(_ mutationID: String, _ reason: RejectReason = .linkTargetMissing) throws {
        #expect(try store.batch().contains(mutationID))
        try store.sync.onResults([MutationResult(mutationID: mutationID, result: .rejected, reason: reason)])
        #expect(try store.state(of: mutationID) == .rejected || reason == .idReuse)
    }

    private func commit(_ id: String) throws -> CommitCapture {
        guard case .commitCapture(let commit) = try WireJSON.decode(Mutation.self, from: Data(try only(.capture, id).body.utf8)) else {
            throw StoreError.corrupt("no commit of \(id)")
        }
        return commit
    }

    /// The one row the Outbox has of entity's row id.
    private func only(_ entity: EntityName, _ id: String) throws -> OutboxRow {
        let rows = try store.db.outboxRows(in: TransferState.allCases).filter { $0.entity == entity.rawValue && $0.entityID == id }
        return try #require(rows.count == 1 ? rows.first : nil)
    }

    private func pull(_ changes: [Change]) throws {
        try store.sync.beginPull()
        try store.sync.applyPage(page(changes))
    }

    private func page(_ changes: [Change], hasMore: Bool = false) -> ChangesPage {
        ChangesPage(hubID: F.hubID, epoch: F.epoch, changes: changes, nextSince: 1, hasMore: hasMore)
    }

    private func row(_ entity: EntityName, _ id: String) -> Change {
        Change(entity: entity, id: id, rev: 1, deleted: false, data: [:])
    }

    private func item(_ id: String, _ data: [String: JSONValue] = [:]) -> Change {
        Change(entity: .item, id: id, rev: 1, deleted: false, data: data)
    }
}
