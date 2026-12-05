import Foundation
import Wire

/// POST /v1/pair, the one call made without a token (D23). It is never sent twice: see PairingTransport.
public struct Pairing: Sendable {
    /// A paired Device: hubID is the CampusLife-Hub-Id of the answer, the id every later answer must carry (D3).
    public struct Paired: Sendable, Hashable, CustomStringConvertible {
        public let hubID: String
        public let deviceID: String
        public let token: String

        public var description: String { "Paired(hubID: \(hubID), deviceID: \(deviceID))" }
    }

    /// The Hub refused the secret; retryAfterSeconds is set once failed attempts are rate limited.
    public struct Refused: Error, Sendable, Hashable {
        public let status: Int
        public let error: ErrorBody?
        public let retryAfterSeconds: Int64?
    }

    let transport: any HubTransport

    public init(transport: any HubTransport = PairingTransport()) {
        self.transport = transport
    }

    /// Pairs with the Hub at hubURL, the hub_url of a pairing offer or the address the user typed. expectedHubID is
    /// the offer's hub_id when the QR code gave one; the answer must come from that Hub.
    public func pair(hubURL: URL, request: PairRequest, expectedHubID: String? = nil) throws -> Paired {
        let call = HubRequest(
            method: "POST",
            url: try HubClient.url(hubURL, "v1/pair", []),
            headers: [HubClient.contractHeader: String(contractVersion), "Content-Type": HubClient.json],
            body: try WireJSON.encode(request)
        )
        let response = try HubClient.exchange(call, through: transport, what: "POST /v1/pair")
        let hubID = response.header(HubClient.hubIDHeader) ?? ""
        if let expectedHubID, hubID != expectedHubID {
            throw HubTrouble.otherHub(hubID)
        }
        guard (200..<300).contains(response.status) else {
            throw Refused(
                status: response.status,
                error: try? WireJSON.decode(ErrorBody.self, from: response.body),
                retryAfterSeconds: response.header("Retry-After").flatMap { Int64($0) }
            )
        }
        do {
            let paired = try WireJSON.decode(PairResponse.self, from: response.body)
            return Paired(hubID: hubID, deviceID: paired.deviceID, token: paired.token)
        } catch {
            throw HubTrouble.unreadable("POST /v1/pair: \(error)")
        }
    }
}
