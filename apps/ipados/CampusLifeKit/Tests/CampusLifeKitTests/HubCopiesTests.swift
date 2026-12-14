import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// The copies fetched from the Hub: the most bytes, the room on the volume, the order they go in, and the offline keep
/// (#16 PR7, orchestrator decision 2026-12-07): automatic cleanup leaves a kept copy; the user's clear takes it too.
struct HubCopiesTests {
    let rig: MaterialRig

    init() throws {
        rig = try MaterialRig()
    }

    /// Three Blobs of 1,000 bytes on the Hub.
    func three() -> (String, String, String) {
        (rig.stored("가", size: 1_000), rig.stored("나", size: 1_000), rig.stored("다", size: 1_000))
    }

    func open(_ materials: MaterialFiles, _ sha256: String) throws {
        rig.advance()
        #expect(try materials.open(sha256) == .ready(rig.copy(sha256)))
    }

    // MARK: the most bytes, oldest first

    @Test func pastTheMostBytesTheCopiesOpenedLongestAgoGoAndTheOneOpeningStays() throws {
        let (a, b, c) = three()
        let materials = rig.materials(rig.copies(mostBytes: 2_000))
        try open(materials, a)
        try open(materials, b)
        try open(materials, a)

        try open(materials, c)

        #expect(rig.names() == [a, c])
    }

    @Test func aCopyLargerThanTheMostBytesStillOpensAlone() throws {
        let (a, b, _) = three()
        let materials = rig.materials(rig.copies(mostBytes: 500))
        try open(materials, a)

        try open(materials, b)

        #expect(rig.names() == [b])
    }

    // MARK: the room on the volume

    @Test func withoutRoomTheCopiesOpenedLongestAgoGoFirstAndTheFetchGoesOnOnceThereIsRoom() throws {
        let (a, b, c) = three()
        let materials = rig.materials()
        try open(materials, a)
        try open(materials, b)
        let rig = rig
        let total = HubCopies.roomMargin + 2_000
        let roomy = rig.materials(HubCopies(directory: rig.copiesDir, now: { rig.clock.value }, room: { total - rig.bytesHere() }))

        try open(roomy, c)

        #expect(rig.names() == [b, c])
    }

    @Test func whenDroppingEveryOtherCopyWouldStillLeaveTooLittleRoomNoneIsDropped() throws {
        let (a, b, _) = three()
        try open(rig.materials(), a)
        let rig = rig
        let total = HubCopies.roomMargin + 1_999
        let tight = rig.materials(HubCopies(directory: rig.copiesDir, now: { rig.clock.value }, room: { total - rig.bytesHere() }))

        #expect(try tight.open(b) == .unavailable(.noRoom))
        #expect(rig.names() == [a])
    }

    // MARK: offline keep

    @Test func aKeptCopyCountsNotTowardTheMostBytesAndStaysWhenTheOthersGo() throws {
        let (a, b, c) = three()
        let copies = rig.copies(mostBytes: 1_000)
        let materials = rig.materials(copies)
        try copies.keep(a)
        try open(materials, a)
        try open(materials, b)

        try open(materials, c)

        #expect(rig.exists(rig.copy(a)))
        #expect(!rig.exists(rig.copy(b)))
        #expect(rig.exists(rig.copy(c)))
        #expect(copies.isKept(a))
    }

    @Test func withoutRoomAKeptCopyStaysAndTheFetchHasNoRoomWhenOnlyItCouldMakeRoom() throws {
        let (a, b, _) = three()
        let rig = rig
        let total = HubCopies.roomMargin + 1_999
        let copies = HubCopies(directory: rig.copiesDir, now: { rig.clock.value }, room: { total - rig.bytesHere() })
        try copies.keep(a)
        try open(rig.materials(copies), a)

        #expect(try rig.materials(copies).open(b) == .unavailable(.noRoom))
        #expect(rig.exists(rig.copy(a)))
    }

    @Test func withoutRoomTheCopyThatIsNotKeptGoesThoughTheKeptOneIsOlder() throws {
        let (a, b, c) = three()
        let rig = rig
        let total = HubCopies.roomMargin + 2_000
        let copies = HubCopies(directory: rig.copiesDir, now: { rig.clock.value }, room: { total - rig.bytesHere() })
        let materials = rig.materials(copies)
        try copies.keep(a)
        try open(materials, a)
        try open(materials, b)

        try open(materials, c)

        #expect(rig.exists(rig.copy(a)))
        #expect(!rig.exists(rig.copy(b)))
    }

    @Test func aKeepOutlivesARestart() throws {
        let (a, _, _) = three()
        try rig.copies().keep(a)

        #expect(rig.copies().isKept(a))
    }

    @Test func aCopyNoLongerKeptGoesAsAnyOtherDoes() throws {
        let (a, b, _) = three()
        let copies = rig.copies(mostBytes: 1_000)
        let materials = rig.materials(copies)
        try copies.keep(a)
        try open(materials, a)
        try copies.unkeep(a)

        try open(materials, b)

        #expect(rig.names() == [b])
        #expect(!copies.isKept(a))
    }

    @Test func aWholePullLeavesAKeptCopyThatNoCachedRowNamesAnymore() throws {
        let store = try StoreFixture()
        let (a, b, _) = three()
        let copies = store.copies
        let materials = rig.materials(copies)
        try copies.keep(a)
        #expect(try materials.open(a) == .ready(copies.directory.appending(path: a)))
        #expect(try materials.open(b) == .ready(copies.directory.appending(path: b)))
        let sync = store.sync
        try sync.knowHub(hubID: StoreFixture.hubID, epoch: StoreFixture.epoch)

        try sync.applyPage(store.lastPage(cursor: 1))

        #expect(Set(try FileManager.default.contentsOfDirectory(atPath: copies.directory.path)).filter { !$0.hasSuffix(".keep") } == [a])
        #expect(copies.isKept(a))
    }

    // MARK: the user's clear and another Hub

    @Test func clearingDropsEveryCopyAndPartTheKeptOnesTooAndTheirKeep() throws {
        let (a, b, c) = three()
        let copies = rig.copies()
        let materials = rig.materials(copies)
        try copies.keep(a)
        try open(materials, a)
        try open(materials, b)
        try Data("반".utf8).write(to: rig.part(c))

        materials.clear()

        #expect(rig.names().isEmpty)
        #expect(!copies.isKept(a))
        #expect(copies.clears == 1)
    }

    @Test func movingToAnotherHubEmptiesTheCopiesTheKeptOnesToo() throws {
        let store = try StoreFixture()
        let (a, b, _) = three()
        let copies = store.copies
        let materials = rig.materials(copies)
        try copies.keep(a)
        _ = try materials.open(a)
        _ = try materials.open(b)
        let sync = store.sync

        try sync.changeHub()

        #expect(try FileManager.default.contentsOfDirectory(atPath: copies.directory.path).isEmpty)
        #expect(!copies.isKept(a))
    }

    @Test func anEpochChangeLeavesEveryCopy() throws {
        let store = try StoreFixture()
        let (a, b, _) = three()
        let copies = store.copies
        let materials = rig.materials(copies)
        _ = try materials.open(a)
        _ = try materials.open(b)
        let sync = store.sync
        try sync.knowHub(hubID: StoreFixture.hubID, epoch: StoreFixture.epoch)

        try sync.epochChanged(StoreFixture.epoch2)

        #expect(Set(try FileManager.default.contentsOfDirectory(atPath: copies.directory.path)) == [a, b])
    }

    @Test func aPageWithMoreToComeLeavesEveryCopyAndTheLastPageDropsThoseNoRowNames() throws {
        let store = try StoreFixture()
        let (a, b, _) = three()
        let copies = store.copies
        let materials = rig.materials(copies)
        _ = try materials.open(a)
        _ = try materials.open(b)
        let sync = store.sync
        try sync.knowHub(hubID: StoreFixture.hubID, epoch: StoreFixture.epoch)
        let attachment = Change(
            entity: .attachment, id: "00000000-0000-4000-8000-000000000021", rev: 1, deleted: false,
            data: [
                "id": .string("00000000-0000-4000-8000-000000000021"), "capture_id": .string("00000000-0000-4000-8000-000000000011"),
                "blob_sha256": .string(a), "role": .string("file"), "cloud_policy": .string("local_only"),
            ]
        )

        try sync.applyPage(ChangesPage(hubID: StoreFixture.hubID, epoch: StoreFixture.epoch, changes: [attachment], nextSince: 1, hasMore: true))
        #expect(Set(try FileManager.default.contentsOfDirectory(atPath: copies.directory.path)) == [a, b])

        try sync.applyPage(store.lastPage(cursor: 2))
        #expect(Set(try FileManager.default.contentsOfDirectory(atPath: copies.directory.path)) == [a])
    }
}
