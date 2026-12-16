import CampusLifeKit
import Foundation
import Testing
import UIKit
import Wire

@testable import CampusLife

/// #16 PR6 6a in the app: real background sessions sending to a server on 127.0.0.1, and the wiring from the system's
/// calls (the app delegate, a session's last event, the wake) to the pass the app runs.
@MainActor
@Suite(.serialized)
final class ChunkTasksTests {
    nonisolated static let hubID = "c56a4180-65aa-42ec-a945-5fd21dec0538"
    nonisolated static let sha = String(repeating: "ab", count: 32)
    nonisolated static let token = "chunk-token"

    let directory: URL

    init() throws {
        directory = FileManager.default.temporaryDirectory.appending(path: "chunks-\(UUID().uuidString)", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    }

    deinit {
        try? FileManager.default.removeItem(at: directory)
    }

    func eventually(seconds: Int = 30, _ check: () -> Bool) async -> Bool {
        for _ in 0..<(seconds * 20) {
            if check() { return true }
            try? await Task.sleep(for: .milliseconds(50))
        }
        return check()
    }

    /// What each ended task brought back.
    final class Ends: @unchecked Sendable {
        private let lock = NSLock()
        private var ended: [(task: ChunkTask, answer: HubResponse?)] = []

        var all: [(task: ChunkTask, answer: HubResponse?)] {
            lock.lock()
            defer { lock.unlock() }
            return ended
        }

        func add(_ task: ChunkTask, _ answer: HubResponse?) {
            lock.lock()
            ended.append((task, answer))
            lock.unlock()
        }
    }

    func session() -> URLSessionChunkTasks {
        URLSessionChunkTasks(identifier: "campuslife.tests.\(UUID().uuidString)") { _ in }
    }

    func blob(_ text: String) throws -> URL {
        let file = directory.appending(path: "blob-\(UUID().uuidString)", directoryHint: .notDirectory)
        try Data(text.utf8).write(to: file)
        return file
    }

    func hub(_ server: LoopbackServer) -> HubClient {
        HubClient(base: server.url, hubID: Self.hubID, token: Self.token, transport: URLSessionTransport())
    }

    // MARK: the background sessions

    @Test func aRealBackgroundSessionSendsEachChunkFileAndItsEndTakesTheFileAway() async throws {
        let server = try LoopbackServer { _ in .answer(status: 204, headers: [HubClient.hubIDHeader: Self.hubID], body: "") }
        let ends = Ends()
        let tasks = session()
        let files = directory.appending(path: "upload-chunks", directoryHint: .isDirectory)
        let sender = BackgroundChunkSender(tasks: tasks, directory: files, largeOnAnyNetwork: { false }, requestPass: {})
        _ = tasks.ending { task, answer in
            ends.add(task, answer)
            sender.finished(task, answer: answer)
        }
        let upload = SyncStore.Upload(sha256: Self.sha, size: 10, state: .uploading, file: try blob("0123456789"))

        #expect(try sender.send([0, 1, 2], of: upload, chunkSize: 4, to: hub(server)) == .inFlight)

        #expect(await eventually { ends.all.count == 3 }, "\(ends.all.count) of 3 ended")
        #expect(ends.all.map(\.task.label).sorted() == (0...2).map { "\(Self.sha)/\($0)/4" })
        #expect(ends.all.allSatisfy { $0.answer?.status == 204 && $0.answer?.header(HubClient.hubIDHeader) == Self.hubID })
        #expect(await eventually { ((try? FileManager.default.contentsOfDirectory(atPath: files.path)) ?? ["?"]).isEmpty })
        #expect(Set(server.requests) == ["0123", "4567", "89"])
        let lines = Set(server.requestHeads.compactMap { $0.split(separator: "\r\n").first.map(String.init) })
        #expect(lines == Set((0...2).map { "PUT /v1/blobs/uploads/\(Self.sha)/chunks/\($0) HTTP/1.1" }))
        #expect(server.requestHeads.allSatisfy { $0.lowercased().contains("authorization: bearer \(Self.token)") })
        #expect(try sender.send([], of: upload, chunkSize: 4, to: hub(server)) == .sent)
    }

    @Test func theTaskListSaysWhatEachTaskWasMadeWithAndACancelledTaskEndsWithNoAnswer() async throws {
        let server = try LoopbackServer { _ in
            .trickle(status: 204, headers: [HubClient.hubIDHeader: Self.hubID], length: 600, each: 1, pause: 0.1)
        }
        let ends = Ends()
        let tasks = session().ending { ends.add($0, $1) }
        let file = try blob("0123")

        tasks.start(try hub(server).chunkRequest(sha256: Self.sha, index: 0), file: file, label: "\(Self.sha)/0/4", cheapOnly: true)
        tasks.start(try hub(server).chunkRequest(sha256: Self.sha, index: 1), file: file, label: "\(Self.sha)/1/4", cheapOnly: false)

        #expect(await eventually { tasks.tasks().count == 2 })
        let listed = tasks.tasks().sorted { $0.label < $1.label }
        #expect(listed.map(\.label) == ["\(Self.sha)/0/4", "\(Self.sha)/1/4"])
        #expect(listed.map(\.cheapOnly) == [true, false])
        #expect(listed.map(\.authorization) == ["Bearer \(Self.token)", "Bearer \(Self.token)"])
        #expect(listed.map { $0.url?.path } == (0...1).map { "/v1/blobs/uploads/\(Self.sha)/chunks/\($0)" })
        #expect(Set(listed.map(\.id)).count == 2)

        for task in listed {
            tasks.cancel(task)
        }

        #expect(await eventually { ends.all.count == 2 })
        #expect(ends.all.allSatisfy { $0.answer == nil })
        #expect(await eventually { tasks.tasks().isEmpty })
    }

    /// Decision 14: the session for the chunks of a large Blob waits for a network that is neither expensive nor
    /// constrained; the other goes over any. Both wake the app when their tasks end.
    @Test func theSessionForLargeBlobsWaitsForANetworkThatIsNotExpensive() {
        let tasks = session()

        #expect(tasks.cheapNetwork.configuration.allowsExpensiveNetworkAccess == false)
        #expect(tasks.cheapNetwork.configuration.allowsConstrainedNetworkAccess == false)
        #expect(tasks.anyNetwork.configuration.allowsExpensiveNetworkAccess == true)
        #expect(tasks.anyNetwork.configuration.allowsConstrainedNetworkAccess == true)
        #expect(tasks.cheapNetwork.configuration.sessionSendsLaunchEvents)
        #expect(tasks.anyNetwork.configuration.sessionSendsLaunchEvents)
        #expect(tasks.cheapNetwork.configuration.identifier != tasks.anyNetwork.configuration.identifier)
    }

    // MARK: the system's calls reach the pass (P6)

    @Test func theAppDelegateTheSystemCallsHoldsItsCompletionUntilTheSessionsEventsCame() async throws {
        let delegate = try #require(UIApplication.shared.delegate)
        let called = Ends()
        let identifier = try #require(URLSessionChunkTasks.shared.anyNetwork.configuration.identifier)
        let selector = #selector(UIApplicationDelegate.application(_:handleEventsForBackgroundURLSession:completionHandler:))
        #expect(delegate.responds(to: selector))

        delegate.application?(UIApplication.shared, handleEventsForBackgroundURLSession: identifier) {
            called.add(ChunkTask(id: 0, label: "completion", url: nil, authorization: nil, cheapOnly: false), nil)
        }
        // SwiftUI answers the call by itself without the adaptor and gives the completion back on its own; the
        // app's delegate hands it to Wake, which holds it.
        #expect(called.all.isEmpty)
        #expect(Wake.shared.holds(identifier))

        URLSessionChunkTasks.shared.urlSessionDidFinishEvents(forBackgroundURLSession: URLSessionChunkTasks.shared.anyNetwork)

        #expect(await eventually(seconds: 10) { called.all.count == 1 })
        #expect(!Wake.shared.holds(identifier))
    }

    /// The time a woken pass asks the system for, held by the test.
    final class HeldTime: BackgroundTime, @unchecked Sendable {
        private let lock = NSLock()
        private let expireAtOnce: Bool
        private var begun = 0
        private var ended: [UIBackgroundTaskIdentifier] = []

        init(expireAtOnce: Bool = false) {
            self.expireAtOnce = expireAtOnce
        }

        var counts: (begun: Int, ended: Int) {
            lock.lock()
            defer { lock.unlock() }
            return (begun, ended.count)
        }

        func begin(expired: @escaping @MainActor @Sendable () -> Void) -> UIBackgroundTaskIdentifier {
            lock.lock()
            begun += 1
            lock.unlock()
            if expireAtOnce { MainActor.assumeIsolated { expired() } }
            return UIBackgroundTaskIdentifier(rawValue: 7)
        }

        func end(_ id: UIBackgroundTaskIdentifier) {
            lock.lock()
            ended.append(id)
            lock.unlock()
        }
    }

    /// The app on UITestHub, which pairs and has no upload endpoint, with a sealed Capture of a Blob over the large size
    /// (here 5 bytes): a pass that allows large Blobs asks the Hub and defers the Blob; one that does not leaves it
    /// waiting for a cheaper network.
    func app(wake: Wake, settings: any SettingsStore = DefaultsStore(defaults: UserDefaults(suiteName: UUID().uuidString)!))
        throws -> (services: AppServices, parts: Parts)
    {
        let launch = try UITestHub.launch("seeded", trouble: nil)
        let parts = try Parts(
            at: launch.directory, deviceName: "시험 iPad", keychainService: launch.keychainService, transports: launch.transports,
            notifications: CountingCenter(), settings: settings, largeBlobBytes: 5
        )
        launch.started(parts)
        let db = try StoreDatabase(path: launch.directory.appending(path: "store.db").path)
        let captures = CaptureOutbox(
            db: db, files: BlobFiles(directory: launch.directory.appending(path: "blobs", directoryHint: .isDirectory)),
            now: { Instant.current() }
        )
        let capture = try captures.open(origin: Origin(type: .camera))
        _ = try captures.addFile(
            captureID: capture, source: InputStream(data: Data("칠판 사진 한 장".utf8)),
            file: CaptureOutbox.NewFile(role: .photo, cloudPolicy: .localOnly, declaredMime: "image/jpeg")
        )
        try captures.seal(captureID: capture)
        return (AppServices(parts: parts, wake: wake), parts)
    }

    func outcome(_ services: AppServices) -> SyncOutcome? {
        try? services.status.last?.get()
    }

    @Test func aWokenPassGivesTheSystemItsCompletionAndSendsLargeBlobs() async throws {
        let time = HeldTime()
        let wake = Wake(time: time)
        let (services, _) = try app(wake: wake)
        let called = Ends()
        wake.hold("campuslife.chunks") { called.add(ChunkTask(id: 0, label: "", url: nil, authorization: nil, cheapOnly: false), nil) }

        wake.finishedEvents("campuslife.chunks")

        #expect(called.all.count == 1)
        #expect(await eventually { outcome(services) != nil })
        #expect(outcome(services) == .synced(largeWaiting: false, deferred: true))
        #expect(await eventually { time.counts.ended == 1 })
        #expect(time.counts.begun == 1)
    }

    @Test func aPassOfTheAppInTheFrontSendsLargeBlobsToo() async throws {
        let (services, _) = try app(wake: Wake(time: HeldTime()))

        services.status.syncNow()

        #expect(await eventually { outcome(services) != nil })
        #expect(outcome(services) == .synced(largeWaiting: false, deferred: true))
    }

    @Test func aWokenPassWhoseTimeRanOutStopsBeforeItsPullAndEndsItsTimeOnce() async throws {
        let time = HeldTime(expireAtOnce: true)
        let wake = Wake(time: time)
        let (services, _) = try app(wake: wake)

        wake.finishedEvents("campuslife.chunks")

        #expect(await eventually { outcome(services) != nil })
        #expect(outcome(services) == .hubNotReached)
        try? await Task.sleep(for: .milliseconds(300))
        #expect(time.counts.begun == 1)
        #expect(time.counts.ended == 1)
    }

    // MARK: the setting and the sender the app makes (P8)

    /// Tasks that never run, to see what the app's sender asks of the system.
    final class HeldTasks: ChunkTasks, @unchecked Sendable {
        private let lock = NSLock()
        private var started: [ChunkTask] = []

        var going: [ChunkTask] {
            lock.lock()
            defer { lock.unlock() }
            return started
        }

        func tasks() -> [ChunkTask] { going }

        func start(_ request: HubRequest, file: URL, label: String, cheapOnly: Bool) {
            lock.lock()
            started.append(ChunkTask(
                id: started.count + 1, label: label, url: request.url, authorization: request.headers["Authorization"],
                cheapOnly: cheapOnly
            ))
            lock.unlock()
        }

        func cancel(_ task: ChunkTask) {
            lock.lock()
            started.removeAll { $0.id == task.id }
            lock.unlock()
        }
    }

    @Test func theLargeFileSettingIsKeptAndReachesTheSenderTheAppMakes() throws {
        let held = HeldTasks()
        let launch = try UITestHub.launch("seeded", trouble: nil)
        let settings = DefaultsStore(defaults: try #require(UserDefaults(suiteName: UUID().uuidString)))
        let transports = Transports(pairing: launch.transports.pairing, hub: launch.transports.hub, chunks: { _ in held })
        let parts = try Parts(
            at: launch.directory, deviceName: "시험 iPad", keychainService: launch.keychainService, transports: transports,
            notifications: CountingCenter(), settings: settings, largeBlobBytes: 5
        )
        let services = AppServices(parts: parts, wake: Wake(time: HeldTime()))
        let hub = HubClient(base: URL(string: "http://127.0.0.1:9/")!, hubID: Self.hubID, token: Self.token, transport: URLSessionTransport())
        let upload = SyncStore.Upload(sha256: Self.sha, size: 10, state: .uploading, file: try blob("0123456789"))
        #expect(!services.status.largeOnAnyNetwork)

        #expect(try parts.sender.send([0], of: upload, chunkSize: 4, to: hub) == .inFlight)
        #expect(held.going.map(\.cheapOnly) == [true])

        services.status.setLargeOnAnyNetwork(true)

        #expect(services.status.largeOnAnyNetwork)
        #expect(services.status.running)
        #expect(TransferSettings(store: settings).largeOnAnyNetwork())
        parts.sender.sweep(keeping: [upload], for: hub)
        #expect(held.going.isEmpty)
        #expect(try parts.sender.send([0], of: upload, chunkSize: 4, to: hub) == .inFlight)
        #expect(held.going.map(\.cheapOnly) == [false])
    }

    @Test func theAppSendsByTheSystemsTasksAndAUITestsHubInThePass() throws {
        let live = try Parts.sender(
            .live, directory: directory, largeBlobBytes: 5, largeOnAnyNetwork: { false }, requestPass: {}
        )
        let launch = try UITestHub.launch("seeded", trouble: nil)
        let tested = try Parts.sender(
            launch.transports, directory: directory, largeBlobBytes: 5, largeOnAnyNetwork: { false }, requestPass: {}
        )

        #expect(live is BackgroundChunkSender)
        #expect(tested is ForegroundChunkSender)
        #expect(FileManager.default.fileExists(atPath: directory.appending(path: "upload-chunks").path))
    }
}
