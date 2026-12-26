import Foundation
import Wire

/// What the Hub answered to one call: the operation's value, or the error it refused with.
public enum Answer<Value> {
    case ok(Value)
    case refused(Refusal)
}

extension Answer: Sendable where Value: Sendable {}

/// An error answer of the paired Hub. error is nil when the body is not a common/error.
public struct Refusal: Sendable, Hashable {
    public let status: Int
    public let error: ErrorBody?

    public init(status: Int, error: ErrorBody?) {
        self.status = status
        self.error = error
    }

    public var code: ErrorCode? { error?.code }
}

/// A call that brought back no answer of the paired Hub.
public enum HubTrouble: Error, Sendable, Hashable {
    /// No connection, or an answer without CampusLife-Hub-Id, such as the 502 tailscale serve sends while the Hub is
    /// down.
    case notReached(String)
    /// The answer came from a Hub other than the one this device paired with (D3).
    case otherHub(String)
    /// A success whose body is not what the operation returns.
    case unreadable(String)
}

/// What GET /v1/blobs/{sha256} sends: body, the Blob's bytes from start on, of a Blob of size bytes in all. A read of body
/// that fails is HubTrouble.notReached: the connection was lost on the way.
public struct BlobBytes {
    public let start: Int64
    public let size: Int64
    public let body: any BodyReader
}

/// A body whose failed reads are the connection lost on the way.
final class LostOnTheWay: BodyReader {
    private let body: any BodyReader
    private let what: String

    init(_ body: any BodyReader, what: String) {
        self.body = body
        self.what = what
    }

    func read(max: Int) throws -> Data {
        do {
            return try body.read(max: max)
        } catch let trouble as HubTrouble {
            throw trouble
        } catch {
            throw HubTrouble.notReached("\(what): \(error)")
        }
    }

    func readAll(atMost limit: Int) throws -> Data {
        var whole = Data()
        while whole.count < limit {
            let next = try read(max: limit - whole.count)
            if next.isEmpty { break }
            whole.append(next)
        }
        return whole
    }
}

/// The sync operations of openapi/sync.yaml, as the Device paired with Hub hubID at base calls them with token.
/// Every request carries CampusLife-Contract; GET /v1/changes and POST /v1/mutations also carry the base epoch (D24).
public final class HubClient: Sendable {
    public static let contractHeader = "CampusLife-Contract"
    public static let epochHeader = "CampusLife-Epoch"
    public static let hubIDHeader = "CampusLife-Hub-Id"

    /// What opening an upload found: the Blob already stored, or the session to send chunks to.
    public enum Opened: Sendable, Hashable {
        case stored(StoredBlob)
        case session(UploadSession)
    }

    public let hubID: String
    let base: URL
    let token: String
    private let transport: any HubTransport
    private let heard: @Sendable (Instant) -> Void

    /// heard is told when each answer of this Hub was sent, by the Hub's clock. One that a background task brought is not
    /// among them, as it may have come long before it is judged.
    public init(
        base: URL, hubID: String, token: String, transport: any HubTransport, heard: @escaping @Sendable (Instant) -> Void = { _ in }
    ) {
        self.base = base
        self.hubID = hubID
        self.token = token
        self.transport = transport
        self.heard = heard
    }

    public func hub() throws -> Answer<HubInfo> {
        try send("GET", "v1/hub") { _, body in try WireJSON.decode(HubInfo.self, from: body) }
    }

    /// POST /v1/devices/me/token: another token for this Device. The one sent keeps working until the new one is first
    /// used; asking again gives another and ends the one not used yet (D23).
    public func reissue() throws -> Answer<PairResponse> {
        try send("POST", "v1/devices/me/token", body: Data()) { _, body in try WireJSON.decode(PairResponse.self, from: body) }
    }

    /// Opening the upload of a Blob again is how this device asks which chunks the Hub holds.
    public func openUpload(sha256: String, size: Int64) throws -> Answer<Opened> {
        let request = try WireJSON.encode(UploadRequest(sha256: sha256, size: size))
        return try send("POST", "v1/blobs/uploads", body: request, type: Self.json) { status, body in
            guard status == 201 else { return .stored(try WireJSON.decode(StoredBlob.self, from: body)) }
            let session = try WireJSON.decode(UploadSession.self, from: body)
            guard session.chunkSize > 0 else { throw WireFormatError("chunk_size \(session.chunkSize)") }
            return .session(session)
        }
    }

    public func putChunk(sha256: String, index: Int64, bytes: Data) throws -> Answer<Void> {
        try send("PUT", Self.chunkPath(sha256, index), body: bytes, type: Self.octets) { _, _ in }
    }

    /// The Hub hashes the whole Blob before it answers, so the wait grows with size.
    public func finalize(sha256: String, size: Int64) throws -> Answer<StoredBlob> {
        try send("POST", "v1/blobs/uploads/\(sha256)/finalize", body: Data(), timeout: Self.finalizeTimeout(size)) { _, body in
            try WireJSON.decode(StoredBlob.self, from: body)
        }
    }

    /// bodies are Mutation JSON texts as queued, sent unchanged so a resend is the same Mutation (D4).
    public func mutations(epoch: String, bodies: [String]) throws -> Answer<MutationResults> {
        let batch = Data(("{\"mutations\":[" + bodies.joined(separator: ",") + "]}").utf8)
        return try send("POST", "v1/mutations", epoch: epoch, body: batch, type: Self.json) { _, body in
            try WireJSON.decode(MutationResults.self, from: body)
        }
    }

    /// Asks with the Hub's own page limit and follows has_more (decision 10).
    public func changes(epoch: String, since: Int64) throws -> Answer<ReceivedPage> {
        try send("GET", "v1/changes", query: [URLQueryItem(name: "since", value: String(since))], epoch: epoch) { _, body in
            try ReceivedPage(body)
        }
    }

    /// GET /v1/blobs/{sha256} from byte from on (D7, D22): take reads the bytes as they come, while the answer is open,
    /// and its value is the answer's. Without If-None-Match, since a Blob never changes under its sha256. A refusal is
    /// read as a common/error; 416 means from is at or past the end. sha256 is 64 lowercase hex characters, never a path.
    public func blob<T>(sha256: String, from: Int64, take: (BlobBytes) throws -> T) throws -> Answer<T> {
        precondition(isSHA256(sha256), "not a sha256: \(sha256)")
        var headers = [Self.contractHeader: String(contractVersion), "Authorization": "Bearer \(token)"]
        if from > 0 {
            headers["Range"] = "bytes=\(from)-"
        }
        let what = "GET /v1/blobs/\(sha256)"
        let request = HubRequest(method: "GET", url: try Self.url(base, "v1/blobs/\(sha256)", []), headers: headers)
        do {
            return try transport.stream(request) { head, body in
                try Passed.through { try blobAnswer(head, body, what: what, take: take) }
            }
        } catch let passed as Passed {
            throw passed.error
        } catch let trouble as HubTrouble {
            throw trouble
        } catch {
            throw HubTrouble.notReached("\(what): \(error)")
        }
    }

    /// What take lets out, carried past the transport's own failures so that they stay what they are.
    private struct Passed: Error {
        let error: any Error

        static func through<T>(_ body: () throws -> T) throws -> T {
            do {
                return try body()
            } catch {
                throw Passed(error: error)
            }
        }
    }

    private func blobAnswer<T>(_ head: HubResponse, _ body: any BodyReader, what: String, take: (BlobBytes) throws -> T) throws -> Answer<T> {
        guard let from = head.header(Self.hubIDHeader) else {
            throw HubTrouble.notReached("\(what): \(head.status) without \(Self.hubIDHeader)")
        }
        guard from == hubID else { throw HubTrouble.otherHub(from) }
        hear(head)
        let lost = LostOnTheWay(body, what: what)
        guard (200..<300).contains(head.status) else {
            let text = (try? lost.readAll(atMost: Self.errorBodyBytes)) ?? Data()
            return .refused(Refusal(status: head.status, error: try? WireJSON.decode(ErrorBody.self, from: text)))
        }
        let span: (start: Int64, size: Int64)
        switch head.status {
        case 200:
            guard let length = head.header("Content-Length").flatMap({ Int64($0) }) else {
                throw HubTrouble.unreadable("\(what): 200 without a Content-Length")
            }
            span = (0, length)
        case 206:
            guard let range = Self.contentRange(head.header("Content-Range")) else {
                throw HubTrouble.unreadable("\(what): 206 with Content-Range \(head.header("Content-Range") ?? "none")")
            }
            span = range
        default:
            throw HubTrouble.unreadable("\(what): \(head.status), not 200 or 206")
        }
        let (start, size) = span
        guard 0 <= start, start <= size else { throw HubTrouble.unreadable("\(what): bytes from \(start) of \(size)") }
        return .ok(try take(BlobBytes(start: start, size: size, body: lost)))
    }

    /// The most bytes of a refusal read for its common/error.
    static let errorBodyBytes = 64 * 1024

    /// The first byte and the Blob's size of a 206's Content-Range, bytes FIRST-LAST/SIZE (blob/download_response_headers);
    /// nil otherwise.
    static func contentRange(_ header: String?) -> (Int64, Int64)? {
        guard let header, header.hasPrefix("bytes ") else { return nil }
        let spans = header.dropFirst("bytes ".count).split(separator: "/", omittingEmptySubsequences: false)
        guard spans.count == 2 else { return nil }
        let ends = spans[0].split(separator: "-", omittingEmptySubsequences: false)
        guard ends.count == 2, let first = digits(ends[0]), digits(ends[1]) != nil, let size = digits(spans[1]) else { return nil }
        return (first, size)
    }

    private static func digits(_ text: Substring) -> Int64? {
        guard (1...19).contains(text.utf8.count), text.utf8.allSatisfy({ (48...57).contains($0) }) else { return nil }
        return Int64(text)
    }

    public func status(_ status: DeviceStatus) throws -> Answer<Void> {
        try send("POST", "v1/devices/me/status", body: try WireJSON.encode(status), type: Self.json) { _, _ in }
    }

    /// A finalize waits half a minute, and a second more for every 10 MB the Hub hashes.
    public static func finalizeTimeout(_ size: Int64) -> TimeInterval {
        30 + TimeInterval(size) / 10_000_000
    }

    static let json = "application/json"
    static let octets = "application/octet-stream"

    /// The PUT of chunk index of sha256 as a background task sends it, without its body: the task reads that from the
    /// chunk's file (#16 PR6 P4).
    public func chunkRequest(sha256: String, index: Int64) throws -> HubRequest {
        try request("PUT", Self.chunkPath(sha256, index), type: Self.octets)
    }

    /// What a chunk PUT that ran outside a pass came to, by the rules every answer to this client meets: one without
    /// CampusLife-Hub-Id did not come from a Hub, and one from another Hub is otherHub (#16 PR6 P4).
    public func judge(_ response: HubResponse) throws -> Answer<Void> {
        let what = "a chunk PUT sent in the background"
        guard response.header(Self.hubIDHeader) != nil else {
            throw HubTrouble.notReached("\(what): \(response.status) without \(Self.hubIDHeader)")
        }
        return try answer(response, what: what) { _, _ in }
    }

    private static func chunkPath(_ sha256: String, _ index: Int64) -> String {
        "v1/blobs/uploads/\(sha256)/chunks/\(index)"
    }

    private func request(
        _ method: String, _ path: String, query: [URLQueryItem] = [], epoch: String? = nil, body: Data? = nil,
        type: String? = nil, timeout: TimeInterval? = nil
    ) throws -> HubRequest {
        var headers = [Self.contractHeader: String(contractVersion), "Authorization": "Bearer \(token)"]
        headers[Self.epochHeader] = epoch
        headers["Content-Type"] = type
        return HubRequest(method: method, url: try Self.url(base, path, query), headers: headers, body: body, timeout: timeout)
    }

    private func send<T>(
        _ method: String, _ path: String, query: [URLQueryItem] = [], epoch: String? = nil, body: Data? = nil,
        type: String? = nil, timeout: TimeInterval? = nil, read: (Int, Data) throws -> T
    ) throws -> Answer<T> {
        let what = "\(method) /\(path)"
        let asked = try request(method, path, query: query, epoch: epoch, body: body, type: type, timeout: timeout)
        let response = try Self.exchange(asked, through: transport, what: what)
        hear(response)
        return try answer(response, what: what, read: read)
    }

    private func hear(_ response: HubResponse) {
        guard response.header(Self.hubIDHeader) == hubID, let at = response.header("Date").flatMap(HubClock.instant(ofDate:)) else { return }
        heard(at)
    }

    /// An answer that carries CampusLife-Hub-Id, as exchange or judge found it.
    private func answer<T>(_ response: HubResponse, what: String, read: (Int, Data) throws -> T) throws -> Answer<T> {
        if let from = response.header(Self.hubIDHeader), from != hubID {
            throw HubTrouble.otherHub(from)
        }
        guard (200..<300).contains(response.status) else {
            return .refused(Refusal(status: response.status, error: try? WireJSON.decode(ErrorBody.self, from: response.body)))
        }
        do {
            return .ok(try read(response.status, response.body))
        } catch {
            throw HubTrouble.unreadable("\(what): \(error)")
        }
    }

    static func url(_ base: URL, _ path: String, _ query: [URLQueryItem]) throws -> URL {
        let at = base.appending(path: path, directoryHint: .notDirectory)
        guard !query.isEmpty else { return at }
        guard var parts = URLComponents(url: at, resolvingAgainstBaseURL: false) else {
            throw HubTrouble.notReached("\(at) is not a URL to ask")
        }
        parts.queryItems = query
        guard let url = parts.url else { throw HubTrouble.notReached("\(at) is not a URL to ask") }
        return url
    }

    /// The answer, which must carry CampusLife-Hub-Id: one without it did not come from a Hub.
    static func exchange(_ request: HubRequest, through transport: any HubTransport, what: String) throws -> HubResponse {
        let response: HubResponse
        do {
            response = try transport.send(request)
        } catch let trouble as HubTrouble {
            throw trouble
        } catch {
            throw HubTrouble.notReached("\(what): \(error)")
        }
        guard response.header(hubIDHeader) != nil else {
            throw HubTrouble.notReached("\(what): \(response.status) without \(hubIDHeader)")
        }
        return response
    }
}
