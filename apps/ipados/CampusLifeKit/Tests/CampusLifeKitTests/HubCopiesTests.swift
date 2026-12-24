import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// The copies fetched from the Hub: the most bytes, the room on the volume, the order they go in, and the offline keep
/// (#16 PR7, orchestrator decisions 2026-12-07 and 2026-12-14): the cap and the room cleanup leave a kept copy; the
/// last page's prune takes it once no cached row names its Blob, and the user's clear takes it too.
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
        let total = HubCopies.roomMargin + 999
        let tight = rig.materials(HubCopies(directory: rig.copiesDir, now: { rig.clock.value }, room: { total - rig.bytesHere() }))

        #expect(try tight.open(b) == .unavailable(.noRoom))
        #expect(rig.names() == [a])
    }

    // MARK: offline keep

    @Test func aKeptCopyCountsNotTowardTheMostBytes() throws {
        let (a, b, c) = three()
        let copies = rig.copies(mostBytes: 2_000)
        let materials = rig.materials(copies)
        try copies.keep(a)
        try open(materials, a)
        try open(materials, b)

        try open(materials, c)

        #expect(rig.names() == [a, a + ".keep", b, c])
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

    // MARK: the PDF written on

    @Test func aPDFWrittenOnCountsNotTowardTheMostBytesUntilNoHandwritingNeedsIt() throws {
        let (a, b, c) = three()
        let copies = rig.copies(mostBytes: 1_000)
        let materials = rig.materials(copies)
        try open(materials, a)
        try copies.hold(a)
        try open(materials, b)
        #expect(rig.exists(rig.copy(a)) && rig.exists(rig.copy(b)), "only the other counts")

        copies.hold(only: [])
        try open(materials, c)

        #expect(!rig.exists(rig.copy(a)) && !rig.exists(rig.copy(b)))
    }

    @Test func aPDFWrittenOnDrivesOutNoOtherCopy() throws {
        let (a, b, c) = three()
        let copies = rig.copies(mostBytes: 2_000)
        let materials = rig.materials(copies)
        try open(materials, a)
        try copies.hold(a)
        try open(materials, b)

        try open(materials, c)

        #expect(rig.exists(rig.copy(b)) && rig.exists(rig.copy(c)), "the two others are within the bound")
    }

    @Test func withoutRoomAPDFWrittenOnStaysThoughItIsTheOldest() throws {
        let (a, b, c) = three()
        let rig = rig
        let total = HubCopies.roomMargin + 2_000
        let copies = HubCopies(directory: rig.copiesDir, now: { rig.clock.value }, room: { total - rig.bytesHere() })
        let materials = rig.materials(copies)
        try open(materials, a)
        try copies.hold(a)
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

    @Test func theKeptBlobsAreThoseKeptWhetherOrNotTheirCopyIsHere() throws {
        let (a, b, c) = three()
        let copies = rig.copies()
        let materials = rig.materials(copies)
        try copies.keep(a)
        try open(materials, a)
        try copies.keep(b)
        try open(materials, c)

        #expect(copies.keptBlobs() == [a, b])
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

    func attachmentRow(_ sha256: String, id: String = "00000000-0000-4000-8000-000000000021") -> Change {
        Change(
            entity: .attachment, id: id, rev: 1, deleted: false,
            data: [
                "id": .string(id), "capture_id": .string("00000000-0000-4000-8000-000000000011"),
                "blob_sha256": .string(sha256), "role": .string("file"), "cloud_policy": .string("local_only"),
            ]
        )
    }

    /// A purge reaches a kept copy too (orchestrator decision 2026-12-14): once no cached row names its Blob, the last
    /// page drops the copy and the keep.
    @Test func aWholePullDropsAKeptCopyNoCachedRowNamesAndItsKeep() throws {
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

        #expect(try FileManager.default.contentsOfDirectory(atPath: copies.directory.path).isEmpty)
        #expect(!copies.isKept(a))
    }

    @Test func aWholePullLeavesAKeptCopyACachedRowStillNames() throws {
        let store = try StoreFixture()
        let (a, b, _) = three()
        let copies = store.copies
        let materials = rig.materials(copies)
        try copies.keep(a)
        _ = try materials.open(a)
        _ = try materials.open(b)
        let sync = store.sync
        try sync.knowHub(hubID: StoreFixture.hubID, epoch: StoreFixture.epoch)

        try sync.applyPage(store.lastPage(cursor: 1, [attachmentRow(a)]))

        #expect(Set(try FileManager.default.contentsOfDirectory(atPath: copies.directory.path)) == [a, a + ".keep"])
        #expect(copies.isKept(a))
    }

    @Test func aWholePullLeavesTheCopyOfACachedArtifactsBody() throws {
        let store = try StoreFixture()
        let (a, b, _) = three()
        let copies = store.copies
        let materials = rig.materials(copies)
        _ = try materials.open(a)
        _ = try materials.open(b)
        let sync = store.sync
        try sync.knowHub(hubID: StoreFixture.hubID, epoch: StoreFixture.epoch)
        let rendition = Change(
            entity: .artifact, id: "00000000-0000-4000-8000-000000000031", rev: 1, deleted: false,
            data: [
                "id": .string("00000000-0000-4000-8000-000000000031"), "artifact_type": .string("rendition"),
                "subject_ref": .string("blob:" + String(repeating: "1", count: 64)), "content_blob": .string(a),
                "created_at": .string("2026-03-02T00:00:00.000Z"),
            ]
        )

        try sync.applyPage(store.lastPage(cursor: 1, [rendition]))

        #expect(Set(try FileManager.default.contentsOfDirectory(atPath: copies.directory.path)) == [a])
    }

    @Test func aCachedRowThisBuildCannotReadKeepsTheCopiesItNames() throws {
        let store = try StoreFixture()
        let (a, b, c) = three()
        let copies = store.copies
        let materials = rig.materials(copies)
        _ = try materials.open(a)
        _ = try materials.open(b)
        _ = try materials.open(c)
        let sync = store.sync
        try sync.knowHub(hubID: StoreFixture.hubID, epoch: StoreFixture.epoch)
        let attachment = Change(
            entity: .attachment, id: "00000000-0000-4000-8000-000000000022", rev: 1, deleted: false,
            data: ["id": .string("00000000-0000-4000-8000-000000000022"), "blob_sha256": .string(a), "role": .integer(7)]
        )
        let artifact = Change(
            entity: .artifact, id: "00000000-0000-4000-8000-000000000032", rev: 1, deleted: false,
            data: ["id": .string("00000000-0000-4000-8000-000000000032"), "content_blob": .integer(1), "made_from": .array([.string(b)])]
        )

        try sync.applyPage(store.lastPage(cursor: 1, [attachment, artifact]))

        #expect(Set(try FileManager.default.contentsOfDirectory(atPath: copies.directory.path)) == [a, b])
    }

    /// The cache cannot be read: the Blobs named come from rows no longer there.
    func breakTheCache(_ store: StoreFixture) throws {
        try store.db.connection.execute(script: "DROP TABLE entity_cache")
    }

    @Test func aLastPageWhoseNamedBlobsCannotBeReadIsNotWritten() throws {
        let store = try StoreFixture()
        let (a, _, _) = three()
        _ = try rig.materials(store.copies).open(a)
        let sync = store.sync
        try sync.knowHub(hubID: StoreFixture.hubID, epoch: StoreFixture.epoch)
        try breakTheCache(store)

        #expect(throws: (any Error).self) { try sync.applyPage(store.lastPage(cursor: 4)) }

        #expect(try sync.standing()?.cursor == 0)
        #expect(Set(try FileManager.default.contentsOfDirectory(atPath: store.copies.directory.path)) == [a])
    }

    /// As Android's prune: with no copy here, nothing is read for it.
    @Test func aLastPageWithNoCopyHereReadsNoNames() throws {
        let store = try StoreFixture()
        let sync = store.sync
        try sync.knowHub(hubID: StoreFixture.hubID, epoch: StoreFixture.epoch)
        try breakTheCache(store)

        try sync.applyPage(store.lastPage(cursor: 4))

        #expect(try sync.standing()?.cursor == 4)
    }

    @Test func aCopiesFolderThatCannotBeListedDoesNotFailTheLastPage() throws {
        let store = try StoreFixture()
        let copies = store.copies
        try? FileManager.default.removeItem(at: copies.directory)
        try Data("not a folder".utf8).write(to: copies.directory)
        let sync = store.sync
        try sync.knowHub(hubID: StoreFixture.hubID, epoch: StoreFixture.epoch)

        try sync.applyPage(store.lastPage(cursor: 4))

        #expect(try sync.standing()?.cursor == 4)
    }

    // MARK: fetches of two Blobs at once

    /// The Hub sends sha256's body 64 bytes a read and waits before read number at until release is signalled.
    func held(_ sha256: String, at: Int) throws -> (started: DispatchSemaphore, release: DispatchSemaphore) {
        let bytes = try #require(rig.hub.stored[sha256])
        let head = rig.head(length: bytes.count)
        let started = DispatchSemaphore(value: 0)
        let release = DispatchSemaphore(value: 0)
        rig.hub.onceStreamed({ $0.path == "/v1/blobs/\(sha256)" }) { _ in
            (head, Paced(bytes, each: 64) { read in
                if read == at {
                    started.signal()
                    release.wait()
                }
            })
        }
        return (started, release)
    }

    /// Opens sha256 on a thread of its own; the semaphore is signalled at its end.
    func openAside(_ materials: MaterialFiles, _ sha256: String) -> (Box<MaterialFiles.Opened?>, DispatchSemaphore) {
        let end = Box<MaterialFiles.Opened?>(nil)
        let done = DispatchSemaphore(value: 0)
        Thread {
            end.value = try? materials.open(sha256)
            done.signal()
        }.start()
        return (end, done)
    }

    @Test func twoFetchesAtOnceStillLeaveTheMarginFree() throws {
        let (a, b, _) = three()
        let rig = rig
        let total = HubCopies.roomMargin + 1_500
        let materials = rig.materials(HubCopies(directory: rig.copiesDir, now: { rig.clock.value }, room: { total - rig.bytesHere() }))
        let (started, release) = try held(a, at: 0)
        let (firstEnd, firstDone) = openAside(materials, a)
        guard started.wait(timeout: .now() + 30) == .success else {
            Issue.record("the first open never asked the Hub")
            return
        }

        #expect(try materials.open(b) == .unavailable(.noRoom))

        release.signal()
        #expect(firstDone.wait(timeout: .now() + 30) == .success)
        #expect(firstEnd.value == .ready(rig.copy(a)))
    }

    @Test func theBytesAnotherOpenAlreadyWroteCountOnceTowardTheRoom() throws {
        let (a, b, _) = three()
        let rig = rig
        let total = HubCopies.roomMargin + 2_000
        let materials = rig.materials(HubCopies(directory: rig.copiesDir, now: { rig.clock.value }, room: { total - rig.bytesHere() }))
        let (started, release) = try held(a, at: 2)
        let (firstEnd, firstDone) = openAside(materials, a)
        guard started.wait(timeout: .now() + 30) == .success else {
            Issue.record("the first open never asked the Hub")
            return
        }

        #expect(try materials.open(b) == .ready(rig.copy(b)))

        release.signal()
        #expect(firstDone.wait(timeout: .now() + 30) == .success)
        #expect(firstEnd.value == .ready(rig.copy(a)))
    }

    @Test func trimmingPastTheMostBytesLeavesThePartAnotherOpenIsWriting() throws {
        let (a, b, _) = three()
        let materials = rig.materials(rig.copies(mostBytes: 1_000))
        let (started, release) = try held(a, at: 2)
        let (firstEnd, firstDone) = openAside(materials, a)
        guard started.wait(timeout: .now() + 30) == .success else {
            Issue.record("the first open never asked the Hub")
            return
        }

        rig.advance()
        #expect(try materials.open(b) == .ready(rig.copy(b)))

        release.signal()
        #expect(firstDone.wait(timeout: .now() + 30) == .success)
        #expect(firstEnd.value == .ready(rig.copy(a)))
    }

    @Test func withoutRoomThePartAnotherOpenIsWritingStaysThoughDroppingItWouldSeemToMakeRoom() throws {
        let (a, b, _) = three()
        let rig = rig
        let total = HubCopies.roomMargin + 1_950
        let materials = rig.materials(HubCopies(directory: rig.copiesDir, now: { rig.clock.value }, room: { total - rig.bytesHere() }))
        let (started, release) = try held(a, at: 2)
        let (firstEnd, firstDone) = openAside(materials, a)
        guard started.wait(timeout: .now() + 30) == .success else {
            Issue.record("the first open never asked the Hub")
            return
        }

        #expect(try materials.open(b) == .unavailable(.noRoom))
        #expect(rig.size(rig.part(a)) == 128)

        release.signal()
        #expect(firstDone.wait(timeout: .now() + 30) == .success)
        #expect(firstEnd.value == .ready(rig.copy(a)))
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

        materials.copies.clear()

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
