import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// The open ConflictRecords and their resolution (#16 PR8 decision 2), as the Hub's /conflicts page shows and resolves
/// them (services/agent conflicts_admin.py).
final class ConflictsTests {
    static let hub = "c56a4180-65aa-42ec-a945-5fd21dec0538"
    static let epoch = "e4eaaaf2-d142-41ff-9e1f-2b3c4d5e6f70"

    let store: StoreFixture
    let conflicts: Conflicts
    var rev: Int64 = 0

    init() throws {
        let store = try StoreFixture(clock: "2026-03-02T01:00:00.000Z")
        try store.sync.knowHub(hubID: Self.hub, epoch: Self.epoch)
        let box = Counter()
        self.store = store
        counter = box
        conflicts = Conflicts(db: store.db, wrote: { box.count += 1 })
    }

    private let counter: Counter

    @Test func anOpenRecordShowsEachUnitBesideTheHubsValueAndWhatWasSubmitted() throws {
        let id = try cached(["title": .string("A"), "body": .string("허브의 본문")])
        let record = try pullRecord(id, ["title": .string("다른 제목"), "body": .string("보낸 본문")])

        let shown = try conflicts.shown()

        #expect(shown.map(\.id) == [record])
        let first = try #require(shown.first)
        #expect(first.entity == .item)
        #expect(first.entityID == id)
        #expect(first.target == .shown(name: "A", inTrash: false))
        #expect(first.state == .open)
        #expect(first.units.map(\.unit.keys) == [["body"], ["title"]])
        #expect(first.units.map(\.hub) == [["body": .string("허브의 본문")], ["title": .string("A")]])
        #expect(first.units.map(\.submitted) == [["body": .string("보낸 본문")], ["title": .string("다른 제목")]])
        #expect(first.units.map(\.writable) == [true, false])
        #expect(first.seen == ["body": .string("허브의 본문"), "title": .string("A")])
    }

    @Test func aResolvedRecordAndOneNamingNoEntityAResolveCanNameAreNotShown() throws {
        let id = try cached(["title": .string("A")])
        _ = try pullRecord(id, ["title": .string("B")], resolved: true)
        rev += 1
        let odd = UUID().uuidString.lowercased()
        try pull(Change(entity: .conflictRecord, id: odd, rev: rev, deleted: false, data: [
            "id": .string(odd), "entity_ref": .string("suggestion:\(id)"),
            "set": .object(["title": .object(["from": .string("A"), "to": .string("B")])]),
        ]))

        #expect(try conflicts.shown().isEmpty)
    }

    @Test func aRecordTheFeedRemovedIsNotShown() throws {
        let id = try cached(["title": .string("A")])
        let record = try pullRecord(id, ["title": .string("B")])
        rev += 1

        try pull(Change(entity: .conflictRecord, id: record, rev: rev, deleted: true))

        #expect(try conflicts.shown().isEmpty)
    }

    /// The table services/agent user_data.py units gives for the same keys (BOUND_KEYS all_day, starts_at, due_at,
    /// ends_at): each bound group whole, then every other key alone.
    @Test func keysGroupAsTheHubGroupsThem() {
        let table: [([String], [[String]])] = [
            ([], []),
            (["body"], [["body"]]),
            (["all_day", "starts_at"], [["all_day", "starts_at"]]),
            (["due_at", "title"], [["due_at"], ["title"]]),
            (["fields.reminders", "starts_at"], [["starts_at"], ["fields.reminders"]]),
            (
                ["all_day", "body", "due_at", "ends_at", "fields.url", "starts_at", "title"],
                [["all_day", "due_at", "ends_at", "starts_at"], ["body"], ["fields.url"], ["title"]]
            ),
            (["ends_at", "fields.category", "starts_at"], [["ends_at", "starts_at"], ["fields.category"]]),
        ]
        for (keys, units) in table {
            #expect(Conflicts.units(keys).map(\.keys) == units, "\(keys)")
        }
    }

    @Test func aRecordOfBoundDatesIsShownAndTakenAsOneUnit() throws {
        let id = try cached([
            "kind": .string("event"), "starts_at": .string("2026-03-02T01:00:00.000Z"), "ends_at": .string("2026-03-02T02:00:00.000Z"),
        ])
        let record = try pullRecord(id, ["starts_at": .string("2026-03-03T01:00:00.000Z"), "ends_at": .string("2026-03-03T02:00:00.000Z")])
        let shown = try #require(try conflicts.shown().first)
        #expect(shown.units.map(\.unit.keys) == [["ends_at", "starts_at"]])

        #expect(try conflicts.resolve(record, choices: [shown.units[0].unit: .submitted], seen: shown.seen) == .queued)

        let set = try #require(try resolve(of: try sent().last).set)
        #expect(set == [
            "starts_at": SetEntry(seen: .value(.string("2026-03-02T01:00:00.000Z")), to: .string("2026-03-03T01:00:00.000Z")),
            "ends_at": SetEntry(seen: .value(.string("2026-03-02T02:00:00.000Z")), to: .string("2026-03-03T02:00:00.000Z")),
        ])
    }

    @Test func keepingEveryValueSendsAResolveWithNoSet() throws {
        let id = try cached(["title": .string("A")])
        let record = try pullRecord(id, ["title": .string("B")])
        let shown = try #require(try conflicts.shown().first)

        #expect(try conflicts.resolve(record, choices: [:], seen: shown.seen) == .queued)
        #expect(try conflicts.resolve(record, choices: [:], seen: shown.seen) == .notOpen)

        let sent = try sent()
        #expect(sent.count == 1)
        let resolve = try resolve(of: sent.first)
        #expect(resolve.conflictRecordID == record)
        #expect(resolve.entity == .item)
        #expect(resolve.set == nil)
    }

    @Test func aValueTakenCarriesWhatTheUserSawAsItsFromThoughTheHubMovedSince() throws {
        let id = try cached(["title": .string("A"), "body": .string("본 본문")])
        let record = try pullRecord(id, ["title": .string("보낸 제목"), "body": .string("보낸 본문")])
        let shown = try #require(try conflicts.shown().first)
        try pull(item(id, ["title": .string("나중 제목"), "body": .string("나중 본문")]))

        let choices = Dictionary(uniqueKeysWithValues: shown.units.map { ($0.unit, Conflicts.Choice.submitted) })
        #expect(try conflicts.resolve(record, choices: choices, seen: shown.seen) == .queued)

        let set = try #require(try resolve(of: try sent().last).set)
        #expect(set == [
            "title": SetEntry(seen: .value(.string("A")), to: .string("보낸 제목")),
            "body": SetEntry(seen: .textHash(textHash("본 본문")), to: .string("보낸 본문")),
        ])
    }

    @Test func aTextWrittenAnewGoesOutWithLineFeedsInNFC() throws {
        let id = try cached(["title": .string("A"), "body": .string("본문")])
        let record = try pullRecord(id, ["body": .string("보낸 본문")])
        let shown = try #require(try conflicts.shown().first)

        let written = Conflicts.Choice.written("cafe\u{301}\r\n둘째 줄\r셋째 줄")
        #expect(try conflicts.resolve(record, choices: [shown.units[0].unit: written], seen: shown.seen) == .queued)

        let set = try #require(try resolve(of: try sent().last).set)
        #expect(set == ["body": SetEntry(seen: .textHash(textHash("본문")), to: .string("caf\u{e9}\n둘째 줄\n셋째 줄"))])
    }

    @Test func onlyATextColumnIsWrittenAnew() throws {
        let id = try cached(["title": .string("A")])
        let record = try pullRecord(id, ["title": .string("B")])
        let shown = try #require(try conflicts.shown().first)

        #expect(throws: StoreError.self) {
            try self.conflicts.resolve(record, choices: [shown.units[0].unit: .written("C")], seen: shown.seen)
        }
        #expect(try sent().isEmpty)
        #expect(counter.count == 0)
    }

    @Test func takingAValueForAnItemInTheTrashRestoresItFirst() throws {
        let id = try cached(["title": .string("A"), "deleted_at": .string("2026-03-01T00:00:00.000Z")])
        let record = try pullRecord(id, ["title": .string("B")])
        let shown = try #require(try conflicts.shown().first)
        #expect(shown.target == .shown(name: "A", inTrash: true))

        #expect(try conflicts.resolve(record, choices: [shown.units[0].unit: .submitted], seen: shown.seen) == .queued)

        let sent = try sent()
        #expect(sent.count == 2)
        guard case .restore(let restore)? = sent.first else {
            Issue.record("the first is not a restore: \(sent)")
            return
        }
        #expect(restore.entity == .item)
        #expect(restore.id == id)
        #expect(try resolve(of: sent.last).set == ["title": SetEntry(seen: .value(.string("A")), to: .string("B"))])
    }

    @Test func keepingEveryValueOfAnItemInTheTrashLeavesItThere() throws {
        let id = try cached(["title": .string("A"), "deleted_at": .string("2026-03-01T00:00:00.000Z")])
        let record = try pullRecord(id, ["title": .string("B")])
        let shown = try #require(try conflicts.shown().first)

        #expect(try conflicts.resolve(record, choices: [:], seen: shown.seen) == .queued)

        let sent = try sent()
        #expect(sent.count == 1)
        #expect(try resolve(of: sent.first).set == nil)
    }

    @Test func valuesThatWouldLeaveATrashedItemBreakingARuleRestoreNothingAndQueueNothing() throws {
        let id = try cached([
            "kind": .string("event"), "starts_at": .string("2026-03-02T01:00:00.000Z"), "ends_at": .string("2026-03-02T02:00:00.000Z"),
            "deleted_at": .string("2026-03-01T00:00:00.000Z"),
        ])
        let record = try pullRecord(id, ["starts_at": .null])
        let shown = try #require(try conflicts.shown().first)

        let resolved = try conflicts.resolve(record, choices: [shown.units[0].unit: .submitted], seen: shown.seen)

        #expect(resolved == .wouldBreak([.endsNeedStart]))
        #expect(try sent().isEmpty)
        #expect(counter.count == 0)
        #expect(try conflicts.shown().first?.state == .open)
    }

    @Test func anItemOutOfTheTrashIsLeftToTheHubsCheck() throws {
        let id = try cached([
            "kind": .string("event"), "starts_at": .string("2026-03-02T01:00:00.000Z"), "ends_at": .string("2026-03-02T02:00:00.000Z"),
        ])
        let record = try pullRecord(id, ["starts_at": .null])
        let shown = try #require(try conflicts.shown().first)

        #expect(try conflicts.resolve(record, choices: [shown.units[0].unit: .submitted], seen: shown.seen) == .queued)
        #expect(try sent().count == 1)
    }

    @Test func aRecordWhoseTargetIsGoneOnlyCloses() throws {
        let gone = UUID().uuidString.lowercased()
        let record = try pullRecord(gone, ["title": .string("B")])
        let shown = try #require(try conflicts.shown().first)
        #expect(shown.target == .gone)

        #expect(try conflicts.resolve(record, choices: [:], seen: shown.seen) == .queued)

        #expect(try resolve(of: try sent().last).set == nil)
    }

    @Test func aValueTakenForATargetGoneSinceTheSheetOpenedQueuesNothing() throws {
        let id = try cached(["title": .string("A")])
        let record = try pullRecord(id, ["title": .string("B")])
        let shown = try #require(try conflicts.shown().first)
        rev += 1
        try pull(Change(entity: .item, id: id, rev: rev, deleted: true))

        let resolved = try conflicts.resolve(record, choices: [shown.units[0].unit: .submitted], seen: shown.seen)

        #expect(resolved == .gone)
        #expect(try sent().isEmpty)
        #expect(counter.count == 0)
        #expect(try conflicts.shown().first?.target == .gone)
    }

    @Test func aRecordOfALinksCloudPolicyIsNamedByItsUrlAndResolvesLikeAnyOther() throws {
        let capture = UUID().uuidString.lowercased()
        let url = "https://example.edu/notice/42"
        rev += 1
        try pull(Change(entity: .capture, id: capture, rev: rev, deleted: false, data: [
            "id": .string(capture), "device_id": .string("6f1e2d3c-4b5a-4968-8776-5e4d3c2b1a09"),
            "created_at": .string("2026-03-02T00:00:00.000Z"), "origin": .object(["type": .string("share")]), "url": .string(url),
        ]))
        let record = UUID().uuidString.lowercased()
        rev += 1
        try pull(Change(entity: .conflictRecord, id: record, rev: rev, deleted: false, data: [
            "id": .string(record), "entity_ref": .string("capture:\(capture)"),
            "set": .object(["cloud_policy": .object(["from": .null, "to": .string("cloud_allowed")])]),
        ]))

        let shown = try #require(try conflicts.shown().first)

        #expect(shown.id == record)
        #expect(shown.entity.rawValue == "capture")
        #expect(shown.target == .shown(name: url, inTrash: false))
        #expect(shown.units.map(\.hub) == [["cloud_policy": .null]])
        #expect(try conflicts.resolve(record, choices: [shown.units[0].unit: .submitted], seen: shown.seen) == .queued)
        let resolve = try resolve(of: try sent().last)
        #expect(resolve.entity.rawValue == "capture")
        #expect(resolve.set == ["cloud_policy": SetEntry(seen: .value(.null), to: .string("cloud_allowed"))])
    }

    @Test func twoOpenRecordsShowTheOneTheHubChangedLastFirst() throws {
        let id = try cached(["title": .string("A"), "body": .string("본문")])
        // The cache reads rows by id: the older record's id sorts first, so only the rev order puts the newer first.
        let older = try pullRecord(id, ["title": .string("B")], record: "00000000-0000-4000-8000-000000000000")
        let newer = try pullRecord(id, ["body": .string("C")], record: "ffffffff-ffff-4fff-bfff-ffffffffffff")

        #expect(try conflicts.shown().map(\.id) == [newer, older])
    }

    @Test func aResolveOnItsWayShowsAsSendingUntilThePullBringsTheRecordResolved() throws {
        let id = try cached(["title": .string("A")])
        let record = try pullRecord(id, ["title": .string("B")])
        let shown = try #require(try conflicts.shown().first)
        _ = try conflicts.resolve(record, choices: [:], seen: shown.seen)

        #expect(try conflicts.shown().first?.state == .sending)
        try answer(.applied)
        #expect(try conflicts.shown().first?.state == .sending)

        try pull(recordChange(record, id, ["title": .string("B")], resolved: true))
        #expect(try conflicts.shown().isEmpty)
    }

    @Test func aRefusedResolveSaysWhyAndCanBeSentAgain() throws {
        let id = try cached(["title": .string("A")])
        let record = try pullRecord(id, ["title": .string("B")])
        let shown = try #require(try conflicts.shown().first)
        _ = try conflicts.resolve(record, choices: [shown.units[0].unit: .submitted], seen: shown.seen)

        try answer(.rejected, reason: .schema)

        #expect(try conflicts.shown().first?.state == .refused(.reason(.schema), restored: false))
        #expect(try conflicts.resolve(record, choices: [:], seen: shown.seen) == .queued)
        #expect(counter.count == 2)
    }

    @Test func aRestoreTheHubWroteWhileRefusingItsResolveIsSaid() throws {
        let id = try cached(["title": .string("A"), "deleted_at": .string("2026-03-01T00:00:00.000Z")])
        let record = try pullRecord(id, ["title": .string("B")])
        let shown = try #require(try conflicts.shown().first)
        _ = try conflicts.resolve(record, choices: [shown.units[0].unit: .submitted], seen: shown.seen)
        let batch = try store.sync.nextBatch().map(\.mutationID)
        try #require(batch.count == 2)

        try store.sync.onResults([
            MutationResult(mutationID: batch[0], result: .applied),
            MutationResult(mutationID: batch[1], result: .rejected, reason: .schema),
        ])

        #expect(try conflicts.shown().first?.state == .refused(.reason(.schema), restored: true))
    }

    @Test func aRefusedResolveRightAfterAnAppliedPatchOfAnotherItemSaysNothingWasRestored() throws {
        let other = try cached(["title": .string("X")])
        let id = try cached(["title": .string("A")])
        let record = try pullRecord(id, ["title": .string("B")])
        let shown = try #require(try conflicts.shown().first)
        try store.items.patch(EntityRef(entity: .item, id: other), ["title": .string("Y")])
        try answer(.applied)
        _ = try conflicts.resolve(record, choices: [shown.units[0].unit: .submitted], seen: shown.seen)
        try answer(.rejected, reason: .schema)

        #expect(try conflicts.shown().first?.state == .refused(.reason(.schema), restored: false))
    }

    @Test func aRefusedResolveAfterAnAppliedPatchOfItsOwnTargetSaysNothingWasRestored() throws {
        let id = try cached(["title": .string("A"), "body": .string("본문")])
        let record = try pullRecord(id, ["title": .string("B")])
        let shown = try #require(try conflicts.shown().first)
        try store.items.patch(EntityRef(entity: .item, id: id), ["body": .string("고친 본문")])
        try answer(.applied)
        _ = try conflicts.resolve(record, choices: [shown.units[0].unit: .submitted], seen: shown.seen)
        try answer(.rejected, reason: .schema)

        #expect(try conflicts.shown().first?.state == .refused(.reason(.schema), restored: false))
    }

    @Test func aRestoreOfAnotherItemRightBeforeARefusedResolveIsNotItsRestore() throws {
        let other = try cached(["title": .string("X"), "deleted_at": .string("2026-03-01T00:00:00.000Z")])
        let id = try cached(["title": .string("A")])
        let record = try pullRecord(id, ["title": .string("B")])
        let shown = try #require(try conflicts.shown().first)
        try store.db.enqueue(.restore(Restore(mutationID: UUID().uuidString.lowercased(), entity: .item, id: other)), state: .pending)
        try answer(.applied)
        _ = try conflicts.resolve(record, choices: [shown.units[0].unit: .submitted], seen: shown.seen)
        try answer(.rejected, reason: .schema)

        #expect(try conflicts.shown().first?.state == .refused(.reason(.schema), restored: false))
    }

    @Test func aRestoreSentAgainAfterAnEpochChangeStillCountsForItsResolve() throws {
        let trashed: [String: JSONValue] = ["title": .string("A"), "deleted_at": .string("2026-03-01T00:00:00.000Z")]
        let id = try cached(trashed)
        let record = try pullRecord(id, ["title": .string("B")])
        let shown = try #require(try conflicts.shown().first)
        _ = try conflicts.resolve(record, choices: [shown.units[0].unit: .submitted], seen: shown.seen)
        let first = try store.sync.nextBatch().map(\.mutationID)
        try #require(first.count == 2)
        try store.sync.onResults([MutationResult(mutationID: first[0], result: .applied)])

        try store.sync.epochChanged(StoreFixture.epoch2)
        try pull(item(id, trashed), recordChange(record, id, ["title": .string("B")], resolved: false), epoch: StoreFixture.epoch2)
        let again = try store.sync.nextBatch().map(\.mutationID)
        #expect(again == first)
        try store.sync.onResults([
            MutationResult(mutationID: first[0], result: .applied),
            MutationResult(mutationID: first[1], result: .rejected, reason: .schema),
        ])

        #expect(try conflicts.shown().first?.state == .refused(.reason(.schema), restored: true))
    }

    @Test func aRefusedResolveLongAfterAnEarlierRestoreOfItsTargetSaysNothingWasRestored() throws {
        let id = try cached(["title": .string("A"), "deleted_at": .string("2026-03-01T00:00:00.000Z")])
        let earlier = try pullRecord(id, ["title": .string("B")])
        let first = try #require(try conflicts.shown().first)
        _ = try conflicts.resolve(earlier, choices: [first.units[0].unit: .submitted], seen: first.seen)
        try store.sync.onResults(try store.sync.nextBatch().map { MutationResult(mutationID: $0.mutationID, result: .applied) })
        try pull(item(id, ["title": .string("B")]), recordChange(earlier, id, ["title": .string("B")], resolved: true))
        let later = try pullRecord(id, ["title": .string("C")])
        let second = try #require(try conflicts.shown().first)
        _ = try conflicts.resolve(later, choices: [second.units[0].unit: .submitted], seen: second.seen)
        try answer(.rejected, reason: .schema)

        #expect(try conflicts.shown().first?.state == .refused(.reason(.schema), restored: false))
    }

    @Test func aRefusedResolveOfAnotherRecordAfterTheEarlierRefusedResolveWasDroppedSaysNothingWasRestored() throws {
        let rejected = Rejected(db: store.db, files: store.files)
        let id = try cached(["title": .string("A"), "deleted_at": .string("2026-03-01T00:00:00.000Z")])
        let earlier = try pullRecord(id, ["title": .string("B")])
        let first = try #require(try conflicts.shown().first)
        _ = try conflicts.resolve(earlier, choices: [first.units[0].unit: .submitted], seen: first.seen)
        let batch = try store.sync.nextBatch()
        try #require(batch.count == 2)
        try store.sync.onResults([
            MutationResult(mutationID: batch[0].mutationID, result: .applied),
            MutationResult(mutationID: batch[1].mutationID, result: .rejected, reason: .schema),
        ])
        let refused = try #require(try rejected.shown().first { $0.entityID == earlier })
        #expect(try rejected.discard(refused) == .dropped)
        // Another device closes the earlier record; the target is out of the trash.
        try pull(item(id, ["title": .string("A")]), recordChange(earlier, id, ["title": .string("B")], resolved: true))
        let later = try pullRecord(id, ["title": .string("C")])
        let second = try #require(try conflicts.shown().first)
        _ = try conflicts.resolve(later, choices: [second.units[0].unit: .submitted], seen: second.seen)
        try answer(.rejected, reason: .schema)

        #expect(try conflicts.shown().first?.state == .refused(.reason(.schema), restored: false))
    }

    @Test func aRestoreFollowedByAWriteOfItsTargetIsNotTheRestoreOfALaterRefusedResolve() throws {
        let id = try cached(["title": .string("A"), "deleted_at": .string("2026-03-01T00:00:00.000Z")])
        try store.db.enqueue(.restore(Restore(mutationID: UUID().uuidString.lowercased(), entity: .item, id: id)), state: .pending)
        try answer(.applied)
        try pull(item(id, ["title": .string("A")]))
        try store.items.patch(EntityRef(entity: .item, id: id), ["body": .string("고친 본문")])
        try answer(.applied)
        let record = try pullRecord(id, ["title": .string("B")])
        let shown = try #require(try conflicts.shown().first)
        _ = try conflicts.resolve(record, choices: [shown.units[0].unit: .submitted], seen: shown.seen)
        try answer(.rejected, reason: .schema)

        #expect(try conflicts.shown().first?.state == .refused(.reason(.schema), restored: false))
    }

    @Test func aResolveTheHubAnsweredConflictShowsTheHubsValueForTheKeyItLost() throws {
        let id = try cached(["title": .string("A"), "body": .string("허브 본문")])
        let record = try pullRecord(id, ["title": .string("보낸 제목"), "body": .string("보낸 본문")])
        let shown = try #require(try conflicts.shown().first)
        let choices = Dictionary(uniqueKeysWithValues: shown.units.map { ($0.unit, Conflicts.Choice.submitted) })
        _ = try conflicts.resolve(record, choices: choices, seen: shown.seen)
        let mutationID = try #require(try store.sync.nextBatch().last).mutationID
        try store.sync.onResults([
            MutationResult(mutationID: mutationID, result: .conflict, appliedFields: ["title"], conflictedFields: ["body"]),
        ])

        let item = try #require(try store.items.items().first { $0.id == id })
        #expect(item.row["title"] == .string("보낸 제목"))
        #expect(item.row["body"] == .string("허브 본문"))
    }

    @Test func aQueuedResolveShowsItsValuesOverTheHubsRowAndALaterEditStartsFromThem() throws {
        let id = try cached(["title": .string("A"), "body": .string("허브 본문")])
        let record = try pullRecord(id, ["body": .string("보낸 본문")])
        let shown = try #require(try conflicts.shown().first)
        _ = try conflicts.resolve(record, choices: [shown.units[0].unit: .submitted], seen: shown.seen)

        let item = try #require(try store.items.items().first { $0.id == id })
        #expect(item.row["body"] == .string("보낸 본문"))
        #expect(item.pending)

        try store.items.patch(EntityRef(entity: .item, id: id), ["body": .string("고친 본문")])
        guard case .patch(let patch)? = try sent().last else {
            Issue.record("no patch went")
            return
        }
        #expect(patch.set == ["body": SetEntry(seen: .textHash(textHash("보낸 본문")), to: .string("고친 본문"))])
    }

    @Test func eachResolveThatQueuedSomethingStartsThePasses() throws {
        let id = try cached(["title": .string("A")])
        let record = try pullRecord(id, ["title": .string("B")])
        let shown = try #require(try conflicts.shown().first)

        _ = try conflicts.resolve(record, choices: [:], seen: shown.seen)
        _ = try conflicts.resolve(record, choices: [:], seen: shown.seen)
        _ = try conflicts.resolve(UUID().uuidString.lowercased(), choices: [:], seen: [:])

        #expect(counter.count == 1)
    }

    @Test func aValueShowsAsAPersonReadsIt() {
        #expect(Conflicts.shownValue(.null) == "(없음)")
        #expect(Conflicts.shownValue(.string("2026-03-02T15:30:00.000Z")) == "2026-03-03 00:30")
        #expect(Conflicts.shownValue(.object(["date": .string("2026-03-02"), "tz": .string("Asia/Seoul")])) == "2026-03-02")
        #expect(Conflicts.shownValue(.string("그냥 글")) == "그냥 글")
        #expect(Conflicts.shownValue(.array([.string("a"), .string("b")])) == "a, b")
        #expect(Conflicts.shownValue(.bool(true)) == "true")
        #expect(Conflicts.shownValue(.integer(3)) == "3")
    }

    // MARK: helpers

    final class Counter: @unchecked Sendable {
        var count = 0
    }

    func cached(_ members: [String: JSONValue]) throws -> String {
        let id = UUID().uuidString.lowercased()
        try pull(item(id, members))
        return id
    }

    func item(_ id: String, _ members: [String: JSONValue]) -> Change {
        rev += 1
        var row: [String: JSONValue] = [
            "id": .string(id), "kind": .string("course"), "schema_version": .integer(1), "title": .string("제목"),
            "fields": .object([:]), "rev": .integer(rev),
        ]
        row.merge(members) { _, given in given }
        return Change(entity: .item, id: id, rev: rev, deleted: false, data: row)
    }

    /// A record of a patch to item id that set each key to its value, from a value another device saw.
    func pullRecord(
        _ id: String, _ to: [String: JSONValue], resolved: Bool = false, record: String = UUID().uuidString.lowercased()
    ) throws -> String {
        try pull(recordChange(record, id, to, resolved: resolved))
        return record
    }

    func recordChange(_ record: String, _ id: String, _ to: [String: JSONValue], resolved: Bool) -> Change {
        rev += 1
        var data: [String: JSONValue] = [
            "id": .string(record), "entity_ref": .string("item:\(id)"), "created_at": .string("2026-03-02T00:00:00.000Z"),
            "submitted_by": .string("6f1e2d3c-4b5a-4968-8776-5e4d3c2b1a09"), "mutation_id": .string(UUID().uuidString.lowercased()),
        ]
        if resolved {
            data["resolved"] = .object(["at": .string("2026-03-02T00:30:00.000Z"), "mutation_id": .string(UUID().uuidString.lowercased())])
        } else {
            data["set"] = .object(to.mapValues { value in
                .object(["from": .string("다른 기기가 본 값"), "to": value])
            })
        }
        return Change(entity: .conflictRecord, id: record, rev: rev, deleted: false, data: data)
    }

    func pull(_ changes: Change..., epoch: String = ConflictsTests.epoch) throws {
        try store.sync.beginPull()
        try store.sync.applyPage(ChangesPage(hubID: Self.hub, epoch: epoch, changes: changes, nextSince: rev, hasMore: false))
    }

    func sent() throws -> [Mutation] {
        try store.sync.nextBatch().map { try WireJSON.decode(Mutation.self, from: Data($0.body.utf8)) }
    }

    func resolve(of mutation: Mutation?) throws -> ResolveConflict {
        guard case .resolveConflict(let resolve)? = mutation else {
            Issue.record("not a resolve: \(String(describing: mutation))")
            throw StoreError.refused("not a resolve")
        }
        return resolve
    }

    func answer(_ outcome: MutationOutcome, reason: RejectReason? = nil) throws {
        let mutationID = try #require(try store.sync.nextBatch().last).mutationID
        try store.sync.onResults([MutationResult(mutationID: mutationID, result: outcome, reason: reason)])
    }
}
