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

    @Test func aRefusedWriteStartsNoPass() throws {
        #expect(throws: StoreError.self) { try self.items.create(self.store.course("")) }
        #expect(throws: StoreError.self) {
            try self.items.patch(EntityRef(entity: .item, id: UUID().uuidString.lowercased()), ["title": .string("B")])
        }

        #expect(counter.count == 0)
    }
}
