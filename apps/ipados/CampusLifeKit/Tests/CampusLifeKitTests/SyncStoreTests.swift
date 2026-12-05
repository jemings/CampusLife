import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// The store side of D24, case for case with Android's SyncStoreTest.
struct SyncStoreTests {
    typealias F = StoreFixture

    let store: StoreFixture

    init() throws {
        store = try StoreFixture()
        try store.sync.knowHub(hubID: F.hubID, epoch: F.epoch)
    }

    var sync: SyncStore { store.sync }

    @Test func theBaseEpochIsTheFirstOneTheHubNamed() throws {
        try sync.knowHub(hubID: F.hubID, epoch: F.epoch2)

        #expect(try sync.standing() == SyncMeta(hubID: F.hubID, epoch: F.epoch, cursor: 0))
    }

    @Test func aStopStaysWithTheStandingUntilTheUserActs() throws {
        try sync.stop("device_revoked")
        let stopped = try sync.standing()
        try sync.resume()

        #expect(stopped == SyncMeta(hubID: F.hubID, epoch: F.epoch, cursor: 0, stopped: "device_revoked"))
        #expect(try sync.standing() == SyncMeta(hubID: F.hubID, epoch: F.epoch, cursor: 0))
    }

    @Test func aChangedEpochSendsWhatTheHubKeptAgainAheadOfWhatItNeverSawEachInItsFirstOrder() throws {
        let settled = try store.create("settled")
        let held = try store.sealedCapture(F.abc)
        let refused = try store.create("refused")
        let acked = try store.create("acked")
        try store.answer(settled, .applied)
        try store.answer(refused, .rejected)
        try sync.beginPull()
        try sync.applyPage(store.lastPage(cursor: 7))
        try store.answer(acked, .applied)
        let unsent = try store.create("unsent")

        try sync.epochChanged(F.epoch2)
        try store.storeBlob(F.abcSHA)

        #expect(try store.batch() == [settled, acked, try store.commitOf(held), unsent])
        #expect(try store.state(of: refused) == .rejected)
        #expect(try sync.standing() == SyncMeta(hubID: F.hubID, epoch: F.epoch2, cursor: 0))
    }

    @Test func aChangedEpochLeavesTheRejectedListToTheUser() throws {
        let gone = try store.sealedCapture(F.abc)
        _ = try store.sealedCapture(F.nist448)
        try store.storeBlob(F.abcSHA)
        #expect(try store.batch() == [try store.commitOf(gone)])
        try store.deleteBlobFile(F.abcSHA)
        try store.retry(try store.commitOf(gone), missing: [F.abcSHA])
        try store.deleteBlobFile(F.nist448SHA)
        try sync.onUpload(sha256: F.nist448SHA, event: .copyLost)
        let unreadable = try store.create("unreadable")
        try sync.refuse(mutationID: unreadable)
        #expect(try sync.backlog().rejectedMutations == 3)
        let refusal = try store.db.outbox(mutationID: try store.commitOf(gone))

        try sync.epochChanged(F.epoch2)

        #expect(try store.batch() == [])
        #expect(try sync.backlog().rejectedMutations == 3)
        #expect(try store.db.outbox(mutationID: try store.commitOf(gone)) == refusal)
        #expect(try store.db.blob(sha256: F.abcSHA) == nil)
        #expect(try store.db.blob(sha256: F.nist448SHA) == nil)
    }

    @Test func aRefusalTheHubKeptInAConflictRecordIsKeptAsSentNotWithTheRejected() throws {
        let edit = try store.create("edit")
        _ = try store.batch()
        try sync.onResults([
            MutationResult(mutationID: edit, result: .rejected, reason: .deleted, conflictRecordIDs: [edit]),
        ])

        #expect(try sync.backlog().rejectedMutations == 0)
        #expect(try store.state(of: edit) == .settled)
        try sync.epochChanged(F.epoch2)
        #expect(try store.batch() == [edit])
    }

    @Test func aDuplicateOfARefusalKeptInAConflictRecordStaysKeptAsSent() throws {
        let edit = try store.create("edit")
        _ = try store.batch()
        try sync.onResults([
            MutationResult(mutationID: edit, result: .rejected, reason: .deleted, conflictRecordIDs: [edit]),
        ])
        try sync.epochChanged(F.epoch2)
        #expect(try store.batch() == [edit])

        let recorded = FirstResult(mutationID: edit, result: .rejected, reason: .deleted, conflictRecordIDs: [edit])
        try sync.onResults([MutationResult(mutationID: edit, result: .duplicate, original: recorded)])

        #expect(try sync.backlog().rejectedMutations == 0)
        #expect(try store.state(of: edit) == .settled)
    }

    @Test func aCommitAnsweredRetryThreeTimesInARowItsBlobsUploadedEachTimeGoesToTheRejectedList() throws {
        let capture = try store.sealedCapture(F.abc)
        try store.storeBlob(F.abcSHA)
        let commit = try store.commitOf(capture)
        for _ in 0..<2 {
            #expect(try store.batch() == [commit])
            try store.retry(commit, missing: [F.abcSHA])
            #expect(try store.state(of: commit) == .held)
            try store.storeBlob(F.abcSHA)
        }

        #expect(try store.batch() == [commit])
        try store.retry(commit, missing: [F.abcSHA])

        #expect(try store.state(of: commit) == .rejected)
        #expect(try sync.backlog().rejectedMutations == 1)
        #expect(try store.batch() == [])
    }

    @Test func aCommitSentAgainAfterAnEpochChangeCountsItsRetryAnswersAfresh() throws {
        let commit = try commitRetriedTwice()
        _ = try store.batch()
        try sync.onResults([MutationResult(mutationID: commit, result: .applied)])
        try sync.beginPull()
        try sync.applyPage(store.lastPage(cursor: 1))
        try sync.epochChanged(F.epoch2)
        #expect(try store.batch() == [commit])

        try store.retry(commit, missing: [F.abcSHA])

        #expect(try store.state(of: commit) == .held)
    }

    @Test func aCommitThePreviousHubAnsweredRetryGetsCommitRetriesAnswersFromTheNewOne() throws {
        let commit = try commitRetriedTwice()
        try sync.changeHub()
        try sync.knowHub(hubID: F.otherHubID, epoch: F.epoch2)
        #expect(try store.batch() == [commit])

        try store.retry(commit, missing: [F.abcSHA])

        #expect(try store.state(of: commit) == .held)
    }

    @Test func aMutationThePreviousHubRefusedIsKeptSentRetentionDaysFromTheNewHubsAnswer() throws {
        let edit = try store.create("edit")
        try store.answer(edit, .rejected)
        try store.clock.advance(days: 61)
        try sync.changeHub()
        try sync.knowHub(hubID: F.otherHubID, epoch: F.epoch2)
        #expect(try store.batch() == [edit])
        try sync.onResults([MutationResult(mutationID: edit, result: .applied)])
        try sync.beginPull()
        try sync.applyPage(store.lastPage(cursor: 1))

        #expect(try sync.forgetSent() == 0)
        #expect(try store.state(of: edit) == .settled)
    }

    @Test func handlingTheSameEpochChangeTwiceEndsWhereHandlingItOnceDoes() throws {
        let first = try store.create("first")
        try store.answer(first, .applied)
        let held = try store.sealedCapture(F.abc)
        let second = try store.create("second")

        try sync.epochChanged(F.epoch2)
        let once = try store.batch()
        try sync.epochChanged(F.epoch2)
        try store.storeBlob(F.abcSHA)

        #expect(once == [first, second])
        #expect(try store.batch() == [first, try store.commitOf(held), second])
    }

    @Test func aChangedEpochEmptiesTheCacheAndReadsTheFeedFromItsStart() throws {
        let id = try store.items.create(store.course("A"))
        try store.db.putCached(CachedRow(entity: "item", id: id, rev: 3, data: "{\"id\":\"\(id)\"}"))
        try sync.applyPage(store.lastPage(cursor: 3))

        try sync.epochChanged(F.epoch2)

        #expect(try store.db.cached(entity: "item", id: id) == nil)
        #expect(try sync.standing()?.cursor == 0)
    }

    @Test func anEpochChangeBeforeTheHubIsKnownIsRefused() throws {
        let fresh = try StoreFixture()

        #expect(throws: StoreError.self) { try fresh.sync.epochChanged(F.epoch2) }
    }

    @Test func aConfirmedChangeOfHubForgetsWhatThePreviousHubAnsweredAndSendsTheNewOneWhatItRefused() throws {
        let settled = try store.create("settled")
        try store.answer(settled, .applied)
        try sync.beginPull()
        try sync.applyPage(store.lastPage(cursor: 3))
        let pulling = try store.create("pulling")
        try store.answer(pulling, .applied)
        try sync.beginPull()
        let acked = try store.create("acked")
        try store.answer(acked, .applied)
        let refused = try store.create("refused")
        try store.answer(refused, .rejected)
        let waiting = try store.create("waiting")
        let held = try store.commitOf(try store.sealedCapture(F.abc))
        try store.db.putCached(CachedRow(entity: "item", id: "x", rev: 1, data: "{}"))
        try sync.stop("wrong_hub")

        try sync.changeHub()

        #expect(try sync.standing() == nil)
        #expect(try store.db.cached(entity: "item", id: "x") == nil)
        for gone in [settled, pulling, acked] {
            #expect(try store.db.outbox(mutationID: gone) == nil, "\(gone)")
        }
        let resent = try #require(try store.db.outbox(mutationID: refused))
        #expect(resent.state == "pending")
        #expect(resent.result == nil)
        #expect(try store.state(of: held) == .held)
        #expect(try store.batch() == [refused, waiting])
        try sync.knowHub(hubID: F.otherHubID, epoch: F.epoch2)
        #expect(try sync.standing() == SyncMeta(hubID: F.otherHubID, epoch: F.epoch2, cursor: 0))
    }

    @Test func aConfirmedChangeOfHubKeepsEachCaptureCommitThePreviousHubAnsweredApartAndNeverSendsItAgain() throws {
        let settled = try store.sealedCapture(F.abc)
        try store.storeBlob(F.abcSHA)
        try store.answer(try store.commitOf(settled), .applied)
        try sync.beginPull()
        try sync.applyPage(store.lastPage(cursor: 2))
        let acked = try store.sealedCapture(F.nist448)
        try store.storeBlob(F.nist448SHA)
        try store.answer(try store.commitOf(acked), .applied)
        let edit = try store.create("edit")
        try store.answer(edit, .applied)

        try sync.changeHub()

        #expect(try store.db.outbox(mutationID: edit) == nil)
        for capture in [settled, acked] {
            #expect(try store.state(of: try store.commitOf(capture)) == .previousHub)
        }
        #expect(try store.batch() == [])

        try sync.knowHub(hubID: F.otherHubID, epoch: F.epoch)
        try sync.epochChanged(F.epoch2)
        try sync.changeHub()
        try store.clock.advance(days: SyncStore.sentRetentionDays + 1)
        try sync.forgetSent()

        #expect(try store.batch() == [])
        for capture in [settled, acked] {
            #expect(try store.state(of: try store.commitOf(capture)) == .previousHub)
        }
    }

    @Test func aSentMutationIsForgottenSentRetentionDaysAfterItsFirstAnswerACaptureCommitIsKept() throws {
        let edit = try store.create("edit")
        let capture = try store.sealedCapture(F.abc)
        try store.storeBlob(F.abcSHA)
        try store.answer(edit, .applied)
        try store.answer(try store.commitOf(capture), .applied)
        try sync.beginPull()
        try sync.applyPage(store.lastPage(cursor: 2))

        try store.clock.advance(days: 60)
        #expect(try sync.forgetSent() == 0)
        try store.clock.advance(milliseconds: 1)
        #expect(try sync.forgetSent() == 1)

        #expect(try store.db.outboxRows(in: [.settled]).map(\.mutationID) == [try store.commitOf(capture)])
        #expect(try store.db.outbox(mutationID: edit) == nil)
    }

    @Test func theRetentionOfASentMutationCountsFromItsFirstAnswerNotFromItsSending() throws {
        let edit = try store.create("edit")
        _ = try store.batch()
        try store.clock.advance(days: 10)
        try sync.onResults([MutationResult(mutationID: edit, result: .applied)])
        try sync.beginPull()
        try sync.applyPage(store.lastPage(cursor: 1))

        try store.clock.advance(days: 60)
        #expect(try sync.forgetSent() == 0)
        try store.clock.advance(milliseconds: 1)
        #expect(try sync.forgetSent() == 1)
        #expect(try store.db.outbox(mutationID: edit) == nil)
    }

    @Test func aMutationARestoredHubLostAndAppliedAgainCountsItsRetentionFromThatAnswer() throws {
        let edit = try store.create("edit")
        try store.answer(edit, .applied)
        try sync.beginPull()
        try sync.applyPage(store.lastPage(cursor: 1))
        try store.clock.advance(days: 50)
        try sync.epochChanged(F.epoch2)
        #expect(try store.batch() == [edit])
        try sync.onResults([MutationResult(mutationID: edit, result: .applied)])
        try sync.beginPull()
        try sync.applyPage(store.lastPage(cursor: 1))

        try store.clock.advance(days: 11)

        #expect(try sync.forgetSent() == 0)
        #expect(try store.state(of: edit) == .settled)
    }

    @Test func aConflictOrARefusalKeptInAConflictRecordIsForgottenSentRetentionDaysAfterItsAnswer() throws {
        let conflicted = try store.create("conflicted")
        let partly = try store.create("partly")
        let recorded = try store.create("recorded")
        _ = try store.batch()
        try sync.onResults([
            MutationResult(mutationID: conflicted, result: .conflict, appliedFields: [], conflictedFields: ["title"]),
            MutationResult(mutationID: partly, result: .conflict, appliedFields: ["title"], conflictedFields: ["fields"]),
            MutationResult(mutationID: recorded, result: .rejected, reason: .deleted, conflictRecordIDs: [recorded]),
        ])
        try sync.beginPull()
        try sync.applyPage(store.lastPage(cursor: 1))
        #expect(try store.db.outboxRows(in: [.settled]).map(\.mutationID) == [conflicted, partly, recorded])

        try store.clock.advance(days: 60)
        #expect(try sync.forgetSent() == 0)
        try store.clock.advance(milliseconds: 1)
        #expect(try sync.forgetSent() == 3)
    }

    @Test func aDuplicateAnswerToAMutationSentAgainAfterAnEpochChangeKeepsItsFirstAnswerTime() throws {
        let edit = try store.create("edit")
        try store.answer(edit, .applied)
        try sync.beginPull()
        try sync.applyPage(store.lastPage(cursor: 1))
        try store.clock.advance(days: 40)
        try sync.epochChanged(F.epoch2)
        #expect(try store.batch() == [edit])
        try sync.onResults([
            MutationResult(
                mutationID: edit, result: .duplicate, original: FirstResult(mutationID: edit, result: .applied)
            ),
        ])
        try sync.beginPull()
        try sync.applyPage(store.lastPage(cursor: 1))

        try store.clock.advance(days: 20, milliseconds: 1)

        #expect(try sync.forgetSent() == 1)
        #expect(try store.db.outbox(mutationID: edit) == nil)
    }

    @Test func theBacklogCountsWhatWaitsHere() throws {
        _ = try store.captures.open(origin: Origin(type: .camera))
        _ = try store.sealedCapture(F.abc)
        let sent = try store.create("sent")
        try store.answer(sent, .applied)
        let refused = try store.create("refused")
        try store.answer(refused, .rejected)
        _ = try store.create("waiting")
        try store.db.putCached(CachedRow(entity: "item", id: "x", rev: 1, data: "{\"title\":\"가\"}"))

        #expect(
            try sync.backlog()
                == SyncStore.Backlog(
                    pendingCaptures: 2, pendingMutations: 2, rejectedMutations: 1, cacheBytes: 15, blobBytes: 3
                )
        )
    }

    @Test func aSealedCaptureWaitsHeldUntilEveryBlobOfItIsStored() throws {
        let capture = try store.sealedCapture(F.abc)
        let commit = try store.commitOf(capture)
        #expect(try store.state(of: commit) == .held)
        #expect(try sync.uploads().map(\.sha256) == [F.abcSHA])

        try sync.onUpload(sha256: F.abcSHA, event: .sessionOpened)
        #expect(try sync.uploads().map(\.state) == [.uploading])
        #expect(try store.batch() == [])

        try sync.onUpload(sha256: F.abcSHA, event: .hubHasBlob)
        #expect(try sync.uploads() == [])
        #expect(try store.batch() == [commit])
    }

    @Test func aCopyLostThatStillHoldsItsBytesIsUploadedAgainAndOneThatDoesNotLeavesItsCommitRejected() throws {
        let kept = try store.sealedCapture(F.abc)
        let lost = try store.sealedCapture(F.nist448)
        try sync.onUpload(sha256: F.abcSHA, event: .sessionOpened)
        try sync.onUpload(sha256: F.nist448SHA, event: .sessionOpened)

        try sync.onUpload(sha256: F.abcSHA, event: .copyLost)
        try store.deleteBlobFile(F.nist448SHA)
        try sync.onUpload(sha256: F.nist448SHA, event: .copyLost)

        #expect(try sync.uploads().map { [$0.sha256, $0.state.column] } == [[F.abcSHA, "waiting"]])
        #expect(try store.state(of: try store.commitOf(kept)) == .held)
        #expect(try store.state(of: try store.commitOf(lost)) == .rejected)
    }

    @Test func aBlobTheHubLostAfterItWasStoredIsUploadedAgainAndHoldsItsCommit() throws {
        let capture = try store.sealedCapture(F.abc)
        try store.storeBlob(F.abcSHA)
        let commit = try store.commitOf(capture)
        #expect(try store.batch() == [commit])

        try store.retry(commit, missing: [F.abcSHA])

        #expect(try store.state(of: commit) == .held)
        #expect(try sync.uploads().map { [$0.sha256, $0.state.column] } == [[F.abcSHA, "waiting"]])
        #expect(try store.db.outbox(mutationID: commit)?.retries == 1)
    }

    @Test func aRetryForAMutationThatIsNoCaptureCommitMovesNothing() throws {
        let edit = try store.create("edit")
        _ = try store.batch()

        try store.retry(edit, missing: [F.abcSHA])
        try sync.onResults([MutationResult(mutationID: edit, result: .notAttempted)])

        #expect(try store.state(of: edit) == .pending)
    }

    @Test func anAnswerToAMutationThisStoreDoesNotHoldIsLeftAlone() throws {
        try sync.onResults([MutationResult(mutationID: "6f1c2b3a-4d5e-4f60-8a7b-9c0d1e2f3a4b", result: .applied)])

        #expect(try store.batch() == [])
    }

    @Test func aBatchTakesAtMostMaxPendingMutationsInTheOrderTheyWereMade() throws {
        let made = try (0..<3).map { try store.create("item \($0)") }

        #expect(try sync.nextBatch(max: 2).map(\.mutationID) == Array(made.prefix(2)))
        #expect(try sync.firstPending() == made[0])
    }

    private func commitRetriedTwice() throws -> String {
        let capture = try store.sealedCapture(F.abc)
        try store.storeBlob(F.abcSHA)
        let commit = try store.commitOf(capture)
        for _ in 0..<2 {
            #expect(try store.batch() == [commit])
            try store.retry(commit, missing: [F.abcSHA])
            try store.storeBlob(F.abcSHA)
        }
        return commit
    }
}
