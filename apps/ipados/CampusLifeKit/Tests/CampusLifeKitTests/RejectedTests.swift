import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// The rejected list, "확인 필요" (#16 PR8 decision 5): what the Hub refused without a record, latest answer first,
/// dropped one at a time; a capture.commit is shown and never dropped here.
final class RejectedTests {
    let store: StoreFixture
    let rejected: Rejected

    init() throws {
        let store = try StoreFixture(clock: "2026-03-02T01:00:00.000Z")
        try store.sync.knowHub(hubID: StoreFixture.hubID, epoch: StoreFixture.epoch)
        self.store = store
        rejected = Rejected(db: store.db)
    }

    @Test func theListShowsEachRefusedWriteLatestAnswerFirstWithWhy() throws {
        let first = try store.create("A")
        try store.answer(first, .rejected)
        try store.clock.advance(milliseconds: 5000)
        let second = try store.create("B")
        try store.answer(second, .rejected)
        let pending = try store.create("C")

        let shown = try rejected.shown()

        #expect(shown.map(\.mutationID) == [second, first])
        #expect(shown.allSatisfy { $0.refusal == .reason(.schema) })
        #expect(shown.map(\.op) == ["create", "create"])
        #expect(shown.allSatisfy { $0.discardable })
        #expect(try store.state(of: pending) == .pending)
    }

    @Test func aWriteAnsweredLaterIsListedFirstThoughItWasMadeEarlierAndOneSetAsideComesLast() throws {
        let early = try store.create("A")
        let late = try store.create("B")
        try store.answer(late, .rejected)
        try store.clock.advance(milliseconds: 5000)
        try store.answer(early, .rejected)
        let setAside = try store.create("C")
        try store.sync.refuse(mutationID: setAside)

        #expect(try rejected.shown().map(\.mutationID) == [early, late, setAside])
    }

    @Test func droppingARefusedWriteTakesItOutOfTheOutboxAndNothingElse() throws {
        let refused = try store.create("A")
        try store.answer(refused, .rejected)
        let pending = try store.create("B")
        let entry = try #require(try rejected.shown().first)
        let pendingSeq = try #require(try store.db.outbox(mutationID: pending)).seq

        #expect(try rejected.discard(entry.seq) == .dropped)
        #expect(try rejected.discard(entry.seq) == .gone)
        #expect(try rejected.discard(pendingSeq) == .changed)

        #expect(try rejected.shown().isEmpty)
        #expect(try store.db.outbox(mutationID: refused) == nil)
        #expect(try store.state(of: pending) == .pending)
    }

    @Test func aRefusedCaptureCommitIsShownAndNotDropped() throws {
        let capture = try store.sealedCapture(StoreFixture.abc)
        try store.storeBlob(StoreFixture.abcSHA)
        let commit = try store.commitOf(capture)
        try store.answer(commit, .rejected)
        let entry = try #require(try rejected.shown().first)
        #expect(entry.op == "capture.commit")
        #expect(entry.discardable == false)

        #expect(try rejected.discard(entry.seq) == .changed)

        #expect(try store.state(of: commit) == .rejected)
    }

    @Test func aMoveToAnotherHubLeavesNothingToDropAsTheRefusedGoToTheNewHub() throws {
        let refused = try store.create("A")
        try store.answer(refused, .rejected)

        try store.sync.changeHub()

        #expect(try rejected.shown().isEmpty)
        #expect(try store.state(of: refused) == .pending)
    }

    @Test func aWriteThisDeviceSetAsideWithoutAnAnswerSaysSo() throws {
        let set = try store.create("A")

        try store.sync.refuse(mutationID: set)

        #expect(try rejected.shown().map(\.refusal) == [.unanswered])
        #expect(try rejected.shown().map(\.answeredAtMs) == [nil])
    }

    @Test func whyIsReadFromTheResultAsTheHubWroteIt() {
        #expect(Rejection.of(result: #"{"mutation_id":"m","result":"rejected","reason":"deleted"}"#) == .reason(.deleted))
        #expect(Rejection.of(result: #"{"mutation_id":"m","result":"rejected","reason":"too_late"}"#) == .other("too_late"))
        #expect(
            Rejection.of(result: #"{"mutation_id":"m","result":"duplicate","original":{"mutation_id":"m","result":"rejected","reason":"owner"}}"#)
                == .reason(.owner)
        )
        #expect(Rejection.of(result: #"{"mutation_id":"m","result":"retry","missing_blobs":["ab"]}"#) == .blobs)
        #expect(Rejection.of(result: nil) == .unanswered)
        #expect(Rejection.of(result: "not json") == .unanswered)
    }

    @Test func notCanonicalNamesLineEndsAsWellAsNFC() {
        let text = Rejection.reason(.notCanonical).text

        #expect(text.contains("NFC"))
        #expect(text.contains("줄바꿈"))
    }
}
