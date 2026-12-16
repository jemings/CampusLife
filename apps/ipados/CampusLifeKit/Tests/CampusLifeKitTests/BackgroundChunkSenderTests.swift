import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// The system's chunk tasks as a test holds them: started, cancelled, and run when the test says, each answer handed to
/// the sender as the app's delegate hands it.
final class FakeTasks: ChunkTasks, @unchecked Sendable {
    struct Started {
        let task: ChunkTask
        let request: HubRequest
        let file: URL
    }

    private let lock = NSLock()
    private var nextID = 1
    private var started: [Started] = []
    private var dropped: [ChunkTask] = []

    var going: [Started] {
        lock.lock()
        defer { lock.unlock() }
        return started
    }

    var cancelled: [ChunkTask] {
        lock.lock()
        defer { lock.unlock() }
        return dropped
    }

    var labels: [String] { going.map(\.task.label) }

    func tasks() -> [ChunkTask] {
        going.map(\.task)
    }

    func start(_ request: HubRequest, file: URL, label: String, cheapOnly: Bool) {
        lock.lock()
        defer { lock.unlock() }
        let task = ChunkTask(
            id: nextID, label: label, url: request.url, authorization: request.headers["Authorization"], cheapOnly: cheapOnly
        )
        nextID += 1
        started.append(Started(task: task, request: request, file: file))
    }

    func cancel(_ task: ChunkTask) {
        lock.lock()
        defer { lock.unlock() }
        if let at = started.firstIndex(where: { $0.task.id == task.id }) {
            dropped.append(started.remove(at: at).task)
        }
    }

    /// The system lost these tasks, as when the app is force-quit: they end with no word to anyone.
    func drop(_ which: [Started]) {
        lock.lock()
        defer { lock.unlock() }
        started.removeAll { one in which.contains { $0.task.id == one.task.id } }
    }

    /// Sends which, in the order given, through transport, the body read from each task's file; each ends through
    /// sender.finished with what came back, or with nothing when no answer came.
    func run(_ which: [Started]? = nil, through transport: any HubTransport, to sender: BackgroundChunkSender) {
        for one in which ?? going {
            lock.lock()
            started.removeAll { $0.task.id == one.task.id }
            lock.unlock()
            var request = one.request
            request.body = try? Data(contentsOf: one.file)
            sender.finished(one.task, answer: try? transport.send(request))
        }
    }
}

final class PassCount: @unchecked Sendable {
    private let lock = NSLock()
    private var asked = 0

    var value: Int {
        lock.lock()
        defer { lock.unlock() }
        return asked
    }

    func add() {
        lock.lock()
        defer { lock.unlock() }
        asked += 1
    }
}

/// #16 PR6 6a: the background chunk sender and the engine around it, on the fake Hub.
struct BackgroundChunkSenderTests {
    typealias F = StoreFixture

    static let url = URL(string: "http://hub.test/")!
    static let otherURL = URL(string: "http://hub.other.test/")!

    let store: StoreFixture
    let hub = FakeHub()
    let tasks = FakeTasks()
    let passes = PassCount()
    let largeOnAnyNetwork = Box(false)
    let directory: URL

    init() throws {
        store = try StoreFixture()
        directory = store.root.appending(path: "upload-chunks", directoryHint: .isDirectory)
    }

    func sender(largeBlobBytes: Int64 = SyncEngine.largeBlobBytes) -> BackgroundChunkSender {
        let passes = passes
        let large = largeOnAnyNetwork
        return BackgroundChunkSender(
            tasks: tasks, directory: directory, largeBlobBytes: largeBlobBytes,
            largeOnAnyNetwork: { large.value }, requestPass: { passes.add() }
        )
    }

    func client(_ url: URL = Self.url, token: String = FakeHub.token, through transport: (any HubTransport)? = nil) -> HubClient {
        HubClient(base: url, hubID: FakeHub.hubID, token: token, transport: transport ?? hub)
    }

    func engine(_ sender: BackgroundChunkSender, _ client: HubClient? = nil, largeBlobBytes: Int64 = SyncEngine.largeBlobBytes) -> SyncEngine {
        let clock = store.clock
        return SyncEngine(
            store: store.sync, hub: client ?? self.client(), sender: sender, appVersion: "0.1.0", largeBlobBytes: largeBlobBytes
        ) { clock.now }
    }

    func sealedCapture(_ contents: String...) throws -> String {
        let id = try store.captures.open(origin: Origin(type: .camera))
        for content in contents {
            _ = try store.captures.addFile(captureID: id, source: InputStream(data: Data(content.utf8)), file: F.photo)
        }
        try store.captures.seal(captureID: id)
        return id
    }

    func states() throws -> [String: TransferState] {
        Dictionary(uniqueKeysWithValues: try store.sync.uploads().map { ($0.sha256, $0.state) })
    }

    func commitState(_ captureID: String) throws -> TransferState? {
        try store.state(of: try store.commitOf(captureID))
    }

    func finalizes(_ sha256: String) -> Int {
        hub.asked("POST", "/v1/blobs/uploads/\(sha256)/finalize").count
    }

    func chunkFiles() -> [String] {
        ((try? FileManager.default.contentsOfDirectory(atPath: directory.path)) ?? []).sorted()
    }

    static func labels(_ sha256: String, _ indices: ClosedRange<Int64>, size: Int64 = 4) -> [String] {
        indices.map { "\(sha256)/\($0)/\(size)" }
    }

    // MARK: handed to the system, finalized by a later pass (P3)

    @Test func aBlobHandedToTheSystemStaysUploadingAndALaterPassFinalizesIt() throws {
        let id = try sealedCapture(F.abc)
        let sending = sender()
        let engine = engine(sending)

        #expect(try engine.run(allowLarge: true) == .synced())

        #expect(try states() == [F.abcSHA: .uploading])
        #expect(finalizes(F.abcSHA) == 0)
        #expect(try commitState(id) == .held)
        // A Blob of one chunk goes from its own file and takes no chunk file (P7).
        #expect(tasks.going.map(\.file) == [store.files.file(F.abcSHA)])
        #expect(tasks.labels == ["\(F.abcSHA)/0/4"])
        #expect(chunkFiles().isEmpty)

        tasks.run(through: hub, to: sending)
        #expect(passes.value == 1)
        #expect(try engine.run(allowLarge: true) == .synced())

        #expect(hub.stored[F.abcSHA] == Data(F.abc.utf8))
        #expect(finalizes(F.abcSHA) == 1)
        #expect(try store.sync.uploads().isEmpty)
        #expect(try commitState(id) == .settled)
    }

    @Test func atMostFourChunkFilesWaitAndAChunkInFlightIsNotSentTwice() throws {
        _ = try sealedCapture(F.nist448)
        let sending = sender()
        let engine = engine(sending)

        #expect(try engine.run(allowLarge: true) == .synced())
        #expect(tasks.labels == Self.labels(F.nist448SHA, 0...3))
        #expect(chunkFiles() == (0...3).map { "\(F.nist448SHA)-\($0)-4" })
        let bytes = Array(F.nist448.utf8)
        for one in tasks.going {
            let index = Int(try #require(one.task.label.split(separator: "/").dropFirst().first.flatMap { Int($0) }))
            #expect(try Data(contentsOf: one.file) == Data(bytes[(index * 4)..<(index * 4 + 4)]))
            #expect(one.file.deletingLastPathComponent().standardizedFileURL == directory.standardizedFileURL)
        }

        #expect(try engine.run(allowLarge: true) == .synced())
        #expect(tasks.labels == Self.labels(F.nist448SHA, 0...3))
        #expect(tasks.cancelled.isEmpty)

        tasks.run(Array(tasks.going.prefix(2)), through: hub, to: sending)
        #expect(chunkFiles() == (2...3).map { "\(F.nist448SHA)-\($0)-4" })
        #expect(try engine.run(allowLarge: true) == .synced())
        #expect(tasks.labels == Self.labels(F.nist448SHA, 2...5))

        for _ in 0..<6 {
            if try store.sync.uploads().isEmpty { break }
            tasks.run(through: hub, to: sending)
            _ = try engine.run(allowLarge: true)
        }
        #expect(hub.stored[F.nist448SHA] == Data(F.nist448.utf8))
        #expect(finalizes(F.nist448SHA) == 1)
        #expect(chunkFiles().isEmpty)
        #expect(tasks.going.isEmpty)
    }

    @Test func aChunkFileNoTaskSendsGoesAsAPassStarts() throws {
        _ = try sealedCapture(F.nist448)
        let sending = sender()
        let engine = engine(sending)
        #expect(try engine.run(allowLarge: true) == .synced())
        let stray = directory.appending(path: "\(F.abcSHA)-0-4")
        try Data("stray".utf8).write(to: stray)
        tasks.drop(Array(tasks.going.prefix(1)))

        #expect(try engine.run(allowLarge: true) == .synced())

        #expect(!FileManager.default.fileExists(atPath: stray.path))
        #expect(chunkFiles() == (0...3).map { "\(F.nist448SHA)-\($0)-4" })
        #expect(tasks.labels == Self.labels(F.nist448SHA, 1...3) + ["\(F.nist448SHA)/0/4"])
    }

    // MARK: a task that is not the request a pass would make now goes (P7)

    @Test func aTaskForAnotherHubURLGoesAndIsMadeAgain() throws {
        _ = try sealedCapture(F.nist448)
        let sending = sender()
        #expect(try engine(sending).run(allowLarge: true) == .synced())

        #expect(try engine(sending, client(Self.otherURL)).run(allowLarge: true) == .synced())

        #expect(tasks.cancelled.map(\.label) == Self.labels(F.nist448SHA, 0...3))
        #expect(tasks.labels == Self.labels(F.nist448SHA, 0...3))
        #expect(tasks.going.allSatisfy { $0.task.url?.host == "hub.other.test" })
    }

    @Test func aTaskWithATokenSinceReplacedGoesAndIsMadeAgain() throws {
        _ = try sealedCapture(F.nist448)
        let sending = sender()
        #expect(try engine(sending).run(allowLarge: true) == .synced())
        hub.token = "newer-token"

        #expect(try engine(sending, client(token: "newer-token")).run(allowLarge: true) == .synced())

        #expect(tasks.cancelled.map(\.label) == Self.labels(F.nist448SHA, 0...3))
        #expect(tasks.going.map(\.task.authorization) == Array(repeating: "Bearer newer-token", count: 4))
    }

    @Test func aTaskOfAnotherChunkSizeGoesAndTheChunksAreCutAgain() throws {
        _ = try sealedCapture(F.nist448)
        let sending = sender()
        #expect(try engine(sending).run(allowLarge: true) == .synced())
        let restarted = FakeHub(chunkSize: 8)

        #expect(try engine(sending, client(through: restarted)).run(allowLarge: true) == .synced())

        #expect(tasks.cancelled.map(\.label) == Self.labels(F.nist448SHA, 0...3))
        #expect(tasks.labels == Self.labels(F.nist448SHA, 0...3, size: 8))
        #expect(try tasks.going.map { try Data(contentsOf: $0.file).count } == [8, 8, 8, 8])
    }

    @Test func theTasksOfABlobThatIsNotUploadingGoWithTheirFiles() throws {
        _ = try sealedCapture(F.nist448)
        let sending = sender()
        #expect(try engine(sending).run(allowLarge: true) == .synced())

        sending.sweep(keeping: try store.sync.uploads(), for: client())
        #expect(tasks.cancelled.isEmpty)
        #expect(chunkFiles().count == 4)

        sending.sweep(keeping: try store.sync.uploads().filter { $0.state != .uploading }, for: client())
        #expect(tasks.cancelled.map(\.label) == Self.labels(F.nist448SHA, 0...3))
        #expect(chunkFiles().isEmpty)
    }

    @Test func anOutcomeOnlyTheUserCanMendLeavesNoTaskGoing() throws {
        _ = try sealedCapture(F.nist448)
        let sending = sender()
        #expect(try engine(sending).run(allowLarge: true) == .synced())
        let other = FakeHub(hubID: F.otherHubID)

        #expect(try engine(sending, client(through: other)).run(allowLarge: true) == .wrongHub)

        #expect(tasks.going.isEmpty)
        #expect(chunkFiles().isEmpty)

        // A kept stop answers the next pass without the Hub and still leaves nothing going.
        tasks.start(try client().chunkRequest(sha256: F.nist448SHA, index: 0), file: store.files.file(F.nist448SHA),
                    label: "\(F.nist448SHA)/0/4", cheapOnly: false)
        #expect(try engine(sending).run(allowLarge: true) == .wrongHub)
        #expect(tasks.going.isEmpty)
    }

    // MARK: the 50 MB rule is the system's (P8)

    @Test func theChunksOfABlobOverTheLargeSizeWaitForANetworkThatIsNotExpensiveUnlessTheUserLetsThemGo() throws {
        _ = try sealedCapture(F.abc, F.nist448)
        let sending = sender(largeBlobBytes: 10)
        let engine = engine(sending, largeBlobBytes: 10)

        #expect(try engine.run(allowLarge: true) == .synced())
        let cheap = Dictionary(tasks.going.map { ($0.task.label, $0.task.cheapOnly) }, uniquingKeysWith: { first, _ in first })
        #expect(cheap["\(F.abcSHA)/0/4"] == false)
        #expect(Self.labels(F.nist448SHA, 0...3).map { cheap[$0] } == [true, true, true, true])

        largeOnAnyNetwork.value = true
        #expect(try engine.run(allowLarge: true) == .synced())

        #expect(tasks.cancelled.map(\.label) == Self.labels(F.nist448SHA, 0...3))
        #expect(tasks.going.allSatisfy { !$0.task.cheapOnly })
        #expect(Set(tasks.labels) == Set(Self.labels(F.nist448SHA, 0...3) + ["\(F.abcSHA)/0/4"]))
    }

    @Test func largeBlobsGoOverAnExpensiveNetworkOnlyOnceTheUserSaysSo() {
        let kept = AlarmSchedulerTests.Store()
        let settings = TransferSettings(store: kept)
        #expect(!settings.largeOnAnyNetwork())

        settings.setLargeOnAnyNetwork(true)

        #expect(TransferSettings(store: kept).largeOnAnyNetwork())
        #expect(TransferSettings.largeOnAnyNetworkKey == "large_blobs_on_metered")
    }

    // MARK: the answers, judged by HubClient.judge (P4)

    @Test func judgeTakesAnAnswerByTheRulesOfEveryAnswer() throws {
        let hubID = [HubClient.hubIDHeader: FakeHub.hubID]
        #expect(throws: HubTrouble.self) { try client().judge(HubResponse(status: 204)) }
        do {
            _ = try client().judge(HubResponse(status: 204, headers: [HubClient.hubIDHeader: F.otherHubID]))
            Issue.record("an answer of another Hub was taken")
        } catch HubTrouble.otherHub(let from) {
            #expect(from == F.otherHubID)
        }
        guard case .ok = try client().judge(HubResponse(status: 204, headers: hubID)) else {
            Issue.record("a 204 of the Hub was refused")
            return
        }
        let body = Data(#"{"code":"unauthorized","message":"no"}"#.utf8)
        guard case .refused(let refused) = try client().judge(HubResponse(status: 401, headers: hubID, body: body)) else {
            Issue.record("a 401 was taken")
            return
        }
        #expect(refused.status == 401)
        #expect(refused.code == .unauthorized)
        let request = try client().chunkRequest(sha256: F.abcSHA, index: 3)
        #expect(request.method == "PUT")
        #expect(request.url.absoluteString == "http://hub.test/v1/blobs/uploads/\(F.abcSHA)/chunks/3")
        #expect(request.headers["Authorization"] == "Bearer \(FakeHub.token)")
        #expect(request.headers["CampusLife-Contract"] == "1")
        #expect(request.headers["Content-Type"] == "application/octet-stream")
        #expect(request.body == nil)
    }

    @Test func aChunkTheHubFoundDifferentMakesThePassHashTheCopyAgain() throws {
        let id = try sealedCapture(F.nist448)
        let sending = sender()
        let engine = engine(sending)
        #expect(try engine.run(allowLarge: true) == .synced())
        hub.once({ $0.method == "PUT" }) { _ in hub.refusal(409, "chunk_mismatch") }
        tasks.run(through: hub, to: sending)
        try Data("not the bytes it was".utf8).write(to: store.files.file(F.nist448SHA))

        _ = try engine.run(allowLarge: true)

        #expect(try store.sync.uploads().isEmpty)
        #expect(!FileManager.default.fileExists(atPath: store.files.file(F.nist448SHA).path))
        #expect(try commitState(id) != .settled)
    }

    @Test func aRefusedTokenOnAChunkTaskStopsThePass() throws {
        _ = try sealedCapture(F.nist448)
        let sending = sender()
        let engine = engine(sending)
        #expect(try engine.run(allowLarge: true) == .synced())
        hub.once({ $0.method == "PUT" }) { _ in hub.refusal(401, "unauthorized") }
        tasks.run(through: hub, to: sending)

        #expect(try engine.run(allowLarge: true) == .unauthorized)
    }

    @Test func aChunkAnsweredWithoutTheHubsIdIsSentAgain() throws {
        _ = try sealedCapture(F.abc)
        let sending = sender()
        let engine = engine(sending)
        #expect(try engine.run(allowLarge: true) == .synced())
        let task = try #require(tasks.going.first)
        tasks.drop([task])
        sending.finished(task.task, answer: HubResponse(status: 502))

        #expect(try engine.run(allowLarge: true) == .synced())

        #expect(tasks.labels == ["\(F.abcSHA)/0/4"])
        #expect(try states() == [F.abcSHA: .uploading])
    }

    // MARK: a pass the system woke the app for (P6)

    @Test func aPassAskedToStopEndsBeforeThePullsNextPage() throws {
        let first = UUID().uuidString.lowercased()
        hub.write("item", first, ["id": .string(first)])
        hub.once({ $0.path == "/v1/changes" }) { _ in
            hub.response(
                200,
                #"{"hub_id":"\#(F.hubID)","epoch":"\#(F.epoch)","changes":[{"entity":"item","id":"\#(first)","rev":1,"#
                    + #""deleted":false,"data":{"id":"\#(first)"}}],"next_since":1,"has_more":true}"#
            )
        }
        let asked = PassCount()
        let stopped = try engine(sender()).run(allowLarge: true) {
            asked.add()
            return asked.value > 1
        }

        #expect(stopped == .hubNotReached)
        #expect(hub.asked("GET", "/v1/changes").count == 1)
        #expect(try store.sync.standing()?.cursor == 1)
    }

    // MARK: Fix 1 of #172

    /// A chunk file that cannot be written now, as on a full disk, leaves the Blob uploading for a later pass; the
    /// pass goes on to the other Blobs and the pull.
    @Test func aChunkFileThatCannotBeWrittenLeavesTheBlobUploadingAndThePassGoesOn() throws {
        _ = try sealedCapture(F.nist448)
        _ = try sealedCapture(F.abc)
        try Data("not a directory".utf8).write(to: directory)

        let outcome = try engine(sender()).run(allowLarge: true)

        #expect(outcome == .synced())
        #expect(hub.asked("GET", "/v1/changes").count == 1)
        #expect(try states() == [F.nist448SHA: .uploading, F.abcSHA: .uploading])
        #expect(tasks.labels == ["\(F.abcSHA)/0/4"])
    }

    @Test func theTasksAlreadyGoingStayWhenTheNextChunkFileCannotBeWritten() throws {
        _ = try sealedCapture(F.nist448)
        let sending = sender()
        let engine = engine(sending)
        #expect(try engine.run(allowLarge: true) == .synced())
        let first = tasks.going
        try FileManager.default.removeItem(at: directory)
        try Data("not a directory".utf8).write(to: directory)
        tasks.drop(Array(first.prefix(1)))

        #expect(try engine.run(allowLarge: true) == .synced())

        #expect(tasks.labels == Self.labels(F.nist448SHA, 1...3))
        #expect(tasks.cancelled.isEmpty)
        #expect(try states() == [F.nist448SHA: .uploading])
        #expect(hub.asked("GET", "/v1/changes").count == 2)
    }

    /// A refusal answered to a task made with a token since replaced is not the Hub's word on the new one.
    @Test func aRefusalOfATokenSinceReplacedIsNotTheHubsWordOnTheNewOne() throws {
        _ = try sealedCapture(F.nist448)
        let sending = sender()
        #expect(try engine(sending).run(allowLarge: true) == .synced())
        let old = tasks.going
        tasks.drop(old)
        hub.token = "newer-token"
        let refused = Data(#"{"code":"unauthorized","message":"an old token"}"#.utf8)
        for one in old {
            sending.finished(one.task, answer: HubResponse(status: 401, headers: [HubClient.hubIDHeader: FakeHub.hubID], body: refused))
        }

        #expect(try engine(sending, client(token: "newer-token")).run(allowLarge: true) == .synced())

        #expect(tasks.going.map(\.task.authorization) == Array(repeating: "Bearer newer-token", count: 4))
    }

    /// Decision 14: a Blob over the large size waits; one of exactly that size does not.
    @Test func aBlobOfExactlyTheLargeSizeGoesOverAnyNetworkAndOneByteOverWaits() throws {
        _ = try sealedCapture(F.nist448)
        #expect(try engine(sender(largeBlobBytes: 56), largeBlobBytes: 56).run(allowLarge: true) == .synced())
        #expect(tasks.going.count == 4)
        #expect(tasks.going.allSatisfy { !$0.task.cheapOnly })

        #expect(try engine(sender(largeBlobBytes: 55), largeBlobBytes: 55).run(allowLarge: true) == .synced())
        #expect(tasks.going.count == 4)
        #expect(tasks.going.allSatisfy { $0.task.cheapOnly })
    }

    @Test func aBlobOfExactlyOneChunkGoesFromItsOwnFile() throws {
        _ = try sealedCapture("abcd")

        #expect(try engine(sender()).run(allowLarge: true) == .synced())

        #expect(tasks.going.map(\.file) == (try store.sync.uploads()).map(\.file))
        #expect(chunkFiles().isEmpty)
    }

    /// A chunk file that cannot be written though its folder is there, in the middle of a send: the Blob's chunks after
    /// it are not made, and the task this send already started stays. A folder in the chunk file's place makes the
    /// write fail even as root; the send is called alone, as a pass's sweep would take that folder away.
    @Test func aChunkFileThatCannotBeWrittenMidSendStopsThatBlobAndKeepsTheTaskBeforeIt() throws {
        _ = try sealedCapture(F.nist448)
        let upload = try #require(try store.sync.uploads().first)
        let blocked = directory.appending(path: "\(F.nist448SHA)-1-4", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: blocked, withIntermediateDirectories: true)
        try Data("x".utf8).write(to: blocked.appending(path: "inside"))

        let sent = try sender().send([0, 1, 2, 3], of: upload, chunkSize: 4, to: client())

        guard case .inFlight = sent else {
            Issue.record("a chunk file that cannot be written gave \(sent)")
            return
        }
        #expect(tasks.labels == ["\(F.nist448SHA)/0/4"])
        #expect(tasks.cancelled.isEmpty)
        #expect(chunkFiles() == ["\(F.nist448SHA)-0-4", "\(F.nist448SHA)-1-4"])
    }
}
