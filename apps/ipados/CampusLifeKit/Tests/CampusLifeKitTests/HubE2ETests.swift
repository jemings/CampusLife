import Foundation
import Testing
import Wire

@testable import CampusLifeKit

private let e2eHubURL = ProcessInfo.processInfo.environment["CAMPUSLIFE_E2E_URL"].flatMap { URL(string: $0) }

/// Decision 9: the Swift sync engine against a Hub that services/agent/e2e/hub_session.py serves on 127.0.0.1, so the
/// Hub judges every request this client makes. It runs only under that script, which sets the variables read here.
@Suite(.enabled(if: e2eHubURL != nil, "runs under services/agent/e2e/hub_session.py"))
struct HubE2ETests {
    static let hubURL = e2eHubURL
    static let offerFile = ProcessInfo.processInfo.environment["CAMPUSLIFE_E2E_OFFER"]
    static let appVersion = "0.1.0"
    static let staleEpoch = "3f2c1b0a-9e8d-4c7b-a6f5-e4d3c2b1a090"
    /// The Hub's 8 MiB chunk and a thousand bytes more: two chunks.
    static let large = 8 * 1024 * 1024 + 1000

    /// One pairing secret pairs once, so this is one walk: pair, upload across a cut, commit once, read it back, follow
    /// a restored Hub's 409 and send again, and take a reissued token.
    @Test func anIPadPairsUploadsAcrossACutFollowsARestoredHubAndSendsAgain() throws {
        let url = try #require(Self.hubURL)
        let offer = try WireJSON.decode(PairingOffer.self, from: Data(contentsOf: URL(fileURLWithPath: try #require(Self.offerFile))))
        let transport = URLSessionTransport()
        let paired = try Pairing(transport: transport).pair(
            hubURL: url,
            request: PairRequest(secret: offer.secret, platform: .ipados, deviceName: "e2e iPad", appVersion: Self.appVersion),
            expectedHubID: offer.hubID
        )
        let store = try StoreFixture()
        store.clock.now = try Instant(millisecondsSinceEpoch: Int64(Date().timeIntervalSince1970 * 1000))
        let course = try store.items.create(store.course("자료구조"))
        let capture = try store.captures.open(origin: Origin(type: .camera))
        let largeBytes = Data((0..<Self.large).map { UInt8($0 % 251) })
        _ = try store.captures.addFile(captureID: capture, source: InputStream(data: largeBytes), file: StoreFixture.photo)
        _ = try store.captures.addFile(captureID: capture, source: InputStream(data: Data("칠판 사진 한 장".utf8)), file: StoreFixture.photo)
        try store.captures.seal(captureID: capture)
        let shas = try store.sync.uploads().map(\.sha256)
        try #require(shas.count == 2)
        let (largeSHA, smallSHA) = (shas[0], shas[1])
        let cutting = CutOnce(transport, path: Self.chunk(largeSHA, 1))
        let hub = HubClient(base: url, hubID: paired.hubID, token: paired.token, transport: cutting)
        let clock = store.clock
        let engine = SyncEngine(store: store.sync, hub: hub, appVersion: Self.appVersion) { clock.now }

        #expect(try engine.run(allowLarge: false) == .hubNotReached)
        #expect(cutting.takePuts() == [Self.chunk(largeSHA, 0), Self.chunk(largeSHA, 1)])
        #expect(try engine.run(allowLarge: false) == .synced())
        #expect(cutting.takePuts() == [Self.chunk(largeSHA, 1), Self.chunk(smallSHA, 0)])

        let commit = try #require(try store.db.outboxRows(in: TransferState.allCases).first { $0.entityID == capture })
        #expect(commit.state == TransferState.settled.column)
        let epoch = try #require(try store.sync.standing()).epoch
        guard case .ok(let resent) = try hub.mutations(epoch: epoch, bodies: [commit.body]) else {
            Issue.record("the Hub refused the commit sent again")
            return
        }
        #expect(resent.results.map(\.result) == [.duplicate])
        #expect(resent.results.first?.original?.result == .applied)
        try expectFed(store, course: course, capture: capture, hub: hub, epoch: epoch)

        try store.sync.epochChanged(Self.staleEpoch)
        #expect(try engine.run(allowLarge: false) == .synced())
        #expect(try store.sync.standing()?.epoch == epoch)
        #expect(try store.db.outbox(mutationID: commit.mutationID)?.state == TransferState.settled.column)
        #expect(cutting.takePuts() == [])
        try expectFed(store, course: course, capture: capture, hub: hub, epoch: epoch)

        guard case .ok(let reissued) = try hub.reissue() else {
            Issue.record("the Hub refused a reissue")
            return
        }
        #expect(reissued.deviceID == paired.deviceID)
        let renewed = HubClient(base: url, hubID: paired.hubID, token: reissued.token, transport: transport)
        guard case .ok = try renewed.hub() else {
            Issue.record("the Hub refused the reissued token")
            return
        }
        guard case .refused(let old) = try hub.hub() else {
            Issue.record("the Hub took the token the reissue replaced")
            return
        }
        #expect(old.code == .unauthorized)
    }

    /// The cache holds what the feed holds, each row as the text the Hub sent. The Hub's processing may write rows
    /// after the pull, so only rows of the same rev are compared.
    func expectFed(_ store: StoreFixture, course: String, capture: String, hub: HubClient, epoch: String) throws {
        #expect(try store.db.cached(entity: "item", id: course) != nil)
        #expect(try store.db.cached(entity: "capture", id: capture) != nil)
        #expect(try store.db.cachedRows(entity: "attachment").count == 2)
        guard case .ok(let feed) = try hub.changes(epoch: epoch, since: 0) else {
            Issue.record("the Hub refused the feed")
            return
        }
        #expect(!feed.page.hasMore)
        var compared: [String] = []
        for (change, text) in zip(feed.page.changes, feed.rowTexts) {
            guard let cached = try store.db.cached(entity: change.entity.rawValue, id: change.id), cached.rev == change.rev else {
                continue
            }
            #expect(Array(cached.data.utf8) == text.map { Array($0.utf8) }, "\(change.entity.rawValue) \(change.id)")
            compared.append(change.id)
        }
        #expect(compared.contains(course))
    }

    static func chunk(_ sha256: String, _ index: Int) -> String {
        "/v1/blobs/uploads/\(sha256)/chunks/\(index)"
    }

    /// Drops the connection before the first PUT to path reaches the Hub, as a device leaving coverage would, and
    /// keeps the PUT paths asked.
    final class CutOnce: HubTransport, @unchecked Sendable {
        private let transport: any HubTransport
        private let path: String
        private let lock = NSLock()
        private var cut = true
        private var puts: [String] = []

        init(_ transport: any HubTransport, path: String) {
            self.transport = transport
            self.path = path
        }

        func send(_ request: HubRequest) throws -> HubResponse {
            if request.method == "PUT" {
                lock.lock()
                puts.append(request.url.path)
                let cutting = cut && request.url.path == path
                if cutting { cut = false }
                lock.unlock()
                if cutting { throw FakeHub.ConnectionCut() }
            }
            return try transport.send(request)
        }

        func takePuts() -> [String] {
            lock.lock()
            defer { lock.unlock() }
            let taken = puts
            puts = []
            return taken
        }
    }
}
