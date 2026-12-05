import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// POST /v1/pair against FakeHub, case for case with Android's PairingTest.
struct PairingTests {
    static let url = URL(string: "http://hub.test/")!

    let hub = FakeHub()

    @Test func aPairSendsTheSecretWithoutATokenAndKeepsTheIdOfTheHubThatAnswered() throws {
        let paired = try Pairing(transport: hub).pair(hubURL: Self.url, request: request(FakeHub.secret), expectedHubID: FakeHub.hubID)

        #expect(paired == Pairing.Paired(hubID: FakeHub.hubID, deviceID: FakeHub.deviceID, token: FakeHub.token))
        #expect(hub.requests.map(\.line) == ["POST /v1/pair"])
        let asked = try #require(hub.requests.first)
        #expect(asked.header("CampusLife-Contract") == "1")
        #expect(asked.header("Authorization") == nil)
        #expect(try asked.json() == [
            "secret": .string(FakeHub.secret), "platform": .string("ipados"), "device_name": .string("iPad"),
            "app_version": .string("0.1.0"),
        ])
    }

    @Test func anAnswerFromAHubOtherThanTheOffersPairsNothing() throws {
        let other = FakeHub(hubID: StoreFixture.otherHubID)

        #expect(throws: HubTrouble.otherHub(StoreFixture.otherHubID)) {
            try Pairing(transport: other).pair(hubURL: Self.url, request: request(FakeHub.secret), expectedHubID: FakeHub.hubID)
        }
    }

    @Test func aRefusedSecretSaysWhenTheHubTakesAnotherTry() throws {
        hub.once({ $0.path == "/v1/pair" }) { _ in
            var refused = hub.refusal(401, "unauthorized")
            refused.headers["retry-after"] = "30"
            return refused
        }

        let refused = try #require(throws: Pairing.Refused.self) {
            try Pairing(transport: hub).pair(hubURL: Self.url, request: request(FakeHub.secret))
        }

        #expect(refused.status == 401)
        #expect(refused.error?.code == .unauthorized)
        #expect(refused.retryAfterSeconds == 30)
    }

    @Test func anAnswerWithoutTheHubsIdIsAHubNotReached() throws {
        hub.once({ $0.path == "/v1/pair" }) { _ in hub.response(502, "Bad Gateway", stamped: false) }

        let trouble = try #require(throws: HubTrouble.self) {
            try Pairing(transport: hub).pair(hubURL: Self.url, request: request(FakeHub.secret))
        }
        guard case .notReached = trouble else {
            Issue.record("expected a Hub not reached, got \(trouble)")
            return
        }
        #expect(hub.requests.count == 1)
    }

    func request(_ secret: String) -> PairRequest {
        PairRequest(secret: secret, platform: .ipados, deviceName: "iPad", appVersion: "0.1.0")
    }
}
