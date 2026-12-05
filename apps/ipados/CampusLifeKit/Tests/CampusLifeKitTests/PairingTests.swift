import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// POST /v1/pair against FakeHub, case for case with Android's PairingTest, and over a real connection: the pair is
/// never sent twice (D23).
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

    @Test func nothingThatCarriesATokenOrSecretNamesItWhenPrinted() throws {
        let values: [Any] = [
            Pairing.Paired(hubID: FakeHub.hubID, deviceID: FakeHub.deviceID, token: "fake-token-1"),
            PairingOffer(hubURL: "https://hub.example.invalid", hubID: FakeHub.hubID, secret: "fake-secret-1"),
            request("fake-secret-2"),
            try WireJSON.decode(PairResponse.self, from: Data(#"{"device_id":"\#(FakeHub.deviceID)","token":"fake-token-2"}"#.utf8)),
            HubRequest(method: "GET", url: Self.url, headers: ["Authorization": "Bearer fake-token-3"]),
        ]

        for value in values {
            for printed in ["\(value)", String(reflecting: value)] {
                #expect(!printed.contains("fake-token") && !printed.contains("fake-secret"), "\(printed)")
            }
        }
        #expect("\(values[0])".contains(FakeHub.deviceID))
        #expect("\(values[4])".contains("Authorization"))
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

    @Test func aPairingGoesThroughAPairingTransportUnlessOneIsGiven() {
        #expect(Pairing().transport is PairingTransport)
    }

    @Test func eachPairGoesOnAConnectionOfItsOwn() throws {
        let server = try LoopbackServer { _ in Self.paired }
        let pairing = Pairing()

        _ = try pairing.pair(hubURL: server.url, request: request(Self.first))
        _ = try pairing.pair(hubURL: server.url, request: request(Self.second))

        #expect(try server.requests.map(Self.secret) == [Self.first, Self.second])
        #expect(server.connections == 2)
    }

    /// The second pair goes where a connection the Hub kept open would carry it, and the Hub takes it and closes the
    /// connection with no answer, as a Hub that went down after it paired the Device does.
    @Test func aPairWhoseAnswerIsLostIsSentOnce() throws {
        let server = try LoopbackServer { number in number == 0 ? Self.paired : .cut }
        let pairing = Pairing()
        _ = try pairing.pair(hubURL: server.url, request: request(Self.first))

        let trouble = try #require(throws: HubTrouble.self) {
            try pairing.pair(hubURL: server.url, request: request(Self.second))
        }

        guard case .notReached = trouble else {
            Issue.record("expected a Hub not reached, got \(trouble)")
            return
        }
        #expect(try server.requests.map(Self.secret) == [Self.first, Self.second])
    }

    static let first = "11111111111111111111111111111111"
    static let second = "22222222222222222222222222222222"
    static let paired = LoopbackServer.Reply.answer(
        status: 200,
        headers: ["CampusLife-Hub-Id": FakeHub.hubID, "Content-Type": "application/json"],
        body: #"{"device_id":"\#(FakeHub.deviceID)","token":"\#(FakeHub.token)"}"#
    )

    static func secret(_ body: String) throws -> String? {
        guard case .object(let members) = try WireJSON.decode(JSONValue.self, from: Data(body.utf8)),
            case .string(let secret)? = members["secret"]
        else {
            return nil
        }
        return secret
    }

    func request(_ secret: String) -> PairRequest {
        PairRequest(secret: secret, platform: .ipados, deviceName: "iPad", appVersion: "0.1.0")
    }
}
