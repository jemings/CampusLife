import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// What the pairing screen shows, case for case with Android's PairingModelTest. The model's work runs where it is
/// started, as Android's test runs it on Dispatchers.Unconfined.
final class PairingModelTests {
    typealias R = LinkRig
    typealias State = PairingModel.State

    let folder: URL
    private(set) var rig: LinkRig
    private(set) var model: PairingModel!
    var time: Int64 = 0

    init() throws {
        folder = FileManager.default.temporaryDirectory.appending(path: "model-\(UUID().uuidString)", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        rig = try LinkRig()
        model = started()
    }

    deinit {
        try? FileManager.default.removeItem(at: folder)
    }

    /// A model as the app makes it when it starts: what it sent before is read from the same file.
    func started() -> PairingModel {
        PairingModel(
            link: rig.link, run: { $0() }, deviceName: "iPad", sent: SentSecrets(file: folder.appending(path: "sent")),
            now: { [unowned self] in time }
        )
    }

    @Test func theKeptLinkIsRead() throws {
        try rig.vault.write(R.firstRecord)

        model.load()

        #expect(model.state == State(linked: R.firstLinked))
    }

    @Test func openingTheAppWithAKeptLinkKeepsThePassesThatRunByThemselves() throws {
        model.load()
        #expect(rig.schedule.asked == .init())

        try rig.vault.write(R.firstRecord)
        model.load()

        #expect(rig.schedule.asked == .init(periodic: 1))
    }

    @Test func aLinkTheVaultCannotReadIsNoLink() throws {
        rig.secrets.readFailure = SecretStoreFailure(operation: "read", status: -25308)

        model.load()

        #expect(model.state == State())
    }

    @Test func anOfferSentBeforeTheAppRestartedIsNotSentAgain() throws {
        model.scanned(R.offer(R.first, FakeHub.hubID))
        let restarted = started()

        restarted.scanned(R.offer(R.first, FakeHub.hubID))
        #expect(restarted.state == State(notice: .secretSent))
        restarted.typed(hubURL: "first.example.invalid", code: FakeHub.secret)
        #expect(restarted.state == State(notice: .secretSent))

        #expect(rig.first.asked("POST", "/v1/pair").count == 1)
        #expect(!rig.first.revoked)
    }

    @Test func aPairingTheHubPutOffWaitsAsLongAsItAskedAndMayThenSendTheSameSecret() throws {
        rig.first.once({ $0.path == "/v1/pair" }) { [rig] _ in Self.putOff(rig.first, 401, "unauthorized", seconds: 90) }

        model.scanned(R.offer(R.first, FakeHub.hubID))
        #expect(model.state == State(notice: .tryLater, retryInMinutes: 2))
        time = 30_000
        model.typed(hubURL: "first.example.invalid", code: FakeHub.secret)
        #expect(model.state == State(notice: .tryLater, retryInMinutes: 1))
        model.scanned(R.offer(R.first, FakeHub.hubID))
        #expect(rig.first.asked("POST", "/v1/pair").count == 1)

        time = 90_000
        model.scanned(R.offer(R.first, FakeHub.hubID))
        #expect(rig.first.asked("POST", "/v1/pair").count == 1)
        model.rescan()
        model.scanned(R.offer(R.first, FakeHub.hubID))

        #expect(rig.first.asked("POST", "/v1/pair").count == 2)
        #expect(model.state == State(linked: R.firstLinked, notice: .paired))
        let restarted = started()
        restarted.typed(hubURL: "first.example.invalid", code: FakeHub.secret)
        #expect(restarted.state.notice == .secretSent)
    }

    @Test func aCodeTheHubPutOffGoesAgainWhenTypedOnceTheWaitIsOver() throws {
        rig.first.once({ $0.path == "/v1/pair" }) { [rig] _ in Self.putOff(rig.first, 401, "unauthorized", seconds: 60) }
        model.typed(hubURL: "first.example.invalid", code: FakeHub.secret)
        time = 60_000

        model.typed(hubURL: "first.example.invalid", code: FakeHub.secret)

        #expect(rig.first.asked("POST", "/v1/pair").count == 2)
        #expect(model.state == State(linked: R.firstLinked, notice: .paired))
    }

    @Test func onlyAnUnauthorized401WithRetryAfterIsAPairingPutOff() throws {
        rig.first.once({ $0.path == "/v1/pair" }) { [rig] _ in Self.putOff(rig.first, 400, "invalid_request", seconds: 60) }

        model.typed(hubURL: "first.example.invalid", code: FakeHub.secret)
        #expect(model.state == State(notice: .refused))
        time = 60_000
        model.rescan()
        model.scanned(R.offer(R.first, FakeHub.hubID))
        model.typed(hubURL: "first.example.invalid", code: FakeHub.secret)

        #expect(model.state == State(notice: .secretSent))
        #expect(rig.first.asked("POST", "/v1/pair").count == 1)
    }

    @Test func anUnauthorizedOtherThan401IsNoPairingPutOff() throws {
        rig.first.once({ $0.path == "/v1/pair" }) { [rig] _ in Self.putOff(rig.first, 429, "unauthorized", seconds: 60) }

        model.typed(hubURL: "first.example.invalid", code: FakeHub.secret)

        #expect(model.state == State(notice: .refused))
        model.typed(hubURL: "first.example.invalid", code: FakeHub.secret)
        #expect(model.state == State(notice: .secretSent))
    }

    @Test func a401WithRetryAfterWhoseCodeIsNotUnauthorizedIsNoPairingPutOff() throws {
        rig.first.once({ $0.path == "/v1/pair" }) { [rig] _ in Self.putOff(rig.first, 401, "invalid_request", seconds: 60) }

        model.typed(hubURL: "first.example.invalid", code: FakeHub.secret)

        #expect(model.state == State(notice: .refused))
        model.typed(hubURL: "first.example.invalid", code: FakeHub.secret)
        #expect(model.state == State(notice: .secretSent))
    }

    @Test func aRetryAfterTooLongToCountIsStillAPutOffAndDoesNotStopTheApp() throws {
        rig.first.once({ $0.path == "/v1/pair" }) { [rig] _ in Self.putOff(rig.first, 401, "unauthorized", "9223372036854775807") }
        time = 1_000

        model.typed(hubURL: "first.example.invalid", code: FakeHub.secret)
        #expect(model.state.notice == .tryLater)
        #expect((model.state.retryInMinutes ?? 0) > 1_000_000_000)
        time = 86_400_000
        model.typed(hubURL: "first.example.invalid", code: FakeHub.secret)

        #expect(model.state.notice == .tryLater)
        #expect(rig.first.asked("POST", "/v1/pair").count == 1)
    }

    @Test func aRetryAfterBelowZeroIsAPutOffAlreadyOver() throws {
        rig.first.once({ $0.path == "/v1/pair" }) { [rig] _ in Self.putOff(rig.first, 401, "unauthorized", "-9223372036854775808") }
        time = 1_000

        model.typed(hubURL: "first.example.invalid", code: FakeHub.secret)
        #expect(model.state == State(notice: .tryLater, retryInMinutes: 1))
        model.typed(hubURL: "first.example.invalid", code: FakeHub.secret)

        #expect(rig.first.asked("POST", "/v1/pair").count == 2)
        #expect(model.state == State(linked: R.firstLinked, notice: .paired))
    }

    @Test func aPairingWhoseLinkCannotBeKeptSaysWhichDeviceTheHubKeepsForNothingAndTheCodeIsSpent() throws {
        rig.secrets.writeFailures = MemorySecretStore.always

        model.scanned(R.offer(R.first, FakeHub.hubID))

        #expect(model.state == State(notice: .pairedNotKept, orphanDevice: String(FakeHub.deviceID.prefix(8))))
        #expect(rig.secrets.removals == 1)
        model.scanned(R.offer(R.first, FakeHub.hubID))
        model.typed(hubURL: "first.example.invalid", code: FakeHub.secret)
        #expect(model.state == State(notice: .secretSent))
        #expect(rig.first.asked("POST", "/v1/pair").count == 1)
    }

    @Test func secretsThatCannotBeKeptFailThePairingBeforeItIsSent() throws {
        try FileManager.default.createDirectory(at: folder.appending(path: "sent"), withIntermediateDirectories: true)
        let model = started()

        model.scanned(R.offer(R.first, FakeHub.hubID))

        #expect(model.state == State(notice: .failed))
        #expect(rig.first.asked("POST", "/v1/pair").isEmpty)
    }

    @Test func aPairingCutOffWhileItWasSentIsNotSentAgainAfterARestart() throws {
        rig.first.once({ $0.path == "/v1/pair" }, FakeHub.cut)
        model.scanned(R.offer(R.first, FakeHub.hubID))
        #expect(model.state == State(notice: .notReached))

        let restarted = started()
        restarted.scanned(R.offer(R.first, FakeHub.hubID))

        #expect(restarted.state == State(notice: .secretSent))
        #expect(rig.first.asked("POST", "/v1/pair").count == 1)
    }

    @Test func anOfferReadAgainWhilePairingOrAfterItIsNotSentAgain() throws {
        let offer = R.offer(R.first, FakeHub.hubID)
        var busyWhileSent: Bool?
        rig.first.once({ $0.path == "/v1/pair" }) { [rig, model] _ in
            busyWhileSent = model?.state.busy
            model?.scanned(offer)
            return rig.first.response(200, #"{"device_id":"\#(FakeHub.deviceID)","token":"\#(FakeHub.token)"}"#)
        }

        model.scanned(offer)
        model.scanned(offer)

        #expect(busyWhileSent == true)
        #expect(rig.first.asked("POST", "/v1/pair").count == 1)
        #expect(model.state == State(linked: R.firstLinked, notice: .paired))
    }

    @Test func aQRCodeOfSomethingElseSaysSoAndSendsNothing() {
        model.scanned("https://example.invalid/menu")

        #expect(model.state == State(notice: .notAnOffer))
        #expect(rig.first.requests.isEmpty)
    }

    @Test func aTypedCodeGoesOnceToTheTypedAddress() throws {
        model.typed(hubURL: "first.example.invalid", code: "0000-0000-0000-0000-0000-0000-0000-0000")
        #expect(model.state == State(linked: R.firstLinked, notice: .paired))

        model.typed(hubURL: "first.example.invalid", code: FakeHub.secret)

        #expect(model.state == State(linked: R.firstLinked, notice: .secretSent))
        #expect(rig.first.asked("POST", "/v1/pair").count == 1)
        #expect(rig.first.requests.first?.header("Authorization") == nil)
    }

    @Test func aTypedCodeOrAddressThatCannotBeOneSaysSoAndSendsNothing() {
        model.typed(hubURL: "first.example.invalid", code: "0000")
        #expect(model.state == State(notice: .badCode))

        model.typed(hubURL: "http://first.example.invalid", code: FakeHub.secret)
        #expect(model.state == State(notice: .badAddress))

        #expect(rig.first.requests.isEmpty)
    }

    @Test func aPairingThatWasRefusedWentUnansweredOrMetAnotherHubSaysSo() {
        rig.first.once({ $0.path == "/v1/pair" }) { [rig] _ in rig.first.refusal(401, "unauthorized") }
        model.scanned(R.offer(R.first, FakeHub.hubID, String(repeating: "1", count: 32)))
        #expect(model.state == State(notice: .refused))

        rig.first.once({ $0.path == "/v1/pair" }, FakeHub.cut)
        model.scanned(R.offer(R.first, FakeHub.hubID, String(repeating: "2", count: 32)))
        #expect(model.state == State(notice: .notReached))

        model.scanned(R.offer(R.first, R.secondHubID, String(repeating: "3", count: 32)))
        #expect(model.state == State(notice: .otherHubAnswered))
    }

    @Test func anAnswerThatIsNotAPairingFailsTheStep() {
        rig.first.once({ $0.path == "/v1/pair" }) { [rig] _ in rig.first.response(200, "{}") }

        model.scanned(R.offer(R.first, FakeHub.hubID))

        #expect(model.state == State(notice: .failed))
    }

    @Test func aPairingWithAnotherHubWaitsForTheUserWhoMayKeepTheHubThereWas() throws {
        try syncedWithFirst()

        model.scanned(R.offer(R.second, R.secondHubID))
        #expect(model.state == State(linked: R.firstLinked, otherHub: 1))
        model.scanned(R.offer(R.second, R.secondHubID, String(repeating: "4", count: 32)))
        model.reissue()
        #expect(rig.second.asked("POST", "/v1/pair").count == 1)
        model.cancelOtherHub()

        #expect(model.state == State(linked: R.firstLinked))
        #expect(rig.vault.read() == R.firstRecord)
        model.confirmOtherHub()
        #expect(rig.vault.read() == R.firstRecord)
    }

    @Test func aPairingWithAnotherHubTheUserConfirmsMovesToIt() throws {
        try syncedWithFirst()

        model.scanned(R.offer(R.second, R.secondHubID))
        model.confirmOtherHub()

        #expect(model.state == State(linked: Linked(hubURL: R.second, hubID: R.secondHubID, deviceID: FakeHub.deviceID), notice: .paired))
        #expect(rig.vault.read()?.hubID == R.secondHubID)
    }

    @Test func movingToAnotherHubWhoseLinkCannotBeKeptNotEvenInANewItemSaysWhichDeviceTheHubKeepsForNothing() throws {
        try syncedWithFirst()
        rig.secrets.writeFailures = MemorySecretStore.always

        model.scanned(R.offer(R.second, R.secondHubID))
        model.confirmOtherHub()

        #expect(model.state.notice == .pairedNotKept)
        #expect(model.state.orphanDevice == String(FakeHub.deviceID.prefix(8)))
        #expect(rig.secrets.removals == 1)
    }

    @Test func aReissueSaysWhetherANewTokenCame() throws {
        try rig.vault.write(R.firstRecord)
        model.load()

        model.reissue()
        #expect(model.state == State(linked: R.firstLinked, notice: .reissued))

        rig.first.once({ $0.path == "/v1/devices/me/token" }, FakeHub.cut)
        model.reissue()
        #expect(model.state == State(linked: R.firstLinked, notice: .reissueNotReached))

        rig.first.refuseToken = "device_revoked"
        model.reissue()
        #expect(model.state == State(linked: R.firstLinked, notice: .reissueRefused))
    }

    @Test func eachStateGoesToTheScreenAsItChanges() throws {
        let seen = Seen()
        model.changed = { seen.add($0) }

        model.typed(hubURL: "first.example.invalid", code: FakeHub.secret)

        #expect(seen.states == [State(busy: true), State(linked: R.firstLinked, notice: .paired)])
    }

    final class Seen: @unchecked Sendable {
        private let lock = NSLock()
        private var kept: [State] = []

        var states: [State] {
            lock.lock()
            defer { lock.unlock() }
            return kept
        }

        func add(_ state: State) {
            lock.lock()
            defer { lock.unlock() }
            kept.append(state)
        }
    }

    func syncedWithFirst() throws {
        _ = try rig.link.pair(hubURL: R.first, secret: FakeHub.secret, expectedHubID: FakeHub.hubID, deviceName: "iPad")
        #expect(try rig.link.sync(allowLarge: false) == .synced())
        _ = try rig.store.items.create(rig.store.course("운영체제"))
        model.load()
    }

    static func putOff(_ hub: FakeHub, _ status: Int, _ code: String, seconds: Int) -> HubResponse {
        putOff(hub, status, code, "\(seconds)")
    }

    static func putOff(_ hub: FakeHub, _ status: Int, _ code: String, _ retryAfter: String) -> HubResponse {
        var refused = hub.refusal(status, code)
        refused.headers["retry-after"] = retryAfter
        return refused
    }
}
