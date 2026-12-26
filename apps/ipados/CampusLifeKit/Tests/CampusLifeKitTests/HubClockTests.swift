import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// Whether this iPad's clock is so far past the Hub's that a recall made now would be refused (#66 decision 6, D41), case for
/// case with Android's HubClockTest.
final class HubClockTests {
    final class Hands: @unchecked Sendable {
        var device: Instant
        var elapsedMs: Int64 = 5000

        init(_ device: Instant) { self.device = device }
    }

    static let hour: Int64 = 3_600_000
    static let date = "Wed, 04 Mar 2026 01:00:00 GMT"

    let now: Instant
    let hands: Hands
    let clock: HubClock
    let hub = FakeHub()
    let client: HubClient

    init() throws {
        now = try Instant(parsing: "2026-03-04T01:00:00.000Z")
        let hands = Hands(now)
        self.hands = hands
        let clock = HubClock(now: { hands.device }, elapsedMs: { hands.elapsedMs })
        self.clock = clock
        client = HubClient(base: LinkRig.first, hubID: FakeHub.hubID, token: FakeHub.token, transport: hub, heard: { clock.hear($0) })
    }

    @Test func aDayAheadIsTakenAsTheHubTakesItAndAnyMoreIsNot() throws {
        clock.hear(now)
        try setDevice(24 * Self.hour)
        #expect(!clock.isDeviceAhead)

        try setDevice(24 * Self.hour + 1)
        #expect(clock.isDeviceAhead)

        try setDevice(-400 * 24 * Self.hour)
        #expect(!clock.isDeviceAhead, "a clock behind is refused by no rule")
    }

    @Test func theHubsClockGoesOnAsTimeDoesWhateverThisIPadsIsSetTo() throws {
        clock.hear(now)
        hands.elapsedMs += 3 * 24 * Self.hour
        try setDevice(3 * 24 * Self.hour)
        #expect(!clock.isDeviceAhead)

        try setDevice(5 * 24 * Self.hour)
        #expect(clock.isDeviceAhead)
    }

    @Test func anyAnswerOfTheHubTellsItsClockARefusalTooAndOneWithoutADateTellsNothing() throws {
        try setDevice(2 * 24 * Self.hour)
        _ = try client.hub()
        #expect(clock.heard == nil)
        #expect(!clock.isDeviceAhead)

        answers(401, date: Self.date)
        guard case .refused = try client.hub() else {
            Issue.record("the refusal was not read as one")
            return
        }

        #expect(clock.heard == HubClock.Heard(at: now, elapsedMs: hands.elapsedMs))
        #expect(clock.isDeviceAhead)
    }

    @Test func theAnswerABlobComesInTellsItToo() throws {
        hub.stored[StoreFixture.abcSHA] = Data(StoreFixture.abc.utf8)
        let bytes = hub.blob(StoreFixture.abcSHA, range: nil)
        hub.once({ _ in true }) { _ in HubResponse(status: 200, headers: bytes.headers.merging(["Date": Self.date]) { own, _ in own }, body: bytes.body) }

        _ = try client.blob(sha256: StoreFixture.abcSHA, from: 0) { _ in }

        #expect(clock.heard?.at == now)
    }

    @Test func anAnswerThatIsNotOfThePairedHubTellsNothing() {
        for from in [nil, StoreFixture.otherHubID] {
            answers(200, date: Self.date, from: from)
            #expect(throws: HubTrouble.self) { try client.hub() }
        }

        #expect(clock.heard == nil)
    }

    /// It may have come while the app did not run.
    @Test func anAnswerABackgroundTaskBroughtTellsNothing() throws {
        _ = try client.judge(HubResponse(status: 204, headers: [HubClient.hubIDHeader: FakeHub.hubID, "Date": Self.date]))

        #expect(clock.heard == nil)
    }

    @Test func aDateThatDoesNotReadTellsNothing() throws {
        answers(401, date: "어제")
        _ = try client.hub()

        #expect(clock.heard == nil)
    }

    private func answers(_ status: Int, date: String, from: String? = FakeHub.hubID) {
        var headers = ["Date": date, "Content-Type": "application/json"]
        headers[HubClient.hubIDHeader] = from
        hub.once({ _ in true }) { [headers] _ in HubResponse(status: status, headers: headers, body: Data("{}".utf8)) }
    }

    private func setDevice(_ milliseconds: Int64) throws {
        hands.device = try Instant(millisecondsSinceEpoch: now.millisecondsSinceEpoch + milliseconds)
    }
}
