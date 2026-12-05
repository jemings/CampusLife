import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// Pairing, the token and the passes that use them, case for case with Android's DeviceLinkTest.
struct DeviceLinkTests {
    typealias R = LinkRig

    static let again = "11111111111111111111111111111111"

    let rig: LinkRig

    init() throws {
        rig = try LinkRig()
    }

    var link: DeviceLink { rig.link }
    var first: FakeHub { rig.first }
    var second: FakeHub { rig.second }
    var schedule: RecordedSchedule { rig.schedule }
    var vault: PairingVault { rig.vault }
    var sync: SyncStore { rig.sync }

    @Test func beforePairingThereIsNothingToSyncOrReissue() throws {
        #expect(link.current() == nil)
        #expect(link.linked() == nil)
        #expect(link.opened() == nil)
        #expect(try link.sync(allowLarge: false) == .notPaired)
        #expect(try link.reissue() == .notPaired)
        #expect(first.requests.isEmpty)
        #expect(schedule.asked == .init())
    }

    @Test func aFirstPairingKeepsTheLinkAndStartsThePasses() throws {
        #expect(try link.pair(hubURL: R.first, secret: FakeHub.secret, expectedHubID: FakeHub.hubID, deviceName: "iPad") == .linked)

        #expect(vault.read() == R.firstRecord)
        #expect(link.linked() == R.firstLinked)
        #expect(link.current() == HubLink(url: R.first, hubID: FakeHub.hubID, token: FakeHub.token))
        #expect(schedule.asked == .init(syncs: 1, periodic: 1))
        let asked = try #require(first.asked("POST", "/v1/pair").first)
        #expect(first.requests.map(\.line) == ["POST /v1/pair"])
        #expect(try asked.json() == [
            "secret": .string(FakeHub.secret), "platform": .string("ipados"), "device_name": .string("iPad"),
            "app_version": .string(R.version),
        ])
    }

    @Test func aPairingWhoseLinkCannotBeKeptNotEvenInANewItemNamesTheDeviceTheHubPairedAndStartsNothing() throws {
        let secrets = MemorySecretStore()
        secrets.writeFailures = MemorySecretStore.always
        let rig = try LinkRig(secrets: secrets)

        let failure = try #require(throws: DeviceLink.NotKept.self) {
            try rig.link.pair(hubURL: R.first, secret: FakeHub.secret, expectedHubID: FakeHub.hubID, deviceName: "iPad")
        }

        #expect(failure.deviceID == FakeHub.deviceID)
        #expect(secrets.removals == 1)
        #expect(rig.link.linked() == nil)
        #expect(rig.schedule.asked == .init())
        #expect(rig.first.asked("POST", "/v1/pair").count == 1)
    }

    @Test func aRefusedPairingIsSentOnceAndKeepsTheLinkThereWas() throws {
        _ = try pairWithFirst()
        first.once({ $0.path == "/v1/pair" }) { _ in first.refusal(401, "unauthorized") }

        #expect(throws: Pairing.Refused.self) {
            try link.pair(hubURL: R.first, secret: FakeHub.secret, expectedHubID: FakeHub.hubID, deviceName: "iPad")
        }

        #expect(first.asked("POST", "/v1/pair").count == 2)
        #expect(vault.read() == R.firstRecord)
        #expect(schedule.asked == .init(syncs: 1, periodic: 1))
    }

    @Test func anAnswerFromAHubOtherThanTheOffersPairsNothing() throws {
        #expect(throws: HubTrouble.otherHub(R.secondHubID)) {
            try link.pair(hubURL: R.second, secret: FakeHub.secret, expectedHubID: FakeHub.hubID, deviceName: "iPad")
        }

        #expect(vault.read() == nil)
        #expect(schedule.asked == .init())
    }

    @Test func pairingAgainWithTheSameHubKeepsTheStoreAsItIsAndStartsTheStoppedPassesAgain() throws {
        _ = try pairWithFirst()
        _ = try rig.store.items.create(rig.store.course("자료구조"))
        #expect(try link.sync(allowLarge: false) == .synced())
        let waiting = try rig.store.items.create(rig.store.course("운영체제"))
        try sync.stop("device_revoked")
        let standing = try #require(try sync.standing())
        let cached = try rig.db.cachedRows(entity: "item")
        let outbox = try rig.everyRow()
        first.token = "fake-token-again"
        first.offered.insert(Self.again)

        #expect(try link.pair(hubURL: R.first, secret: Self.again, expectedHubID: FakeHub.hubID, deviceName: "iPad") == .linked)

        var resumed = standing
        resumed.stopped = nil
        #expect(try sync.standing() == resumed)
        #expect(try rig.db.cachedRows(entity: "item") == cached)
        #expect(try rig.everyRow() == outbox)
        var record = R.firstRecord
        record.token = "fake-token-again"
        #expect(vault.read() == record)
        #expect(schedule.asked == .init(syncs: 2, periodic: 2))
        #expect(try link.sync(allowLarge: false) == .synced())
        #expect(first.row("item", waiting) != nil)
        #expect(try sync.standing()?.epoch == standing.epoch)
    }

    @Test func pairingWithAnotherHubThatTheUserDoesNotConfirmLeavesTheStoreAndTheVaultAsTheyWere() throws {
        let before = try syncedWithFirst()
        let standing = try sync.standing()
        let cached = try rig.db.cachedRows(entity: "item")
        let outbox = try rig.everyRow()

        let paired = try link.pair(hubURL: R.second, secret: FakeHub.secret, expectedHubID: R.secondHubID, deviceName: "iPad")

        guard case .otherHub(let other) = paired else {
            Issue.record("expected another Hub, got \(paired)")
            return
        }
        #expect(other.unsent == 3)
        #expect(vault.read() == R.firstRecord)
        #expect(try sync.standing() == standing)
        #expect(try rig.db.cachedRows(entity: "item") == cached)
        #expect(try rig.everyRow() == outbox)
        #expect(schedule.asked == .init(syncs: 1, periodic: 1))
        #expect(second.requests.map(\.line) == ["POST /v1/pair"])
        #expect(try link.sync(allowLarge: false) == .synced())
        #expect(first.row("capture", before.capture) != nil)
    }

    @Test func aConfirmedMoveToAnotherHubSendsItTheUnsentAndTheRefusedAndForgetsThePreviousHub() throws {
        let before = try syncedWithFirst()
        let paired = try link.pair(hubURL: R.second, secret: FakeHub.secret, expectedHubID: R.secondHubID, deviceName: "iPad")
        guard case .otherHub(let other) = paired else {
            Issue.record("expected another Hub, got \(paired)")
            return
        }

        try link.confirm(other)

        #expect(vault.read() == R.secondRecord)
        #expect(try sync.standing() == nil)
        #expect(try rig.db.cachedRows(entity: "item").isEmpty)
        #expect(try rig.everyRow().map(\.entityID) == [before.refused, before.unsent, before.capture])
        #expect(Set(try rig.everyRow().map(\.state)) == [TransferState.pending.rawValue])
        #expect(schedule.asked == .init(syncs: 2, periodic: 2))

        #expect(try link.sync(allowLarge: false) == .synced())

        let standing = try sync.standing()
        #expect(standing?.hubID == R.secondHubID)
        #expect(standing?.epoch == R.secondEpoch)
        #expect(second.row("item", before.refused) != nil)
        #expect(second.row("item", before.unsent) != nil)
        #expect(second.row("item", before.applied) == nil)
        #expect(try rig.db.cached(entity: "item", id: before.applied) == nil)
        #expect(second.row("capture", before.capture) != nil)
        #expect(Set(second.stored.keys) == [before.sha256])
        let calls = second.requests.map(\.line)
        let firstPush = try #require(calls.firstIndex(of: "POST /v1/mutations"))
        let upload = try #require(calls.firstIndex(of: "POST /v1/blobs/uploads"))
        let lastPush = try #require(calls.lastIndex(of: "POST /v1/mutations"))
        #expect(firstPush < upload)
        #expect(upload < lastPush)
        #expect(try rig.everyRow().first { $0.entityID == before.capture }?.state == TransferState.settled.rawValue)
        #expect(Set(second.requests.dropFirst().compactMap { $0.header("Authorization") }) == ["Bearer \(R.secondToken)"])
    }

    @Test func aDeviceThatLostItsVaultAsksBeforePairingWithAHubOtherThanTheOneTheStoreSyncedWith() throws {
        _ = try syncedWithFirst()
        let standing = try sync.standing()
        let cached = try rig.db.cachedRows(entity: "item")
        let outbox = try rig.everyRow()
        loseVault()

        let paired = try link.pair(hubURL: R.second, secret: FakeHub.secret, expectedHubID: R.secondHubID, deviceName: "iPad")

        guard case .otherHub = paired else {
            Issue.record("expected another Hub, got \(paired)")
            return
        }
        #expect(vault.read() == nil)
        #expect(try sync.standing() == standing)
        #expect(try rig.db.cachedRows(entity: "item") == cached)
        #expect(try rig.everyRow() == outbox)
    }

    @Test func aDeviceThatLostItsVaultAndPairsAgainWithTheSameHubKeepsItsStore() throws {
        _ = try syncedWithFirst()
        let standing = try sync.standing()
        let cached = try rig.db.cachedRows(entity: "item")
        let outbox = try rig.everyRow()
        loseVault()
        first.offered.insert(Self.again)

        #expect(try link.pair(hubURL: R.first, secret: Self.again, expectedHubID: FakeHub.hubID, deviceName: "iPad") == .linked)

        #expect(vault.read() == R.firstRecord)
        #expect(try sync.standing() == standing)
        #expect(try rig.db.cachedRows(entity: "item") == cached)
        #expect(try rig.everyRow() == outbox)
    }

    @Test func aMoveToAnotherHubCutShortBeforeTheStoreChangedIsFinishedByTheNextPass() throws {
        let before = try syncedWithFirst()
        try vault.write(R.secondRecord)

        #expect(try link.sync(allowLarge: false) == .synced())

        #expect(try sync.standing()?.hubID == R.secondHubID)
        #expect(second.row("capture", before.capture) != nil)
        #expect(try rig.db.cached(entity: "item", id: before.applied) == nil)
    }

    @Test func aPassWhoseTokenWasReplacedWhileItRanGoesOnceMoreWithTheLatest() throws {
        _ = try pairWithFirst()
        first.once({ $0.path == "/v1/hub" }) { [vault, first] _ in
            try vault.reissued(used: FakeHub.token, token: "fake-token-9")
            first.token = "fake-token-9"
            return first.refusal(401, "unauthorized")
        }

        #expect(try link.sync(allowLarge: false) == .synced())

        #expect(first.asked("GET", "/v1/hub").map { $0.header("Authorization") } == ["Bearer \(FakeHub.token)", "Bearer fake-token-9"])
        var record = R.firstRecord
        record.token = "fake-token-9"
        #expect(vault.read() == record)
    }

    @Test func theHookAfterAPassRunsOnceAPassEndsWhateverItsOutcome() throws {
        #expect(try link.sync(allowLarge: false) == .notPaired)
        _ = try pairWithFirst()
        _ = try rig.store.items.create(rig.store.course("자료구조"))
        #expect(try link.sync(allowLarge: false) == .synced())
        first.token = "fake-token-elsewhere"
        #expect(try link.sync(allowLarge: false) == .unauthorized)

        #expect(rig.afterPasses == [["자료구조"], ["자료구조"]])
    }

    @Test func aWriteStartsThePassesAgainOnceThereIsALinkAndBeforePairingAsksForNone() throws {
        link.wrote()
        #expect(schedule.asked == .init())

        _ = try pairWithFirst()
        schedule.stopUntilUserActs()
        link.wrote()

        #expect(schedule.asked == .init(stops: 1, syncs: 2, periodic: 2))
    }

    @Test func openingTheAppWithAKeptLinkKeepsThePassesThatRunByThemselves() throws {
        #expect(link.opened() == nil)
        #expect(schedule.asked == .init())

        try vault.write(R.firstRecord)

        #expect(link.opened() == R.firstLinked)
        #expect(schedule.asked == .init(periodic: 1))
    }

    @Test func aRefusedLatestTokenIsUnauthorizedAfterOneTry() throws {
        _ = try pairWithFirst()
        first.token = "fake-token-elsewhere"

        #expect(try link.sync(allowLarge: false) == .unauthorized)

        #expect(first.asked("GET", "/v1/hub").count == 1)
        #expect(vault.read() == R.firstRecord)
    }

    @Test func aReissuedTokenIsUsedFromTheNextPassAndBecomesTheTokenOnceItWorks() throws {
        _ = try pairWithFirst()

        #expect(try link.reissue() == .done)

        #expect(first.asked("POST", "/v1/devices/me/token").map { $0.header("Authorization") } == ["Bearer \(FakeHub.token)"])
        var pending = R.firstRecord
        pending.pendingToken = "fake-token-1"
        #expect(vault.read() == pending)
        #expect(link.current() == HubLink(url: R.first, hubID: FakeHub.hubID, token: "fake-token-1"))
        #expect(schedule.asked == .init(syncs: 2, periodic: 2))
        #expect(try link.sync(allowLarge: false) == .synced())
        #expect(first.asked("GET", "/v1/hub").map { $0.header("Authorization") } == ["Bearer fake-token-1"])
        var settled = R.firstRecord
        settled.token = "fake-token-1"
        #expect(vault.read() == settled)
    }

    @Test func ofTwoReissuesBeforeEitherTokenIsUsedOnlyTheLastTokenIsKept() throws {
        _ = try pairWithFirst()

        _ = try link.reissue()
        _ = try link.reissue()

        #expect(first.asked("POST", "/v1/devices/me/token").map { $0.header("Authorization") } == [
            "Bearer \(FakeHub.token)", "Bearer fake-token-1",
        ])
        var both = R.firstRecord
        both.token = "fake-token-1"
        both.pendingToken = "fake-token-2"
        #expect(vault.read() == both)
        #expect(try link.sync(allowLarge: false) == .synced())
        var settled = R.firstRecord
        settled.token = "fake-token-2"
        #expect(vault.read() == settled)
    }

    @Test func aRefusedReissueKeepsTheLinkThereWas() throws {
        _ = try pairWithFirst()
        first.refuseToken = "device_revoked"

        #expect(try link.reissue() == .refused(status: 401, code: .deviceRevoked))

        #expect(vault.read() == R.firstRecord)
        #expect(schedule.asked == .init(syncs: 1, periodic: 1))
    }

    @Test func aReissueThatGetsNoAnswerThrowsAndKeepsTheLinkThereWas() throws {
        _ = try pairWithFirst()
        first.once({ $0.path == "/v1/devices/me/token" }, FakeHub.cut)

        #expect(throws: HubTrouble.self) { try link.reissue() }

        #expect(vault.read() == R.firstRecord)
        #expect(schedule.asked == .init(syncs: 1, periodic: 1))
    }

    /// What a device that synced with the first Hub holds: one Item settled, one refused, and unsent ones.
    struct WithFirst {
        let applied: String
        let refused: String
        let unsent: String
        let capture: String
        let sha256: String
    }

    func pairWithFirst() throws -> DeviceLink.Paired {
        try link.pair(hubURL: R.first, secret: FakeHub.secret, expectedHubID: FakeHub.hubID, deviceName: "iPad")
    }

    /// The capture's Blob went up to the first Hub, and the connection was cut before its commit went, so the commit
    /// waits as pending for a Blob the first Hub has.
    func syncedWithFirst() throws -> WithFirst {
        _ = try pairWithFirst()
        let applied = try rig.store.items.create(rig.store.course("자료구조"))
        #expect(try link.sync(allowLarge: false) == .synced())
        let refused = try rig.store.items.create(rig.store.course("거절될 과목"))
        let refusedMutation = try #require(try rig.db.overlay(entity: "item", entityID: refused).first).mutationID
        first.once({ $0.path == "/v1/mutations" }) { [first] _ in
            first.response(200, #"{"results":[{"mutation_id":"\#(refusedMutation)","result":"rejected","reason":"schema"}]}"#)
        }
        #expect(try link.sync(allowLarge: false) == .synced())
        let unsent = try rig.store.items.create(rig.store.course("운영체제"))
        let capture = try rig.store.sealedCapture("칠판 사진")
        first.once({ $0.path == "/v1/mutations" }, FakeHub.cut)
        #expect(try link.sync(allowLarge: false) == .hubNotReached)
        #expect(first.stored.count == 1)
        let sha256 = try #require(first.stored.keys.first)
        #expect(try rig.everyRow().first { $0.entityID == capture }?.state == TransferState.pending.rawValue)
        return WithFirst(applied: applied, refused: refused, unsent: unsent, capture: capture, sha256: sha256)
    }

    /// The vault gone, as a Keychain item restored to another device reads: no link, with the store as it was.
    func loseVault() {
        rig.secrets.data = nil
        #expect(vault.read() == nil)
    }
}
