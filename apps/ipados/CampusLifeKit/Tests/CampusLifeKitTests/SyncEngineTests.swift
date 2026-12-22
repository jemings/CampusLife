import Foundation
import Testing
import Wire
#if canImport(Glibc)
import Glibc
#else
import Darwin
#endif

@testable import CampusLifeKit

/// The sync engine against FakeHub, case for case with Android's SyncEngineTest, and the rules of #16's boundary.
struct SyncEngineTests {
    typealias F = StoreFixture

    static let url = URL(string: "http://hub.test/")!
    static let epoch3 = "2f3e4d5c-6b7a-4899-8a1b-d2e3f4a5b6c7"
    static let defg = "defg"

    let store: StoreFixture
    let hub = FakeHub()

    init() throws {
        store = try StoreFixture()
    }

    var sync: SyncStore { store.sync }

    @Test func aFirstPassTakesTheBaseEpochFromGetHubAndSendsItWithTheChangesAndTheMutations() throws {
        _ = try create("자료구조")

        #expect(try engine().run(allowLarge: false) == .synced())
        _ = try engine().run(allowLarge: false)

        #expect(hub.requests.map(\.line) == [
            "GET /v1/hub",
            "POST /v1/mutations",
            "GET /v1/changes",
            "POST /v1/devices/me/status",
            "GET /v1/changes",
            "POST /v1/devices/me/status",
        ])
        for asked in hub.requests {
            #expect(asked.header("CampusLife-Contract") == "1", "\(asked.line)")
            #expect(asked.header("Authorization") == "Bearer \(FakeHub.token)", "\(asked.line)")
            let epoch = ["/v1/changes", "/v1/mutations"].contains(asked.path) ? F.epoch : nil
            #expect(asked.header("CampusLife-Epoch") == epoch, "\(asked.line)")
        }
        #expect(hub.asked("GET", "/v1/changes").map(\.query) == [["since": "0"], ["since": "1"]])
        #expect(try sync.standing() == SyncMeta(hubID: F.hubID, epoch: F.epoch, cursor: 1))
    }

    @Test func aSealedCaptureGoesUpInChunksAndItsCommitComesBackWithThePull() throws {
        let id = try sealedCapture(F.abc, F.nist448)

        #expect(try engine().run(allowLarge: false) == .synced())

        #expect(hub.stored[F.abcSHA] == Data(F.abc.utf8))
        #expect(hub.stored[F.nist448SHA] == Data(F.nist448.utf8))
        #expect(chunksSent(F.abcSHA) == [0])
        #expect(chunksSent(F.nist448SHA) == Array(0...13))
        #expect(try commitState(id) == .settled)
        #expect(try store.db.cached(entity: "capture", id: id) != nil)
        #expect(try store.db.cachedRows(entity: "attachment").count == 2)
        #expect(try sync.uploads().isEmpty)
        let lines = hub.requests.map(\.line)
        let lastFinalize = try #require(lines.lastIndex { $0.hasSuffix("/finalize") })
        #expect(lines.filter { $0 == "POST /v1/mutations" }.count == 1)
        #expect(try #require(lines.firstIndex(of: "POST /v1/mutations")) > lastFinalize)
    }

    @Test func anUploadCutOffMidwayGoesOnFromTheChunksTheHubHas() throws {
        let id = try sealedCapture(F.nist448)
        hub.once({ $0.method == "PUT" && $0.path.hasSuffix("/chunks/5") }, FakeHub.cut)

        #expect(try engine().run(allowLarge: false) == .hubNotReached)
        #expect(try uploads() == [Upload(F.nist448SHA, .uploading)])
        #expect(try commitState(id) == .held)
        hub.requests.removeAll()
        #expect(try engine().run(allowLarge: false) == .synced())

        #expect(hub.asked("POST", "/v1/blobs/uploads").count == 1)
        #expect(chunksSent(F.nist448SHA) == Array(5...13))
        #expect(hub.stored[F.nist448SHA] == Data(F.nist448.utf8))
        #expect(try commitState(id) == .settled)
    }

    @Test func anUploadSessionTheHubDroppedIsOpenedAgain() throws {
        let id = try sealedCapture(F.abc)
        hub.once({ $0.method == "PUT" }) { _ in hub.refusal(404, "not_found") }

        #expect(try engine().run(allowLarge: false) == .synced())

        #expect(hub.asked("POST", "/v1/blobs/uploads").count == 2)
        #expect(chunksSent(F.abcSHA) == [0, 0])
        #expect(try commitState(id) == .settled)
    }

    @Test func aFullHubHoldsTheUploadsBackAndTheOutboxStillGoes() throws {
        hub.storageFull = true
        let id = try sealedCapture(F.abc)
        let course = try create("자료구조")

        #expect(try engine().run(allowLarge: false) == .synced(deferred: true))

        #expect(try uploads() == [Upload(F.abcSHA, .retryWait)])
        #expect(try commitState(id) == .held)
        #expect(hub.row("item", course) != nil)
        #expect(hub.statuses.count == 1)
        #expect(hub.statuses.first?["last_error"] == .string("hub_storage_full"))
        #expect(hub.statuses.first?["pending_upload_count"] == .integer(1))
        hub.storageFull = false
        #expect(try engine().run(allowLarge: false) == .synced())
        #expect(try commitState(id) == .settled)
    }

    @Test func aCopyGoneBeforeItsUploadCountsOnceTheHubHasTheBytesFromAnotherDevice() throws {
        let id = try sealedCapture(F.abc)
        hub.stored[F.abcSHA] = Data(F.abc.utf8)
        try store.deleteBlobFile(F.abcSHA)

        #expect(try engine().run(allowLarge: false) == .synced())

        #expect(blobRequests() == ["POST /v1/blobs/uploads/\(F.abcSHA)/finalize"])
        #expect(try commitState(id) == .settled)
    }

    @Test func aCopyGoneThatTheHubDoesNotHaveLeavesItsCaptureNeedingAttention() throws {
        let id = try sealedCapture(F.abc)
        try store.deleteBlobFile(F.abcSHA)

        #expect(try engine().run(allowLarge: false) == .synced())

        #expect(blobRequests() == ["POST /v1/blobs/uploads/\(F.abcSHA)/finalize"])
        #expect(try commitState(id) == .rejected)
        #expect(try sync.uploads().isEmpty)
        #expect(hub.row("capture", id) == nil)
        #expect(hub.statuses.last?["rejected_mutation_count"] == .integer(1))
    }

    @Test func aHashMismatchOverACopyThatStillHoldsItsBytesSendsThemAgain() throws {
        let id = try sealedCapture(F.abc)
        hub.once({ $0.path.hasSuffix("/finalize") }) { _ in hub.refusal(409, "hash_mismatch") }

        #expect(try engine().run(allowLarge: false) == .synced())

        #expect(try String(contentsOf: store.files.file(F.abcSHA), encoding: .utf8) == F.abc)
        #expect(hub.asked("POST", "/v1/blobs/uploads").count == 2)
        #expect(try commitState(id) == .settled)
    }

    @Test(.enabled(if: getuid() != 0, "root reads a file whatever its mode"))
    func aCopyThatCannotBeReadForNowWaitsAndStays() throws {
        let id = try sealedCapture(F.abc)
        let copy = store.files.file(F.abcSHA).path
        try FileManager.default.setAttributes([.posixPermissions: 0o000], ofItemAtPath: copy)

        #expect(try engine().run(allowLarge: false) == .synced(deferred: true))

        #expect(try uploads() == [Upload(F.abcSHA, .retryWait)])
        #expect(FileManager.default.fileExists(atPath: copy))
        try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: copy)
        #expect(try engine().run(allowLarge: false) == .synced())
        #expect(try commitState(id) == .settled)
    }

    @Test(.enabled(if: getuid() != 0, "root reads a file whatever its mode"))
    func aCopyThatCannotBeHashedAgainAfterAHashMismatchWaitsAndStays() throws {
        let id = try sealedCapture(F.abc)
        let copy = store.files.file(F.abcSHA).path
        hub.once({ $0.path.hasSuffix("/finalize") }) { _ in
            try FileManager.default.setAttributes([.posixPermissions: 0o000], ofItemAtPath: copy)
            return hub.refusal(409, "hash_mismatch")
        }

        #expect(try engine().run(allowLarge: false) == .synced(deferred: true))

        #expect(try uploads() == [Upload(F.abcSHA, .retryWait)])
        #expect(FileManager.default.fileExists(atPath: copy))
        try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: copy)
        #expect(try engine().run(allowLarge: false) == .synced())
        #expect(try commitState(id) == .settled)
    }

    @Test func aBlobOverTheLargeSizeWaitsForANetworkThatIsNotExpensive() throws {
        let id = try sealedCapture(F.nist448)

        #expect(try engine(largeBlobBytes: 55).run(allowLarge: false) == .synced(largeWaiting: true))
        #expect(hub.asked("POST", "/v1/blobs/uploads").isEmpty)
        #expect(try uploads() == [Upload(F.nist448SHA, .waiting)])
        #expect(try commitState(id) == .held)

        #expect(try engine(largeBlobBytes: 55).run(allowLarge: true) == .synced())
        #expect(try commitState(id) == .settled)
    }

    @Test func aBlobOfExactlyTheLargeSizeGoesOverAnyNetwork() throws {
        let id = try sealedCapture(F.nist448)

        #expect(try engine(largeBlobBytes: 56).run(allowLarge: false) == .synced())

        #expect(try commitState(id) == .settled)
    }

    @Test func aBatchTheHubRefusesForOneMutationSetsThatOneAsideAndTheRestGoes() throws {
        let first = try create("A")
        let unreadable = UUID().uuidString.lowercased()
        let unreadableItem = UUID().uuidString.lowercased()
        try store.db.addOutbox(
            mutationID: unreadable, op: "create", entity: "item", entityID: unreadableItem,
            body: #"{"mutation_id":"\#(unreadable)","op":"create","entity":"item","id":"\#(unreadableItem)","#
                + #""data":{"kind":"course","title":"B","fields":{"credits":1E+400}}}"#,
            state: .pending
        )
        let last = try create("C")

        #expect(try engine().run(allowLarge: false) == .synced())

        #expect(hub.row("item", first) != nil)
        #expect(hub.row("item", last) != nil)
        #expect(hub.row("item", unreadableItem) == nil)
        #expect(try store.state(of: unreadable) == .rejected)
        #expect(hub.statuses.count == 1)
        #expect(hub.statuses.first?["rejected_mutation_count"] == .integer(1))
        #expect(hub.statuses.first?["last_error"] == .string("a Mutation the Hub cannot read was set aside: invalid_request"))
        #expect(hub.asked("POST", "/v1/mutations").map(batchSize) == [3, 1, 1, 1])
    }

    @Test func aPushSendsAtMostTwoHundredMutationsABatchAndOneBatchAtATime() throws {
        for index in 0...200 {
            _ = try create("과목 \(index)")
        }

        #expect(try engine().run(allowLarge: false) == .synced())

        #expect(hub.asked("POST", "/v1/mutations").map(batchSize) == [200, 1])
        #expect(try sync.nextBatch().isEmpty)
    }

    @Test func aHubRestoredFromABackupGetsEveryAnsweredMutationAgainAndTheFeedFrom0() throws {
        let kept = try create("A")
        _ = try engine().run(allowLarge: false)
        let backup = hub.backup()
        let lost = try create("B")
        _ = try engine().run(allowLarge: false)
        let cursor = try #require(try sync.standing()).cursor
        hub.restore(backup, epoch: F.epoch2)
        hub.requests.removeAll()

        #expect(try engine().run(allowLarge: false) == .synced())

        #expect(hub.asked("GET", "/v1/changes").map { [$0.header("CampusLife-Epoch"), $0.query["since"]] } == [
            [F.epoch, String(cursor)], [F.epoch2, "0"],
        ])
        let resent = hub.asked("POST", "/v1/mutations")
        #expect(resent.count == 1)
        #expect(resent.first?.header("CampusLife-Epoch") == F.epoch2)
        #expect(try resent.first.map { try itemIDs($0) } == [kept, lost])
        #expect(hub.row("item", lost) != nil)
        #expect(try store.db.cached(entity: "item", id: kept) != nil)
        #expect(try store.db.cached(entity: "item", id: lost) != nil)
        #expect(try sync.standing()?.epoch == F.epoch2)
        #expect(try sync.standing()?.cursor == 2)
        #expect(try store.db.outboxRows(in: [.settled]).count == 2)
    }

    @Test func aHubRestoredFromBeforeACaptureGetsItsBlobsAndItsCommitAgainInOnePass() throws {
        let backup = hub.backup()
        let id = try sealedCapture(F.abc)
        _ = try engine().run(allowLarge: false)
        hub.restore(backup, epoch: F.epoch2)
        hub.requests.removeAll()

        #expect(try engine().run(allowLarge: false) == .synced())

        #expect(hub.stored[F.abcSHA] == Data(F.abc.utf8))
        #expect(hub.asked("POST", "/v1/mutations").count == 2)
        #expect(chunksSent(F.abcSHA) == [0])
        #expect(hub.row("capture", id) != nil)
        #expect(try store.db.cached(entity: "capture", id: id) != nil)
        #expect(try commitState(id) == .settled)
    }

    /// #218 decision 7: the file that is gone from the iPad, as one the Hub purged, does not reach the Hub again.
    @Test func aHubRestoredFromBeforeACaptureGetsItWithoutTheFileThatIsGoneHereInOnePass() throws {
        let backup = hub.backup()
        let id = try sealedCapture(F.abc, F.nist448)
        _ = try engine().run(allowLarge: false)
        try store.deleteBlobFile(F.abcSHA)
        try store.db.removeBlob(sha256: F.abcSHA)
        hub.restore(backup, epoch: F.epoch2)
        hub.requests.removeAll()

        #expect(try engine().run(allowLarge: false) == .synced())

        #expect(Set(hub.stored.keys) == [F.nist448SHA])
        #expect(blobRequests().filter { $0.contains(F.abcSHA) } == [])
        #expect(hub.row("capture", id) != nil)
        #expect(try commitState(id) == .settled)
        #expect(try store.captures.recent().map(\.files) == [1])
        #expect(hub.statuses.last?["rejected_mutation_count"] == .integer(0))
    }

    @Test func aCommitRefusedByAHubRestoredWithoutItsBlobStaysWithTheRejectedWhenAHubRestoredWithItComes() throws {
        let withoutBlob = hub.backup()
        let id = try sealedCapture(F.abc)
        hub.once({ $0.path == "/v1/mutations" }, FakeHub.cut)
        #expect(try engine().run(allowLarge: false) == .hubNotReached)
        let withBlob = hub.backup()
        #expect(try engine().run(allowLarge: false) == .synced())
        try store.deleteBlobFile(F.abcSHA)
        hub.restore(withoutBlob, epoch: F.epoch2)
        #expect(try engine().run(allowLarge: false) == .synced())
        #expect(try commitState(id) == .rejected)
        hub.restore(withBlob, epoch: Self.epoch3)
        hub.requests.removeAll()

        #expect(try engine().run(allowLarge: false) == .synced())

        #expect(hub.row("capture", id) == nil)
        #expect(hub.asked("POST", "/v1/mutations").isEmpty)
        #expect(try commitState(id) == .rejected)
        #expect(hub.statuses.last?["rejected_mutation_count"] == .integer(1))
    }

    /// #114 replaces the boundary's "an epoch change sends the rejected again": they stay for the user to decide.
    @Test func aMutationTheHubRejectedIsNotSentAgainAfterAnEpochChange() throws {
        let course = try create("A")
        let mutationID = try #require(try sync.firstPending())
        hub.once({ $0.path == "/v1/mutations" }) { _ in
            hub.response(200, #"{"results":[{"mutation_id":"\#(mutationID)","result":"rejected","reason":"schema"}]}"#)
        }
        #expect(try engine().run(allowLarge: false) == .synced())
        hub.restore(hub.backup(), epoch: F.epoch2)
        hub.requests.removeAll()

        #expect(try engine().run(allowLarge: false) == .synced())

        #expect(hub.asked("POST", "/v1/mutations").isEmpty)
        #expect(hub.row("item", course) == nil)
        #expect(try store.state(of: mutationID) == .rejected)
        #expect(try sync.standing()?.epoch == F.epoch2)
    }

    @Test func aCommitTheHubKeepsAnsweringRetryThoughItsBlobWentUpIsSetAsideOnTheThirdAnswer() throws {
        let id = try sealedCapture(F.abc)
        for _ in 0..<3 {
            hub.once({ $0.path == "/v1/mutations" }) { request in
                let mutationID = try #require(try mutationIDs(request.body).first)
                return hub.response(
                    200, #"{"results":[{"mutation_id":"\#(mutationID)","result":"retry","missing_blobs":["\#(F.abcSHA)"]}]}"#
                )
            }
        }

        #expect(try engine().run(allowLarge: false) == .synced())
        #expect(try commitState(id) == .held)
        #expect(try engine().run(allowLarge: false) == .synced())

        #expect(hub.asked("POST", "/v1/mutations").count == 3)
        #expect(try commitState(id) == .rejected)
        #expect(hub.statuses.last?["rejected_mutation_count"] == .integer(1))
        #expect(try engine().run(allowLarge: false) == .synced())
        #expect(hub.asked("POST", "/v1/mutations").count == 3)
    }

    @Test func aHubEpochThatIsNotAUUIDIsNotKeptAsTheBaseEpoch() throws {
        hub.epoch = F.epoch.uppercased()
        _ = try create("A")

        #expect(try engine().run(allowLarge: false) == .hubFailed)

        #expect(try sync.standing() == nil)
        #expect(try sync.nextBatch().count == 1)
    }

    @Test func a409WhoseEpochIsNotAUUIDLeavesTheBaseEpochAndTheOutboxAsTheyWere() throws {
        _ = try engine().run(allowLarge: false)
        let course = try create("A")
        hub.once({ $0.path == "/v1/mutations" }) { _ in
            hub.refusal(409, "epoch_changed", ["epoch": .string("not-an-epoch")])
        }

        #expect(try engine().run(allowLarge: false) == .hubFailed)

        #expect(try sync.standing()?.epoch == F.epoch)
        #expect(try store.db.overlay(entity: "item", entityID: course).map(\.state) == [TransferState.pending.column])
        #expect(hub.row("item", course) == nil)
    }

    @Test func aBlobTheHubRefusesWaitsAndTheOtherBlobsTheOutboxAndThePullGoOn() throws {
        let unfinished = try sealedCapture(F.abc)
        let unopened = try sealedCapture(Self.defg)
        let other = try sealedCapture(F.nist448)
        let course = try create("A")
        let defgSHA = FakeHub.digest(Data(Self.defg.utf8))
        hub.once({ $0.path == "/v1/blobs/uploads/\(F.abcSHA)/finalize" }) { _ in hub.refusal(500, "internal_error") }
        hub.once({ $0.path == "/v1/blobs/uploads" && $0.text.contains(defgSHA) }) { _ in
            hub.refusal(400, "invalid_request")
        }

        #expect(try engine().run(allowLarge: false) == .synced(deferred: true))

        #expect(try uploads() == [Upload(F.abcSHA, .retryWait), Upload(defgSHA, .retryWait)])
        #expect(try commitState(unfinished) == .held)
        #expect(try commitState(unopened) == .held)
        #expect(try commitState(other) == .settled)
        #expect(hub.row("item", course) != nil)
        #expect(try store.db.cached(entity: "item", id: course) != nil)
        #expect(hub.statuses.count == 1)
        #expect(hub.statuses.first?["last_error"] == .string("the Hub refused a Blob upload: 400 invalid_request"))
    }

    @Test func aRefusedTokenOnAnUploadStillStopsTheWholePass() throws {
        _ = try engine().run(allowLarge: false)
        _ = try sealedCapture(F.abc)
        hub.refuseToken = "device_revoked"
        hub.requests.removeAll()

        #expect(try engine().run(allowLarge: false) == .revoked)

        #expect(try uploads() == [Upload(F.abcSHA, .waiting)])
        #expect(hub.requests.map(\.line) == ["POST /v1/blobs/uploads"])
        #expect(try sync.standing()?.stopped == "device_revoked")
    }

    @Test func eachOutcomeOnlyTheUserCanMendIsKeptAndTheNextPassAsksTheHubNothing() throws {
        _ = try engine().run(allowLarge: false)
        let stops: [(cause: () -> Void, outcome: SyncOutcome, kept: String)] = [
            ({ hub.refuseToken = "device_revoked" }, .revoked, "device_revoked"),
            (
                { hub.once({ $0.path == "/v1/changes" }) { _ in hub.refusal(400, "contract_too_old") } },
                .contractTooOld, "contract_too_old:\(contractVersion)"
            ),
            (
                { hub.once({ $0.path == "/v1/changes" }) { _ in hub.response(200, "{}", hub: F.otherHubID) } },
                .wrongHub, "wrong_hub"
            ),
        ]

        for stop in stops {
            stop.cause()
            #expect(try engine().run(allowLarge: false) == stop.outcome)
            #expect(try sync.standing()?.stopped == stop.kept)
            hub.refuseToken = nil
            hub.requests.removeAll()
            #expect(try engine().run(allowLarge: false) == stop.outcome)
            #expect(hub.requests.isEmpty, "\(stop.outcome)")
            try sync.resume()
        }

        #expect(try engine().run(allowLarge: false) == .synced())
    }

    @Test func aRefusedTokenIsNotKeptSoTheNextPassAsksTheHubAgain() throws {
        _ = try engine().run(allowLarge: false)

        for code in ["unauthorized", "a_code_added_later"] {
            hub.refuseToken = code
            #expect(try engine().run(allowLarge: false) == .unauthorized, "\(code)")
            #expect(try sync.standing()?.stopped == nil, "\(code)")
            hub.refuseToken = nil
            hub.requests.removeAll()

            #expect(try engine().run(allowLarge: false) == .synced(), "\(code)")

            #expect(!hub.requests.isEmpty, "\(code)")
            #expect(try sync.standing()?.stopped == nil, "\(code)")
        }
    }

    @Test func anAppUpdatedPastTheContractVersionTheHubRefusedAsksTheHubAgain() throws {
        _ = try engine().run(allowLarge: false)
        try sync.stop("contract_too_old:\(contractVersion - 1)")
        hub.requests.removeAll()

        #expect(try engine().run(allowLarge: false) == .synced())

        #expect(!hub.requests.isEmpty)
        #expect(try sync.standing()?.stopped == nil)
    }

    @Test func aStopThisAppDoesNotWriteIsDroppedAndTheHubAskedAgain() throws {
        _ = try engine().run(allowLarge: false)
        for kept in ["a_stop_from_a_later_app", "contract_too_old"] {
            try sync.stop(kept)
            hub.requests.removeAll()

            #expect(try engine().run(allowLarge: false) == .synced(), "\(kept)")

            #expect(!hub.requests.isEmpty, "\(kept)")
            #expect(try sync.standing()?.stopped == nil, "\(kept)")
        }
    }

    @Test func aDormantDeviceKeepsItsOutboxAndAsksTheHubAgainOnItsNextPass() throws {
        _ = try engine().run(allowLarge: false)
        let course = try create("A")
        hub.refuseToken = "device_dormant"
        #expect(try engine().run(allowLarge: false) == .dormant)
        #expect(try sync.standing()?.stopped == nil)
        #expect(try sync.nextBatch().count == 1)
        hub.refuseToken = nil
        hub.requests.removeAll()

        #expect(try engine().run(allowLarge: false) == .synced())

        #expect(!hub.requests.isEmpty)
        #expect(hub.row("item", course) != nil)
    }

    @Test func aHubThatNoLongerTakesThisContractVersionStopsTheSync() throws {
        hub.minContractVersion = 2

        #expect(try engine().run(allowLarge: false) == .contractTooOld)

        #expect(try sync.standing() == nil)
        #expect(hub.requests.map(\.line) == ["GET /v1/hub"])
    }

    @Test func contractTooOldOnAnOperationStopsTheSyncAndLeavesTheOutboxAsItWas() throws {
        let course = try create("A")
        hub.once({ $0.path == "/v1/mutations" }) { _ in hub.refusal(400, "contract_too_old") }

        #expect(try engine().run(allowLarge: false) == .contractTooOld)

        #expect(hub.row("item", course) == nil)
        #expect(try sync.nextBatch().count == 1)
        #expect(try sync.standing()?.stopped == "contract_too_old:\(contractVersion)")
    }

    @Test func aRefusedTokenTellsPairingAgainRevokedAndDormantApart() throws {
        _ = try create("A")
        let outcomes: [(String, SyncOutcome)] = [
            ("unauthorized", .unauthorized),
            ("device_revoked", .revoked),
            ("device_dormant", .dormant),
            ("a_code_added_later", .unauthorized),
        ]

        for (code, outcome) in outcomes {
            hub.refuseToken = code
            #expect(try engine().run(allowLarge: false) == outcome, "\(code)")
        }

        #expect(try sync.nextBatch().count == 1)
        #expect(try sync.standing() == nil)
    }

    @Test func anAnswerFromAnotherHubStopsTheSyncBeforeAnythingIsSent() throws {
        _ = try create("A")
        let other = FakeHub(hubID: F.otherHubID)

        #expect(try engine(other).run(allowLarge: false) == .wrongHub)

        #expect(try sync.standing() == nil)
        #expect(try sync.nextBatch().count == 1)
        #expect(other.requests.map(\.line) == ["GET /v1/hub"])
    }

    @Test func aStoreThatSyncsWithAnotherHubSendsNothingToThisOne() throws {
        try sync.knowHub(hubID: F.otherHubID, epoch: F.epoch)

        #expect(try engine().run(allowLarge: false) == .wrongHub)

        #expect(hub.requests.isEmpty)
        #expect(try sync.standing()?.stopped == "wrong_hub")
    }

    @Test func anAnswerWithoutTheHubsIdIsAHubNotReached() throws {
        hub.once({ $0.path == "/v1/hub" }) { _ in hub.response(502, "Bad Gateway", stamped: false) }

        #expect(try engine().run(allowLarge: false) == .hubNotReached)

        #expect(try sync.standing() == nil)
    }

    @Test func anErrorAnswerWithTheHubsIdIsAHubThatFailed() throws {
        hub.once({ $0.path == "/v1/hub" }) { _ in hub.response(500, "Internal Server Error") }

        #expect(try engine().run(allowLarge: false) == .hubFailed)

        #expect(try sync.standing() == nil)
    }

    @Test func theHeartbeatReportsWhatWaitsOnThisDevice() throws {
        hub.storageFull = true
        _ = try sealedCapture(F.abc)
        let course = try create("A")

        _ = try engine().run(allowLarge: false)

        #expect(hub.statuses.count == 1)
        let status = try #require(hub.statuses.first)
        #expect(status["app_version"] == .string("0.1.0"))
        #expect(status["pending_upload_count"] == .integer(1))
        #expect(status["pending_mutation_count"] == .integer(1))
        #expect(status["rejected_mutation_count"] == .integer(0))
        #expect(status["last_successful_sync_at"] == .string("2026-03-02T01:00:00.123Z"))
        #expect(status["outbox_bytes"] == .integer(3))
        let cached = try #require(try store.db.cached(entity: "item", id: course))
        #expect(status["cache_bytes"] == .integer(Int64(cached.data.utf8.count)))
        #expect(status["retry_after"] == nil)
    }

    @Test func theCacheKeepsEachRowAsTheTextTheHubSent() throws {
        let row = #"{"title":"é \"따옴표\"","id":"\#(Self.rowID)","fields":{"credits":3.0,"big":12345678901234567890},"kind":"course"}"#
        let body = #"{"hub_id":"\#(F.hubID)","epoch":"\#(F.epoch)","changes":[ {"entity":"item","id":"\#(Self.rowID)","rev":7,"#
            + #""data": \#(row) ,"deleted":false},{"entity":"item","id":"\#(Self.goneID)","rev":8,"deleted":true,"data":null}],"#
            + #""next_since":8,"has_more":false}"#
        try sync.knowHub(hubID: F.hubID, epoch: F.epoch)
        try store.db.putCached(CachedRow(entity: "item", id: Self.goneID, rev: 2, data: "{}"))
        hub.once({ $0.path == "/v1/changes" }) { _ in hub.response(200, body) }

        #expect(try engine().run(allowLarge: false) == .synced())

        let cached = try #require(try store.db.cached(entity: "item", id: Self.rowID))
        #expect(cached.rev == 7)
        #expect(Array(cached.data.utf8) == Array(row.utf8))
        #expect(try store.db.cached(entity: "item", id: Self.goneID) == nil)
        #expect(hub.statuses.first?["cache_bytes"] == .integer(Int64(row.utf8.count)))
        #expect(try sync.standing()?.cursor == 8)
    }

    @Test func theCacheKeepsTheBytesOfDecomposedAndAstralText() throws {
        let row = #"{"title":"cafe\#u{301} \#u{1D11E}","id":"\#(Self.rowID)","kind":"course"}"#
        let body = #"{"hub_id":"\#(F.hubID)","epoch":"\#(F.epoch)","changes":[{"entity":"item","id":"\#(Self.rowID)","rev":7,"#
            + #""deleted":false,"data":\#(row)}],"next_since":7,"has_more":false}"#
        try sync.knowHub(hubID: F.hubID, epoch: F.epoch)
        hub.once({ $0.path == "/v1/changes" }) { _ in hub.response(200, body) }

        #expect(try engine().run(allowLarge: false) == .synced())

        let cached = try #require(try store.db.cached(entity: "item", id: Self.rowID))
        #expect(Array(cached.data.utf8) == Array(row.utf8))
    }

    @Test func aPullFollowsHasMoreToTheLastPage() throws {
        let first = UUID().uuidString.lowercased()
        let second = UUID().uuidString.lowercased()
        hub.write("item", first, ["id": .string(first)])
        hub.write("item", second, ["id": .string(second)])
        hub.once({ $0.path == "/v1/changes" }) { _ in
            hub.response(
                200,
                #"{"hub_id":"\#(F.hubID)","epoch":"\#(F.epoch)","changes":[{"entity":"item","id":"\#(first)","rev":1,"#
                    + #""deleted":false,"data":{"id":"\#(first)"}}],"next_since":1,"has_more":true}"#
            )
        }

        #expect(try engine().run(allowLarge: false) == .synced())

        #expect(hub.asked("GET", "/v1/changes").map { $0.query["since"] } == ["0", "1"])
        #expect(try store.db.cached(entity: "item", id: first) != nil)
        #expect(try store.db.cached(entity: "item", id: second) != nil)
        #expect(try sync.standing()?.cursor == 2)
    }

    @Test func aPageThatDoesNotMoveTheCursorIsAHubThatFailed() throws {
        hub.once({ $0.path == "/v1/changes" }) { _ in
            hub.response(200, #"{"hub_id":"\#(F.hubID)","epoch":"\#(F.epoch)","changes":[],"next_since":0,"has_more":true}"#)
        }

        #expect(try engine().run(allowLarge: false) == .hubFailed)

        #expect(hub.asked("GET", "/v1/changes").count == 1)
    }

    @Test func aFinalizeThatFindsChunksMissingSendsOnlyThose() throws {
        let id = try sealedCapture(F.nist448)
        hub.once({ $0.method == "PUT" && $0.path.hasSuffix("/chunks/3") }) { _ in hub.response(204, "") }

        #expect(try engine().run(allowLarge: false) == .synced())

        #expect(chunksSent(F.nist448SHA) == Array(0...13) + [3])
        #expect(hub.asked("POST", "/v1/blobs/uploads").count == 1)
        #expect(hub.asked("POST", "/v1/blobs/uploads/\(F.nist448SHA)/finalize").count == 2)
        #expect(try commitState(id) == .settled)
    }

    @Test func anIncompleteNamingChunksOutsideTheSessionLeavesTheBlobToWait() throws {
        _ = try sealedCapture(F.abc)
        hub.once({ $0.path.hasSuffix("/finalize") }) { _ in
            hub.refusal(409, "incomplete", ["missing_chunks": .array([.integer(7)])])
        }

        #expect(try engine().run(allowLarge: false) == .synced(deferred: true))

        #expect(try uploads() == [Upload(F.abcSHA, .retryWait)])
    }

    @Test func aChunkMismatchHashesTheCopyAgainAndSendsIt() throws {
        let id = try sealedCapture(F.abc)
        hub.once({ $0.method == "PUT" }) { _ in hub.refusal(409, "chunk_mismatch") }

        #expect(try engine().run(allowLarge: false) == .synced())

        #expect(hub.asked("POST", "/v1/blobs/uploads").count == 2)
        #expect(try commitState(id) == .settled)
    }

    @Test func contractTooOldOnABlobUploadStopsTheSyncAndLeavesTheBlobWaiting() throws {
        _ = try engine().run(allowLarge: false)
        _ = try sealedCapture(F.abc)
        hub.once({ $0.path == "/v1/blobs/uploads" }) { _ in hub.refusal(400, "contract_too_old") }

        #expect(try engine().run(allowLarge: false) == .contractTooOld)

        #expect(try uploads() == [Upload(F.abcSHA, .waiting)])
    }

    @Test func afterSettingOneAsideTheRestGoesInFullBatchesAgain() throws {
        _ = try create("A")
        let unreadable = UUID().uuidString.lowercased()
        let unreadableItem = UUID().uuidString.lowercased()
        try store.db.addOutbox(
            mutationID: unreadable, op: "create", entity: "item", entityID: unreadableItem,
            body: #"{"mutation_id":"\#(unreadable)","op":"create","entity":"item","id":"\#(unreadableItem)","#
                + #""data":{"kind":"course","title":"B","fields":{"credits":1E+400}}}"#,
            state: .pending
        )
        for title in ["C", "D", "E"] {
            _ = try create(title)
        }

        #expect(try engine().run(allowLarge: false) == .synced())

        #expect(hub.asked("POST", "/v1/mutations").map(batchSize) == [5, 2, 1, 1, 3])
    }

    @Test(.enabled(if: getuid() != 0, "root deletes whatever the mode"))
    func aCopyThatCannotBeDroppedWaitsAndTheOutboxStillGoes() throws {
        _ = try sealedCapture(F.abc)
        let course = try create("A")
        let copy = store.files.file(F.abcSHA)
        let folder = copy.deletingLastPathComponent().path
        defer { try? FileManager.default.setAttributes([.posixPermissions: 0o700], ofItemAtPath: folder) }
        hub.once({ $0.path.hasSuffix("/finalize") }) { _ in
            try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: copy.path)
            try Data("abd".utf8).write(to: copy)
            try FileManager.default.setAttributes([.posixPermissions: 0o500], ofItemAtPath: folder)
            return hub.refusal(409, "hash_mismatch")
        }

        #expect(try engine().run(allowLarge: false) == .synced(deferred: true))

        #expect(try uploads() == [Upload(F.abcSHA, .retryWait)])
        #expect(hub.row("item", course) != nil)
    }

    @Test func aSessionWhoseChunkIsLargerThanAnyBlobDoesNotStopTheApp() throws {
        _ = try sealedCapture(F.abc)
        hub.once({ $0.path == "/v1/blobs/uploads" }) { _ in
            hub.response(201, #"{"sha256":"\#(F.abcSHA)","size":3,"chunk_size":9223372036854775807,"received":[]}"#)
        }

        _ = try engine().run(allowLarge: false)
    }

    @Test func aFinalizeWaitsLongerForALargerBlob() throws {
        _ = try sealedCapture(F.nist448)

        #expect(try engine().run(allowLarge: false) == .synced())

        for asked in hub.requests {
            let timeout = asked.path.hasSuffix("/finalize") ? HubClient.finalizeTimeout(56) : nil
            #expect(asked.timeout == timeout, "\(asked.line)")
        }
        #expect(HubClient.finalizeTimeout(56) == 30 + 56.0 / 10_000_000)
        #expect(HubClient.finalizeTimeout(1_000_000_000) == 130)
    }

    @Test func passesRunOneAtATimeSoOneBlobsUploadEventsNeverInterleave() throws {
        _ = try sealedCapture(F.abc)
        let entered = DispatchSemaphore(value: 0)
        let release = DispatchSemaphore(value: 0)
        hub.once({ $0.method == "PUT" }) { _ in
            entered.signal()
            _ = release.wait(timeout: .now() + 5)
            return hub.response(204, "")
        }
        let shared = engine()
        let done = DispatchGroup()
        let start: @Sendable (String) -> Void = { name in
            done.enter()
            Thread {
                Thread.current.threadDictionary[FakeHub.threadKey] = name
                _ = try? shared.run(allowLarge: false)
                done.leave()
            }.start()
        }

        start("first")
        #expect(entered.wait(timeout: .now() + 5) == .success)
        start("second")
        Thread.sleep(forTimeInterval: 0.2)
        release.signal()
        #expect(done.wait(timeout: .now() + 10) == .success)

        let threads = hub.requests.map { $0.thread ?? "" }
        let second = try #require(threads.firstIndex(of: "second"))
        #expect(threads[..<second].allSatisfy { $0 == "first" })
        #expect(threads[second...].allSatisfy { $0 == "second" })
    }

    @Test func aSendingThatNeverReachedTheHubDoesNotStartTheRetention() throws {
        _ = try create("A")
        hub.once({ $0.path == "/v1/mutations" }, FakeHub.cut)
        #expect(try engine().run(allowLarge: false) == .hubNotReached)
        try store.clock.advance(days: 61)
        #expect(try engine().run(allowLarge: false) == .synced())

        #expect(try engine().run(allowLarge: false) == .synced())

        #expect(try store.db.outboxRows(in: [.settled]).filter { $0.op == "create" }.count == 1)
    }

    @Test(.timeLimit(.minutes(1)))
    func anAnswerThatMovesNoMutationEndsThePush() throws {
        let course = try create("A")
        hub.once({ $0.path == "/v1/mutations" }) { request in
            let mutationID = try #require(try mutationIDs(request.body).first)
            return hub.response(200, #"{"results":[{"mutation_id":"\#(mutationID)","result":"not_attempted"}]}"#)
        }

        #expect(try engine().run(allowLarge: false) == .synced())

        #expect(hub.row("item", course) == nil)
        #expect(try sync.nextBatch().count == 1)
    }

    static let rowID = "6c5b4a39-2817-4f6e-9d5c-4b3a29180f7e"
    static let goneID = "7d6c5b4a-3928-4a7f-8e6d-5c4b3a291807"

    struct Upload: Equatable, CustomStringConvertible {
        let sha256: String
        let state: TransferState

        init(_ sha256: String, _ state: TransferState) {
            self.sha256 = sha256
            self.state = state
        }

        var description: String { "\(sha256.prefix(8)) \(state)" }
    }

    func engine(_ from: FakeHub? = nil, largeBlobBytes: Int64 = SyncEngine.largeBlobBytes) -> SyncEngine {
        let client = HubClient(base: Self.url, hubID: FakeHub.hubID, token: FakeHub.token, transport: from ?? hub)
        let clock = store.clock
        return SyncEngine(store: sync, hub: client, appVersion: "0.1.0", largeBlobBytes: largeBlobBytes) { clock.now }
    }

    func create(_ title: String) throws -> String {
        try store.items.create(store.course(title))
    }

    func sealedCapture(_ contents: String...) throws -> String {
        let id = try store.captures.open(origin: Origin(type: .camera))
        for content in contents {
            _ = try store.captures.addFile(captureID: id, source: InputStream(data: Data(content.utf8)), file: F.photo)
        }
        try store.captures.seal(captureID: id)
        return id
    }

    func commitState(_ captureID: String) throws -> TransferState? {
        try store.state(of: try store.commitOf(captureID))
    }

    func uploads() throws -> [Upload] {
        try sync.uploads().map { Upload($0.sha256, $0.state) }
    }

    func chunksSent(_ sha256: String) -> [Int64] {
        let prefix = "/v1/blobs/uploads/\(sha256)/chunks/"
        return hub.requests.filter { $0.method == "PUT" && $0.path.hasPrefix(prefix) }.compactMap { Int64($0.path.dropFirst(prefix.count)) }
    }

    func blobRequests() -> [String] {
        hub.requests.filter { $0.path.hasPrefix("/v1/blobs/") }.map(\.line)
    }

    func itemIDs(_ asked: FakeHub.Asked) throws -> [String] {
        guard case .array(let batch)? = try asked.json()["mutations"] else { return [] }
        return batch.compactMap { mutation in
            guard case .object(let members) = mutation, case .string(let id)? = members["id"] else { return nil }
            return id
        }
    }
}

/// Counted in the text, which a batch the Hub cannot read still has.
func batchSize(_ asked: FakeHub.Asked) -> Int {
    asked.text.components(separatedBy: "\"mutation_id\":").count - 1
}

func mutationIDs(_ body: Data?) throws -> [String] {
    let batch = try WireJSON.decode([String: JSONValue].self, from: body ?? Data())
    guard case .array(let mutations)? = batch["mutations"] else { return [] }
    return mutations.compactMap { mutation in
        guard case .object(let members) = mutation, case .string(let id)? = members["mutation_id"] else { return nil }
        return id
    }
}
