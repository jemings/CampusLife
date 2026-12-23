import Foundation
import Wire

@testable import CampusLifeKit

/// A Hub in the test process, as Android's FakeHub: a transport that answers the sync operations as openapi/sync.yaml
/// says, from state held here. A test reads what was asked in requests and changes the next answers with once.
final class FakeHub: HubTransport, @unchecked Sendable {
    static let hubID = StoreFixture.hubID
    static let epoch = StoreFixture.epoch
    static let token = "fake-token"
    static let secret = "00000000000000000000000000000000"
    static let deviceID = "5b4a3c2d-1e0f-4a9b-8c7d-6e5f4a3b2c1d"
    /// The key in a thread's dictionary that Asked.thread reads. On Linux Thread.current.name gave every thread the
    /// process's name, not the one set before start, so a test names its threads here.
    static let threadKey = "campuslife.fakehub.thread"

    struct Asked: Sendable {
        let method: String
        let path: String
        let query: [String: String]
        let headers: [String: String]
        let body: Data?
        let timeout: TimeInterval?
        let thread: String?

        var line: String { "\(method) \(path)" }
        var text: String { String(decoding: body ?? Data(), as: UTF8.self) }

        func header(_ name: String) -> String? {
            headers[name.lowercased()]
        }

        func json() throws -> [String: JSONValue] {
            try WireJSON.decode([String: JSONValue].self, from: body ?? Data())
        }
    }

    struct Row {
        let entity: String
        let id: String
        let rev: Int64
        let data: [String: JSONValue]?
    }

    /// What a restore puts back: the Hub as it was when backup was called.
    struct Backup {
        fileprivate let stored: [String: Data]
        fileprivate let results: [String: JSONValue]
        fileprivate let rows: [String: Row]
        fileprivate let seq: Int64
    }

    private struct Session {
        let size: Int64
        var chunks: [Int64: Data] = [:]
    }

    /// The error a transport throws when the connection drops, as a device leaving coverage would.
    struct ConnectionCut: Error {}

    static let cut: @Sendable (HubRequest) throws -> HubResponse = { _ in throw ConnectionCut() }

    let hubID: String
    var epoch: String
    let chunkSize: Int64
    var requests: [Asked] = []
    var statuses: [[String: JSONValue]] = []
    var stored: [String: Data] = [:]
    var token = FakeHub.token
    /// The token POST /v1/devices/me/token gave last; its first use makes it token and ends the one before (D23).
    var pendingToken: String?
    var minContractVersion: Int64 = 1
    var storageFull = false
    /// GET /v1/hub's applied_ops; nil as an old Hub, which has none.
    var appliedOps: [String]? = ["layer.adopt", "layer.resolve", "layer.save"]
    /// The PDFs the user purged and nobody put back since: a layer.save on one is refused.
    var purged: Set<String> = []
    /// Answers every authenticated request with 401 and this code while set.
    var refuseToken: String?
    /// The pairing secrets the Hub offered; each pairs once, and its second use revokes the Device it paired (D23).
    var offered: Set<String> = [FakeHub.secret]
    private(set) var revoked = false

    private let lock = NSLock()
    private var used: Set<String> = []
    private var sessions: [String: Session] = [:]
    private var results: [String: JSONValue] = [:]
    private var rows: [String: Row] = [:]
    private var seq: Int64 = 0
    private var reissues = 0
    private var overrides: [(match: (Asked) -> Bool, answer: (HubRequest) throws -> HubResponse)] = []
    private var streamed: [(match: (Asked) -> Bool, answer: (HubRequest) throws -> (HubResponse, any BodyReader))] = []

    init(hubID: String = FakeHub.hubID, epoch: String = FakeHub.epoch, chunkSize: Int64 = 4) {
        self.hubID = hubID
        self.epoch = epoch
        self.chunkSize = chunkSize
    }

    /// The next request match takes is answered by answer, which may throw to cut the connection.
    func once(_ match: @escaping (Asked) -> Bool, _ answer: @escaping (HubRequest) throws -> HubResponse) {
        lock.lock()
        defer { lock.unlock() }
        overrides.append((match: match, answer: answer))
    }

    /// The next request match takes is answered by answer with a head and a body that comes as answer's reader gives
    /// it, as when it is read through stream; answer may throw to cut the connection before the head.
    func onceStreamed(_ match: @escaping (Asked) -> Bool, _ answer: @escaping (HubRequest) throws -> (HubResponse, any BodyReader)) {
        lock.lock()
        defer { lock.unlock() }
        streamed.append((match: match, answer: answer))
    }

    func backup() -> Backup {
        lock.lock()
        defer { lock.unlock() }
        return Backup(stored: stored, results: results, rows: rows, seq: seq)
    }

    /// The Hub restored from backup under a new epoch: what came after the backup is gone (D24).
    func restore(_ backup: Backup, epoch: String) {
        lock.lock()
        defer { lock.unlock() }
        stored = backup.stored
        results = backup.results
        rows = backup.rows
        seq = backup.seq
        sessions = [:]
        self.epoch = epoch
    }

    /// Puts a row in the changes feed, as another device's write would.
    func write(_ entity: String, _ id: String, _ data: [String: JSONValue]) {
        seq += 1
        rows["\(entity)/\(id)"] = Row(entity: entity, id: id, rev: seq, data: data)
    }

    func row(_ entity: String, _ id: String) -> [String: JSONValue]? {
        rows["\(entity)/\(id)"]?.data
    }

    func asked(_ method: String, _ path: String) -> [Asked] {
        requests.filter { $0.method == method && $0.path == path }
    }

    func send(_ request: HubRequest) throws -> HubResponse {
        let asked = record(request)
        lock.lock()
        let override = overrides.firstIndex { $0.match(asked) }.map { overrides.remove(at: $0).answer }
        lock.unlock()
        if let override {
            return try override(request)
        }
        lock.lock()
        defer { lock.unlock() }
        return answer(asked)
    }

    func stream<T>(_ request: HubRequest, _ take: (HubResponse, any BodyReader) throws -> T) throws -> T {
        let asked = record(request)
        lock.lock()
        let streamedAnswer = streamed.firstIndex { $0.match(asked) }.map { streamed.remove(at: $0).answer }
        let override = streamedAnswer == nil ? overrides.firstIndex { $0.match(asked) }.map { overrides.remove(at: $0).answer } : nil
        lock.unlock()
        if let streamedAnswer {
            let (head, body) = try streamedAnswer(request)
            return try take(head, body)
        }
        let response: HubResponse
        if let override {
            response = try override(request)
        } else {
            lock.lock()
            response = answer(asked)
            lock.unlock()
        }
        return try take(HubResponse(status: response.status, headers: response.headers), DataReader(response.body))
    }

    private func record(_ request: HubRequest) -> Asked {
        let parts = URLComponents(url: request.url, resolvingAgainstBaseURL: false)
        var query: [String: String] = [:]
        for item in parts?.queryItems ?? [] {
            query[item.name] = item.value ?? ""
        }
        let asked = Asked(
            method: request.method,
            path: request.url.path,
            query: query,
            headers: Dictionary(request.headers.map { ($0.key.lowercased(), $0.value) }, uniquingKeysWith: { _, last in last }),
            body: request.body,
            timeout: request.timeout,
            thread: Thread.current.threadDictionary[FakeHub.threadKey] as? String
        )
        lock.lock()
        requests.append(asked)
        lock.unlock()
        return asked
    }

    private func answer(_ asked: Asked) -> HubResponse {
        if asked.header("CampusLife-Contract") != "1" { return refusal(400, "invalid_request") }
        if asked.path == "/v1/pair" { return pair(asked) }
        if let refuseToken { return refusal(401, refuseToken) }
        if revoked { return refusal(401, "device_revoked") }
        let authorization = asked.header("Authorization") ?? ""
        let bearer = authorization.hasPrefix("Bearer ") ? String(authorization.dropFirst("Bearer ".count)) : nil
        if let bearer, bearer == pendingToken {
            token = bearer
            pendingToken = nil
        }
        if bearer != token { return refusal(401, "unauthorized") }
        if asked.path == "/v1/changes" || asked.path == "/v1/mutations" {
            guard let base = asked.header("CampusLife-Epoch"), isUUID(base) else { return refusal(400, "invalid_request") }
            if base != epoch { return refusal(409, "epoch_changed", ["epoch": .string(epoch)]) }
        }
        let parts = asked.path.dropFirst().split(separator: "/", omittingEmptySubsequences: false).map(String.init)
        switch (asked.method, asked.path) {
        case ("GET", "/v1/hub"):
            var info: [String: JSONValue] = [
                "hub_id": .string(hubID), "epoch": .string(epoch), "contract_version": .integer(1),
                "min_contract_version": .integer(minContractVersion),
            ]
            if let appliedOps { info["applied_ops"] = .array(appliedOps.map { .string($0) }) }
            return ok(200, info)
        case ("POST", "/v1/blobs/uploads"):
            return openUpload(asked)
        case ("PUT", _) where parts.count == 6 && parts[4] == "chunks":
            return chunk(parts[3], parts[5], asked.body ?? Data())
        case ("POST", _) where parts.count == 5 && parts[4] == "finalize":
            return finish(parts[3])
        case ("POST", "/v1/mutations"):
            return mutations(asked.body ?? Data())
        case ("GET", "/v1/changes"):
            guard let since = asked.query["since"].flatMap({ Int64($0) }) else { return refusal(400, "invalid_request") }
            return changes(since: since, limit: asked.query["limit"].flatMap { Int($0) } ?? 500)
        case ("GET", _) where parts.count == 3 && parts[1] == "blobs":
            return blob(parts[2], range: asked.header("Range"))
        case ("POST", "/v1/devices/me/token"):
            reissues += 1
            let issued = "\(FakeHub.token)-\(reissues)"
            pendingToken = issued
            return ok(200, ["device_id": .string(FakeHub.deviceID), "token": .string(issued)])
        case ("POST", "/v1/devices/me/status"):
            guard let status = try? asked.json() else { return refusal(400, "invalid_request") }
            statuses.append(status)
            return response(204, "")
        default:
            return refusal(404, "not_found")
        }
    }

    private func pair(_ asked: Asked) -> HubResponse {
        guard let body = try? asked.json() else { return refusal(400, "invalid_request") }
        for case .string(let text) in body.values
        where Array(text.precomposedStringWithCanonicalMapping.unicodeScalars) != Array(text.unicodeScalars) {
            return refusal(400, "not_canonical")
        }
        guard case .string(let secret)? = body["secret"] else { return refusal(401, "unauthorized") }
        if used.contains(secret) {
            revoked = true
            return refusal(401, "unauthorized")
        }
        guard offered.remove(secret) != nil else { return refusal(401, "unauthorized") }
        used.insert(secret)
        revoked = false
        return ok(200, ["device_id": .string(FakeHub.deviceID), "token": .string(token)])
    }

    private func openUpload(_ asked: Asked) -> HubResponse {
        guard let body = try? asked.json(), case .string(let sha256)? = body["sha256"], case .integer(let size)? = body["size"]
        else { return refusal(400, "invalid_request") }
        if let bytes = stored[sha256] { return ok(200, blob(sha256, Int64(bytes.count))) }
        if storageFull { return refusal(400, "hub_storage_full") }
        let session = sessions[sha256] ?? Session(size: size)
        sessions[sha256] = session
        if session.size != size { return refusal(400, "invalid_request") }
        return ok(201, [
            "sha256": .string(sha256), "size": .integer(size), "chunk_size": .integer(chunkSize),
            "received": .array(session.chunks.keys.sorted().map { .integer($0) }),
        ])
    }

    /// A chunk number is written in decimal without leading zeros, as the Hub's route reads it.
    private func chunk(_ sha256: String, _ number: String, _ bytes: Data) -> HubResponse {
        guard let index = Int64(number), String(index) == number else { return refusal(400, "invalid_request") }
        guard var session = sessions[sha256] else { return refusal(404, "not_found") }
        let length = min(chunkSize, session.size - index * chunkSize)
        if index < 0 || index >= chunkCount(session.size) || Int64(bytes.count) != length {
            return refusal(400, "invalid_request")
        }
        if let before = session.chunks[index], before != bytes { return refusal(409, "chunk_mismatch") }
        session.chunks[index] = bytes
        sessions[sha256] = session
        return response(204, "")
    }

    private func finish(_ sha256: String) -> HubResponse {
        if let bytes = stored[sha256] { return ok(200, blob(sha256, Int64(bytes.count))) }
        guard let session = sessions[sha256] else { return refusal(404, "not_found") }
        let missing = (0..<chunkCount(session.size)).filter { session.chunks[$0] == nil }
        if !missing.isEmpty {
            return refusal(409, "incomplete", ["missing_chunks": .array(missing.map { .integer($0) })])
        }
        let bytes = (0..<chunkCount(session.size)).reduce(into: Data()) { all, index in all += session.chunks[index]! }
        sessions[sha256] = nil
        if Self.digest(bytes) != sha256 { return refusal(409, "hash_mismatch") }
        stored[sha256] = bytes
        return ok(200, blob(sha256, Int64(bytes.count)))
    }

    private func mutations(_ body: Data) -> HubResponse {
        guard let decoded = try? WireJSON.decode([String: JSONValue].self, from: body), Self.readable(.object(decoded)),
              case .array(let batch)? = decoded["mutations"]
        else { return refusal(400, "invalid_request") }
        var stopped = false
        var answered: [JSONValue] = []
        for element in batch {
            guard case .object(let mutation) = element, case .string(let id)? = mutation["mutation_id"] else {
                return refusal(400, "invalid_request")
            }
            if stopped {
                answered.append(.object(result(id, "not_attempted")))
            } else if let first = results[id] {
                answered.append(.object(["mutation_id": .string(id), "result": .string("duplicate"), "original": first]))
            } else {
                let decided = judge(id, mutation)
                if decided["result"] == .string("retry") { stopped = true }
                answered.append(.object(decided))
            }
        }
        return ok(200, ["results": .array(answered)])
    }

    /// As the Hub's loads_strict: no number past a double (D22 judging order step 4).
    private static func readable(_ value: JSONValue) -> Bool {
        switch value {
        case .number(let number): return number.isFinite
        case .array(let values): return values.allSatisfy(readable)
        case .object(let members): return members.values.allSatisfy(readable)
        default: return true
        }
    }

    private func judge(_ id: String, _ mutation: [String: JSONValue]) -> [String: JSONValue] {
        let decided: [String: JSONValue]
        switch mutation["op"] {
        case .string("capture.commit")?:
            guard case .object(let capture)? = mutation["capture"] else { return result(id, "rejected") }
            let missing = missingBlobs(capture)
            if !missing.isEmpty {
                var retry = result(id, "retry")
                retry["missing_blobs"] = .array(missing.map { .string($0) })
                return retry
            }
            guard case .string(let captureID)? = capture["id"] else { return result(id, "rejected") }
            var row = capture
            row["attachments"] = nil
            write("capture", captureID, row)
            if case .array(let attachments)? = capture["attachments"] {
                for case .object(var attachment) in attachments {
                    guard case .string(let attachmentID)? = attachment["id"] else { continue }
                    attachment["capture_id"] = .string(captureID)
                    write("attachment", attachmentID, attachment)
                }
            }
            decided = result(id, "applied")
        case .string("layer.save")?:
            guard case .object(let layer)? = mutation["layer"], case .string(let layerID)? = layer["id"] else { return result(id, "rejected") }
            let named = ["target_blob_sha256", "drawing_blob", "strokes_blob"].compactMap { name -> String? in
                if case .string(let sha256)? = layer[name] { return sha256 } else { return nil }
            }
            let missing = named.filter { stored[$0] == nil }
            if let target = named.first, stored[target] == nil, purged.contains(target) {
                var refused = result(id, "rejected")
                refused["reason"] = .string("link_target_missing")
                decided = refused
                break
            }
            if !missing.isEmpty {
                var retry = result(id, "retry")
                retry["missing_blobs"] = .array(missing.map { .string($0) })
                return retry
            }
            write("annotation_layer", layerID, layer.merging(["author_device_id": .string(Self.deviceID), "has_ink": .bool(true), "rev": .integer(1)]) { own, _ in own })
            decided = result(id, "applied")
        case .string("create")?:
            guard case .string(let entity)? = mutation["entity"], case .string(let itemID)? = mutation["id"],
                  case .object(let data)? = mutation["data"]
            else { return result(id, "rejected") }
            write(entity, itemID, data.merging(["id": .string(itemID)]) { _, id in id })
            decided = result(id, "applied")
        default:
            decided = result(id, "applied")
        }
        results[id] = .object(decided)
        return decided
    }

    private func missingBlobs(_ capture: [String: JSONValue]) -> [String] {
        guard case .array(let attachments)? = capture["attachments"] else { return [] }
        var missing: [String] = []
        for case .object(let attachment) in attachments {
            if case .string(let sha256)? = attachment["blob_sha256"], stored[sha256] == nil, !missing.contains(sha256) {
                missing.append(sha256)
            }
        }
        return missing
    }

    private func changes(since: Int64, limit: Int) -> HubResponse {
        let after = rows.values.filter { $0.rev > since }.sorted { $0.rev < $1.rev }
        let page = after.prefix(limit)
        let changes: [JSONValue] = page.map { row in
            var change: [String: JSONValue] = [
                "entity": .string(row.entity), "id": .string(row.id), "rev": .integer(row.rev),
                "deleted": .bool(row.data == nil),
            ]
            if let data = row.data { change["data"] = .object(data) }
            return .object(change)
        }
        return ok(200, [
            "hub_id": .string(hubID), "epoch": .string(epoch), "changes": .array(changes),
            "next_since": .integer(page.last?.rev ?? since), "has_more": .bool(after.count > page.count),
        ])
    }

    /// GET /v1/blobs/{sha256} as sync_blobs.py answers it: the whole Blob, or with Range bytes=N- the rest from N; 416
    /// when N is at or past the end.
    func blob(_ sha256: String, range: String?) -> HubResponse {
        guard let bytes = stored[sha256] else { return refusal(404, "not_found") }
        let size = bytes.count
        var headers = ["CampusLife-Hub-Id": hubID, "Content-Type": "application/octet-stream", "ETag": "\"\(sha256)\""]
        guard let range else {
            headers["Content-Length"] = String(size)
            return HubResponse(status: 200, headers: headers, body: bytes)
        }
        guard range.hasPrefix("bytes="), range.hasSuffix("-"), let from = Int(range.dropFirst("bytes=".count).dropLast()) else {
            return refusal(400, "invalid_request")
        }
        guard from < size else {
            headers["Content-Range"] = "bytes */\(size)"
            return HubResponse(status: 416, headers: headers, body: Data())
        }
        headers["Content-Range"] = "bytes \(from)-\(size - 1)/\(size)"
        headers["Content-Length"] = String(size - from)
        return HubResponse(status: 206, headers: headers, body: bytes.subdata(in: from..<size))
    }

    private func chunkCount(_ size: Int64) -> Int64 {
        (size + chunkSize - 1) / chunkSize
    }

    private func blob(_ sha256: String, _ size: Int64) -> [String: JSONValue] {
        ["sha256": .string(sha256), "size": .integer(size)]
    }

    private func result(_ id: String, _ result: String) -> [String: JSONValue] {
        ["mutation_id": .string(id), "result": .string(result)]
    }

    private func ok(_ status: Int, _ body: [String: JSONValue]) -> HubResponse {
        response(status, String(decoding: (try? WireJSON.encode(body)) ?? Data(), as: UTF8.self))
    }

    func refusal(_ status: Int, _ code: String, _ details: [String: JSONValue]? = nil) -> HubResponse {
        var body: [String: JSONValue] = ["code": .string(code), "message": .string("refused: \(code)")]
        if let details { body["details"] = .object(details) }
        return ok(status, body)
    }

    func response(_ status: Int, _ text: String, hub: String? = nil, stamped: Bool = true) -> HubResponse {
        var headers = ["CampusLife-Epoch": epoch, "Content-Type": "application/json"]
        if stamped { headers["CampusLife-Hub-Id"] = hub ?? hubID }
        return HubResponse(status: status, headers: headers, body: Data(text.utf8))
    }

    static func digest(_ bytes: Data) -> String {
        var digest = SHA256()
        digest.update(bytes)
        return digest.hex()
    }
}
