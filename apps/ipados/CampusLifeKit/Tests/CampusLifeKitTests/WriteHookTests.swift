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
        let first = UUID().uuidString.lowercased()

        try items.createAll(made, first: first)

        let creates: [CreateItem] = try store.db.outboxRows(in: [.pending]).sorted { $0.seq < $1.seq }.compactMap { row in
            if case .createItem(let create) = try WireJSON.decode(Mutation.self, from: Data(row.body.utf8)) { create } else { nil }
        }
        #expect(creates.map(\.data) == made)
        #expect(creates.first?.mutationID == first)
        let ids = creates.flatMap { [$0.id, $0.mutationID] }
        #expect(Set(ids).count == 6)
        #expect(ids.allSatisfy { $0.wholeMatch(of: #/[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}/#) != nil })
        #expect(counter.count == 1)
    }

    @Test func itemsCreatedTogetherAgainQueueNothingAndStartNoPass() throws {
        let made = (1...3).map { ItemData(kind: .event, title: "스터디 \($0)", fields: [:]) }
        let first = UUID().uuidString.lowercased()
        #expect(try !items.holds(mutation: first))

        try items.createAll(made, first: first)
        try items.createAll(made, first: first)
        try items.createAll([], first: UUID().uuidString.lowercased())

        #expect(try items.holds(mutation: first))
        #expect(counter.count == 1)
        #expect(try store.sync.nextBatch().count == 3)
    }

    @Test func oneRefusedAmongItemsCreatedTogetherQueuesNoneAndStartsNoPass() throws {
        #expect(throws: StoreError.self) {
            try self.items.createAll([self.store.course("A"), self.store.course("")], first: UUID().uuidString.lowercased())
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
