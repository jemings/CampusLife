import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// Each write that queued a Mutation starts the passes (wrote), and only such a write.
final class WriteHookTests {
    final class Counter: @unchecked Sendable {
        var count = 0
    }

    let store: StoreFixture
    let counter: Counter
    let items: UserData

    init() throws {
        let store = try StoreFixture(clock: "2026-03-02T01:00:00.000Z")
        try store.sync.knowHub(hubID: StoreFixture.hubID, epoch: StoreFixture.epoch)
        self.store = store
        let box = Counter()
        counter = box
        items = UserData(db: store.db, wrote: { box.count += 1 })
    }

    @Test func aCreateAPatchAndADeleteEachStartThePasses() throws {
        let id = try items.create(store.course("A"))
        try items.patch(EntityRef(entity: .item, id: id), ["title": .string("B")])
        try items.delete(EntityRef(entity: .item, id: id))

        #expect(counter.count == 3)
    }

    @Test func aPatchThatChangesNothingQueuesNothingAndStartsNoPass() throws {
        let id = try items.create(store.course("A"))

        try items.patch(EntityRef(entity: .item, id: id), ["title": .string("A")])

        #expect(counter.count == 1)
        #expect(try store.sync.nextBatch().count == 1)
    }

    @Test func aNewNoteSavedAgainQueuesNothingAndStartsNoPass() throws {
        let notes = Notes(data: items)
        let new = NewNote(title: "트리 정리", body: "")

        _ = try notes.create(new)
        _ = try notes.create(new)

        #expect(counter.count == 1)
        #expect(try store.sync.nextBatch().count == 1)
    }

    /// #117 decision 7: a repeat's Items are queued in one transaction, all or none, and the passes start once.
    @Test func itemsCreatedTogetherAreQueuedInOrderWithIdsOfTheirOwnAndStartThePassesOnce() throws {
        let made = (1...3).map { ItemData(kind: .event, title: "스터디 \($0)", fields: [:]) }
        let seed = "0b9f3c52-6c1e-4a7d-9a53-2f1f6f0f7a11"

        try items.createAll(made, from: seed)

        let creates: [CreateItem] = try store.db.outboxRows(in: [.pending]).sorted { $0.seq < $1.seq }.compactMap { row in
            if case .createItem(let create) = try WireJSON.decode(Mutation.self, from: Data(row.body.utf8)) { create } else { nil }
        }
        #expect(creates.map(\.data) == made)
        // What the Hub's item_form.derived(seed, "item", index) makes.
        #expect(creates.map(\.id) == ["4a788930-fcd2-4821-b639-81a90889b707", "08da89a3-d99c-495e-bd48-d2148fecc790", "2171d3de-3784-444f-9624-99755b497d02"])
        let ids = creates.flatMap { [$0.id, $0.mutationID] }
        #expect(Set(ids).count == 6)
        #expect(ids.allSatisfy { $0.wholeMatch(of: #/[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}/#) != nil })
        #expect(counter.count == 1)
    }

    @Test func itemsCreatedTogetherAgainQueueNothingAndStartNoPass() throws {
        let made = (1...3).map { ItemData(kind: .event, title: "스터디 \($0)", fields: [:]) }
        let seed = UUID().uuidString.lowercased()
        #expect(try items.hasMade(made, from: seed) == nil)

        try items.createAll(made, from: seed)
        try items.createAll(made, from: seed)
        try items.createAll([], from: UUID().uuidString.lowercased())

        #expect(try items.hasMade(made, from: seed) == true)
        #expect(counter.count == 1)
        #expect(try store.sync.nextBatch().count == 3)

        // One more, one fewer, and one changed.
        let other = ItemData(kind: .event, title: "스터디", fields: [:])
        for list in [made + [other], made.dropLast(), [other] + made.dropFirst(), made.dropLast() + [other]] {
            #expect(throws: ItemCreate.Refusal.made) { try self.items.createAll(list, from: seed) }
        }
        #expect(counter.count == 1)
        #expect(try store.sync.nextBatch().count == 3)
    }

    @Test func oneRefusedAmongItemsCreatedTogetherQueuesNoneAndStartsNoPass() throws {
        #expect(throws: StoreError.self) {
            try self.items.createAll([self.store.course("A"), self.store.course("")], from: UUID().uuidString.lowercased())
        }

        #expect(counter.count == 0)
        #expect(try store.sync.nextBatch().isEmpty)
        #expect(try items.items().isEmpty)
    }

    @Test func aRefusedWriteStartsNoPass() throws {
        #expect(throws: StoreError.self) { try self.items.create(self.store.course("")) }
        #expect(throws: StoreError.self) {
            try self.items.patch(EntityRef(entity: .item, id: UUID().uuidString.lowercased()), ["title": .string("B")])
        }

        #expect(counter.count == 0)
    }
}
