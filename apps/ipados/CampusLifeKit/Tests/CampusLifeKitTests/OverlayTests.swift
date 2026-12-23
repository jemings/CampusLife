import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// What is shown: the Hub's last rows with this device's unfinished Mutations laid over them, case for case with
/// Android's UserDataTest.
final class OverlayTests {
    static let hub = "c56a4180-65aa-42ec-a945-5fd21dec0538"
    static let epoch = "e4eaaaf2-d142-41ff-9e1f-2b3c4d5e6f70"
    static let record = "9d8e7f6a-5b4c-4d3e-8f2a-1b0c9d8e7f6a"

    let store: StoreFixture
    var rev: Int64 = 0

    init() throws {
        store = try StoreFixture(clock: "2026-03-02T01:00:00.000Z")
        try store.sync.knowHub(hubID: Self.hub, epoch: Self.epoch)
    }

    var items: UserData { store.items }
    var sync: SyncStore { store.sync }

    @Test func aCreatedItemShowsAtOncePendingAndGoesOutAsACreate() throws {
        let data = ItemData(kind: .course, title: "자료구조", fields: ["room": .string("공학관 301")])
        let id = try items.create(data)

        let shown = try #require(try items.items().first)
        #expect(try items.items().count == 1)
        #expect(shown.id == id)
        #expect(shown.title == "자료구조")
        #expect(shown.pending)
        #expect(shown.fields == ["room": .string("공학관 301")])
        guard case .createItem(let create) = try #require(try sent().first) else {
            Issue.record("not a create")
            return
        }
        #expect(create.id == id)
        #expect(create.data == data)
    }

    @Test func anAppliedCreateShowsUntilThePullThatBringsTheHubsRow() throws {
        let id = try items.create(store.course("자료구조"))
        try answer(.applied)

        #expect(try shown() == [Pair("자료구조", false)])

        try pull(item(id, title: "자료구조 1분반"))

        #expect(try shown() == [Pair("자료구조 1분반", false)])
    }

    @Test func anAppliedPatchShowsUntilTheNextPullFinishesThenTheHubsRowShows() throws {
        let id = try cached(title: "A")
        try items.patch(ref(id), ["title": .string("B")])
        try answer(.applied)

        try sync.beginPull()
        try sync.applyPage(page([item(id, title: "C")], hasMore: true))
        #expect(try title(of: id) == "B")

        try sync.applyPage(page([], hasMore: false))
        #expect(try title(of: id) == "C")
    }

    @Test func aPatchAppliedAfterAPullBeganStaysShownThroughThatPullAndLeavesWithTheNext() throws {
        let id = try cached(title: "A")
        try sync.beginPull()
        try items.patch(ref(id), ["title": .string("B")])
        try answer(.applied)

        try sync.applyPage(page([], hasMore: false))
        #expect(try title(of: id) == "B")

        try pull()
        #expect(try title(of: id) == "A")
    }

    @Test func aPullCutShortByACrashFinishesWithTheNextOne() throws {
        let id = try cached(title: "A")
        try items.patch(ref(id), ["title": .string("B")])
        try answer(.applied)
        try sync.beginPull()
        try sync.applyPage(page([item(id, title: "C")], hasMore: true))

        try store.reopen()

        #expect(try title(of: id) == "B")
        try pull()
        #expect(try title(of: id) == "C")
    }

    @Test func aConflictTakesThePatchOffAtOnceAndTheHubsRowShows() throws {
        let id = try cached(title: "A")
        try items.patch(ref(id), ["title": .string("B")])
        let mutationID = try #require(try sync.nextBatch().first).mutationID

        try sync.onResults([
            MutationResult(
                mutationID: mutationID, result: .conflict, appliedFields: [], conflictedFields: ["title"],
                conflictRecordIDs: [Self.record]
            ),
        ])

        #expect(try shown() == [Pair("A", false)])
        #expect(try sent().isEmpty)
    }

    @Test func aConflictKeepsTheKeysTheHubWroteUntilTheNextPullAndShowsTheHubsRowForTheRest() throws {
        let id = try cached(title: "A", fields: ["room": .string("1")])
        try items.patch(ref(id), ["title": .string("B"), "fields.room": .string("2")])
        let mutationID = try #require(try sync.nextBatch().first).mutationID

        try sync.onResults([
            MutationResult(
                mutationID: mutationID, result: .conflict, appliedFields: ["title"], conflictedFields: ["fields.room"]
            ),
        ])

        let partly = try #require(try items.items().first)
        #expect(partly.title == "B")
        #expect(partly.fields == ["room": .string("1")])
        #expect(!partly.pending)

        try items.patch(ref(id), ["title": .string("C")])
        guard case .patch(let patch) = try #require(try sent().first) else {
            Issue.record("not a patch")
            return
        }
        #expect(patch.set == ["title": SetEntry(seen: .value(.string("B")), to: .string("C"))])
        try answer(.applied)

        try pull(item(id, title: "D", fields: ["room": .string("3")]))

        let pulled = try #require(try items.items().first)
        #expect(pulled.title == "D")
        #expect(pulled.fields == ["room": .string("3")])
    }

    @Test func aRejectedPatchComesOffWhatIsShown() throws {
        let id = try cached(title: "A")
        try items.patch(ref(id), ["title": .string("B")])

        try answer(.rejected, reason: .owner)

        #expect(try title(of: id) == "A")
        #expect(try sent().isEmpty)
    }

    @Test func aPatchSendsWhatWasShownAsFrom() throws {
        let id = try cached(title: "A", fields: ["room": .string("301")])

        try items.patch(
            ref(id), ["title": .string("B"), "fields.room": .null, "fields.instructor": .string("김교수")]
        )

        guard case .patch(let patch) = try #require(try sent().first) else {
            Issue.record("not a patch")
            return
        }
        #expect(patch.entity == .item)
        #expect(patch.id == id)
        #expect(
            patch.set == [
                "title": SetEntry(seen: .value(.string("A")), to: .string("B")),
                "fields.room": SetEntry(seen: .value(.string("301")), to: .null),
                "fields.instructor": SetEntry(seen: .value(.null), to: .string("김교수")),
            ]
        )
        #expect(try items.items().first?.fields == ["instructor": .string("김교수")])
    }

    @Test func anEditOfACardKeepsTheBlockItNames() throws {
        let id = UUID().uuidString.lowercased()
        let fields: [String: JSONValue] = [
            "forked_from_artifact": .string("0f8fad5b-d9cb-469f-a165-70867728950e"),
            "forked_from_block": .string(String(repeating: "ab", count: 32)),
        ]
        var card = item(id, title: "스택은?", fields: fields)
        card.data?["kind"] = .string("flashcard")
        try pull(card)

        try items.patch(ref(id), ["title": .string("큐는?")])

        guard case .patch(let patch) = try #require(try sent().first) else {
            Issue.record("not a patch")
            return
        }
        #expect(Set(patch.set.keys) == ["title"])
        #expect(try items.items().map(\.title) == ["큐는?"])
        #expect(try items.items().first?.fields == fields)
    }

    @Test func aSeenValueGoesOutAsFromInPlaceOfWhatIsShown() throws {
        let id = try cached(title: "A")

        try items.patch(ref(id), ["title": .string("C")], seen: ["title": .string("B")])

        guard case .patch(let patch) = try #require(try sent().first) else {
            Issue.record("not a patch")
            return
        }
        #expect(patch.set == ["title": SetEntry(seen: .value(.string("B")), to: .string("C"))])
    }

    @Test func aPatchMadeBeforeTheOneBeforeItIsAnsweredComparesWithThatOne() throws {
        let id = try cached(title: "A")
        try items.patch(ref(id), ["title": .string("B")])
        try items.patch(ref(id), ["title": .string("C")])

        let entries = try sent().compactMap { mutation -> SetEntry? in
            guard case .patch(let patch) = mutation else { return nil }
            return patch.set["title"]
        }
        #expect(
            entries == [
                SetEntry(seen: .value(.string("A")), to: .string("B")),
                SetEntry(seen: .value(.string("B")), to: .string("C")),
            ]
        )
        #expect(try title(of: id) == "C")
    }

    @Test func bodyGoesOutAsTheHashOfTheTextShownAndNullWhenThereWasNone() throws {
        let withBody = try cached(title: "A", body: "abc")
        let withoutBody = try cached(title: "Z")

        try items.patch(ref(withBody), ["body": .string("abcd")])
        try items.patch(ref(withoutBody), ["body": .string("new")])

        let seen = try sent().compactMap { mutation -> SetEntry.Seen? in
            guard case .patch(let patch) = mutation else { return nil }
            return patch.set["body"]?.seen
        }
        #expect(seen == [.textHash(StoreFixture.abcSHA), .textHash(nil)])
    }

    @Test func aValueAlreadyShownIsNotSentAgain() throws {
        let id = try cached(title: "A")

        try items.patch(ref(id), ["title": .string("A")])

        #expect(try sent().isEmpty)
        #expect(try items.items().first?.pending == false)
    }

    @Test func textGoesOutNFC() throws {
        let decomposed = "자료구조".decomposedStringWithCanonicalMapping
        #expect(decomposed.unicodeScalars.count != "자료구조".unicodeScalars.count)
        let id = try cached(title: "A")

        _ = try items.create(ItemData(kind: .note, title: decomposed, fields: ["topic": .string(decomposed)]))
        try items.patch(ref(id), ["title": .string(decomposed)])

        let mutations = try sent()
        #expect(mutations.count == 2)
        guard case .createItem(let create) = mutations.first, case .patch(let patch) = mutations.last else {
            Issue.record("not a create and a patch")
            return
        }
        #expect(create.data.title.unicodeScalars.elementsEqual("자료구조".unicodeScalars))
        guard case .string(let topic)? = create.data.fields["topic"] else {
            Issue.record("no topic")
            return
        }
        #expect(topic.unicodeScalars.elementsEqual("자료구조".unicodeScalars))
        guard case .string(let to)? = patch.set["title"]?.to else {
            Issue.record("no title")
            return
        }
        #expect(to.unicodeScalars.elementsEqual("자료구조".unicodeScalars))
    }

    @Test func aDeletedItemLeavesAtOnceAndAnItemTheHubSoftDeletedIsNotShown() throws {
        let id = try cached(title: "A")
        _ = try cached(title: "B", deletedAt: "2026-03-01T09:00:00Z")

        try items.delete(ref(id))

        #expect(try items.items().isEmpty)
        let mutationID = try #require(try sync.nextBatch().first).mutationID
        #expect(try sent() == [.delete(Delete(mutationID: mutationID, entity: .item, id: id))])
    }

    @Test func whatIsNotShownCannotBePatchedOrDeleted() throws {
        let missing = ref("4b7e3f0a-2c1d-4e5f-8a9b-0c1d2e3f4a5b")

        #expect(throws: StoreError.self) { try self.items.patch(missing, ["title": .string("B")]) }
        #expect(throws: StoreError.self) { try self.items.delete(missing) }
        #expect(try sent().isEmpty)
    }

    @Test func aKeyThatIsNoSetKeyOrASeenValueForAKeyNotSetIsRefused() throws {
        let id = try cached(title: "A")

        for key in ["fields", "Title", "fields.", "fields.room.x", "1title"] {
            #expect(throws: StoreError.self, "\(key)") { try self.items.patch(self.ref(id), [key: .string("B")]) }
        }
        #expect(throws: StoreError.self) {
            try self.items.patch(self.ref(id), ["title": .string("B")], seen: ["body": .null])
        }
        #expect(try sent().isEmpty)
    }

    @Test func theFeedKeepsTheRowsOfEntitiesThisVersionDoesNotReadRemovesTombstonesAndMovesTheCursor() throws {
        let id = try cached(title: "A")
        let record: [String: JSONValue] = ["id": .string(Self.record), "note": .number(2.5)]

        try sync.beginPull()
        try sync.applyPage(
            ChangesPage(
                hubID: Self.hub, epoch: Self.epoch,
                changes: [
                    Change(entity: EntityName(rawValue: "conflict_record"), id: Self.record, rev: 41, deleted: false, data: record),
                    Change(entity: .item, id: id, rev: 42, deleted: true),
                ],
                nextSince: 42, hasMore: false
            )
        )

        #expect(try items.items().isEmpty)
        #expect(try sync.standing()?.cursor == 42)
        let kept = try #require(try store.db.cached(entity: "conflict_record", id: Self.record))
        #expect(kept.rev == 41)
        #expect(try WireJSON.decode([String: JSONValue].self, from: Data(kept.data.utf8)) == record)
    }

    @Test func aValueTheHubCannotReadAsJSONIsRefusedAndNothingGoesOut() throws {
        let id = try cached(title: "A")
        for number in [Double.nan, .infinity, -.infinity] {
            #expect(throws: StoreError.self, "\(number)") {
                try self.items.patch(self.ref(id), ["fields.credits": .number(number)])
            }
            #expect(throws: StoreError.self, "\(number)") {
                try self.items.create(ItemData(kind: .course, title: "B", fields: ["credits": .number(number)]))
            }
        }
        #expect(try sent().isEmpty)
    }

    @Test func anItemWithNoTitleIsRefused() throws {
        #expect(throws: StoreError.self) { try self.items.create(self.store.course("")) }
        #expect(try sent().isEmpty)
    }

    @Test func aPageBeforeTheHubIsKnownIsRefused() throws {
        let fresh = try StoreFixture()

        #expect(throws: StoreError.self) { try fresh.sync.applyPage(self.page([], hasMore: false)) }
    }

    @Test func itemsListsTheHubsRowsThenTheOnesMadeHere() throws {
        let hubs = try cached(title: "A")
        let made = try items.create(store.course("B"))
        try items.patch(ref(hubs), ["title": .string("C")])

        #expect(try items.items().map(\.id) == [hubs, made])
        #expect(try items.items().map(\.title) == ["C", "B"])
    }

    // MARK: helpers

    struct Pair: Equatable {
        let title: String?
        let pending: Bool

        init(_ title: String?, _ pending: Bool) {
            self.title = title
            self.pending = pending
        }
    }

    func ref(_ id: String) -> EntityRef {
        EntityRef(entity: .item, id: id)
    }

    func shown() throws -> [Pair] {
        try items.items().map { Pair($0.title, $0.pending) }
    }

    func title(of id: String) throws -> String? {
        try items.items().first { $0.id == id }?.title
    }

    func sent() throws -> [Mutation] {
        try sync.nextBatch().map { try WireJSON.decode(Mutation.self, from: Data($0.body.utf8)) }
    }

    func answer(_ outcome: MutationOutcome, reason: RejectReason? = nil) throws {
        let mutationID = try #require(try sync.nextBatch().last).mutationID
        try sync.onResults([MutationResult(mutationID: mutationID, result: outcome, reason: reason)])
    }

    func cached(
        title: String, body: String? = nil, fields: [String: JSONValue] = [:], deletedAt: String? = nil
    ) throws -> String {
        let id = UUID().uuidString.lowercased()
        try pull(item(id, title: title, body: body, fields: fields, deletedAt: deletedAt))
        return id
    }

    func item(
        _ id: String, title: String, body: String? = nil, fields: [String: JSONValue] = [:], deletedAt: String? = nil
    ) -> Change {
        rev += 1
        var row: [String: JSONValue] = [
            "id": .string(id), "kind": .string("course"), "schema_version": .integer(1), "title": .string(title),
            "fields": .object(fields), "rev": .integer(rev),
        ]
        if let body { row["body"] = .string(body) }
        if let deletedAt { row["deleted_at"] = .string(deletedAt) }
        return Change(entity: .item, id: id, rev: rev, deleted: false, data: row)
    }

    func page(_ changes: [Change], hasMore: Bool) -> ChangesPage {
        ChangesPage(hubID: Self.hub, epoch: Self.epoch, changes: changes, nextSince: rev, hasMore: hasMore)
    }

    func pull(_ changes: Change...) throws {
        try sync.beginPull()
        try sync.applyPage(page(changes, hasMore: false))
    }
}
