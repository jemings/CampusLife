import CampusLifeKit
import Foundation
import Testing
import Wire

@testable import CampusLife

/// #168 in the app: the "저장 공간" screen's setting, plan, question and drop, the cleanup after each pass, and an
/// original it dropped opened again from the Hub.
@MainActor
@Suite(.serialized)
final class StorageScreenTests {
    let launch: Launch
    let directory: URL
    let parts: Parts
    let content = "합성 원본"

    init() throws {
        launch = try UITestHub.launch("seeded", trouble: nil)
        directory = launch.directory
        parts = try Self.parts(launch)
        launch.started(parts)
    }

    /// The parts a start of the app makes on what launch holds.
    static func parts(_ launch: Launch) throws -> Parts {
        try Parts(
            at: launch.directory, deviceName: "시험 iPad", keychainService: launch.keychainService, transports: launch.transports,
            notifications: CountingCenter(), settings: DefaultsStore(defaults: UserDefaults(suiteName: UUID().uuidString)!)
        )
    }

    deinit {
        try? FileManager.default.removeItem(at: directory)
    }

    final class Freed {
        var times = 0
    }

    func screen(_ freed: Freed = Freed()) -> StorageScreen {
        StorageScreen(cleanup: parts.cleanup, settings: parts.storageSettings, freed: { freed.times += 1 }, run: { $0() })
    }

    /// A Capture of one file, sent to UITestHub and pulled back.
    func sent() throws {
        _ = try parts.shares.keep(
            origin: Origin(type: .import), text: nil, files: [.bytes(Data(content.utf8), filename: "합성.txt", mime: "text/plain")]
        )
        _ = try parts.link.sync(allowLarge: true)
    }

    var sha256: String {
        var digest = SHA256()
        digest.update(Data(content.utf8))
        return digest.hex()
    }

    var original: URL {
        directory.appending(path: "blobs", directoryHint: .isDirectory).appending(path: sha256, directoryHint: .notDirectory)
    }

    /// The feed row of every Attachment as if the Hub had put it in a backup at at, which UITestHub never does. Between
    /// passes, as all the app does with the store is: the alarms planned again after a Capture read it on their own time, and
    /// two connections lock each other out.
    func backUp(at: String) throws {
        try parts.link.betweenPasses {
            let store = try SQLiteConnection(path: directory.appending(path: "store.db").path)
            try store.execute(script: "PRAGMA busy_timeout = 5000;")
            try store.run("UPDATE entity_cache SET data = json_set(data, '$.backed_up_at', ?) WHERE entity = 'attachment'", [.text(at)])
        }
    }

    @Test func theUserIsWarnedOfWhatIsOnlyOnTheLaptopAndNothingGoesUntilTheyAgree() throws {
        let freed = Freed()
        let screen = screen(freed)
        try sent()
        screen.reload()
        let plan = LocalCleanup.Plan(copies: [sha256], bytes: Int64(content.utf8.count), notBackedUp: [sha256], previousHubOnly: [])
        #expect(screen.plan == plan)
        #expect(screen.asked == nil)

        screen.ask()
        #expect(screen.asked == plan)
        #expect(StorageView.warning(plan).contains("그중 1개는 아직 Hub 백업에 들지 않아 노트북에만 있습니다."))
        screen.cancel()
        #expect(screen.asked == nil)
        #expect(FileManager.default.fileExists(atPath: original.path))
        #expect(freed.times == 0)

        screen.ask()
        screen.free(plan)

        #expect(screen.asked == nil)
        #expect(screen.notice == .freed(LocalCleanup.Dropped(deleted: [sha256], left: [])))
        #expect(screen.plan?.copies == [])
        #expect(freed.times == 1)
        #expect(!FileManager.default.fileExists(atPath: original.path))
        #expect(try parts.captures.recent().isEmpty)
    }

    final class HeldWork: @unchecked Sendable {
        private var jobs: [@Sendable () -> Void] = []

        func run(_ job: @escaping @Sendable () -> Void) {
            jobs.append(job)
        }

        /// The pass ended: what waited runs, and what that asks for too.
        func release() {
            while !jobs.isEmpty { jobs.removeFirst()() }
        }

        func releaseFirst() {
            jobs.removeFirst()()
        }
    }

    func screen(_ held: HeldWork) -> StorageScreen {
        StorageScreen(cleanup: parts.cleanup, settings: parts.storageSettings, freed: {}, run: { held.run($0) })
    }

    /// Two taps while a pass holds the store ask once: a question cancelled does not come back.
    @Test func twoTapsWhileThePassHoldsTheStoreAskOnce() throws {
        try sent()
        let held = HeldWork()
        let screen = screen(held)
        screen.ask()
        screen.ask()
        held.releaseFirst()
        #expect(screen.asked != nil)
        screen.cancel()

        held.release()

        #expect(screen.asked == nil)
    }

    /// The screen says it waits from the tap until the question, and from the answer until the copies went.
    @Test func theScreenSaysItWaitsWhileThePassHoldsTheStore() throws {
        try sent()
        let held = HeldWork()
        let screen = screen(held)
        #expect(!screen.waits)

        screen.ask()
        #expect(screen.waits)
        held.release()
        #expect(!screen.waits)

        screen.free(try #require(screen.asked))
        #expect(screen.waits)
        screen.cancel()
        #expect(screen.waits)
        held.release()
        #expect(!screen.waits)
        #expect(screen.notice == .freed(LocalCleanup.Dropped(deleted: [sha256], left: [])))
    }

    /// The cleanup of the app holds the link's own gate, as the captures do.
    @Test func theCleanupWaitsWhileTheLinkHoldsTheStore() throws {
        let cleanup = parts.cleanup
        let done = DispatchSemaphore(value: 0)
        let waited = try parts.link.betweenPasses { () -> Bool in
            Thread {
                _ = try? cleanup.plan()
                done.signal()
            }.start()
            return done.wait(timeout: .now() + 1) == .timedOut
        }
        #expect(waited)
        #expect(done.wait(timeout: .now() + 30) == .success)
    }

    @Test func theWarningSaysWhatIsOnlyOnThePreviousHubAndThatThereIsNothingToFree() {
        let previous = LocalCleanup.Plan(copies: ["a", "b"], bytes: 2, notBackedUp: [], previousHubOnly: ["a", "b"])
        #expect(StorageView.warning(previous).contains("그중 2개는 이전 Hub에만 있습니다."))
        #expect(!StorageView.warning(previous).contains("노트북에만"))
        #expect(StorageView.warning(LocalCleanup.Plan(copies: [], bytes: 0, notBackedUp: [], previousHubOnly: [])) == "지울 원본이 없습니다.")
    }

    @Test func theRetentionSetOnTheScreenIsKeptAndIsTheOneTheCleanupCounts() throws {
        let screen = screen()
        #expect(screen.retentionDays == 7)
        try sent()
        try backUp(at: try Instant(millisecondsSinceEpoch: Instant.current().millisecondsSinceEpoch - 10 * 86_400_000).text)

        screen.setRetentionDays(30)
        #expect(screen.retentionDays == 30)
        #expect(self.screen().retentionDays == 30)
        _ = try parts.link.sync(allowLarge: true)
        #expect(FileManager.default.fileExists(atPath: original.path))

        screen.setRetentionDays(9)
        _ = try parts.link.sync(allowLarge: true)
        #expect(!FileManager.default.fileExists(atPath: original.path))
    }

    @Test func aPassDropsWhatIsBackedUpLongEnoughAndWhatNoRowNamesAndKeepsItsOutcome() throws {
        try sent()
        let unnamed = original.deletingLastPathComponent().appending(path: String(repeating: "0", count: 64))
        try Data("left".utf8).write(to: unnamed)
        try backUp(at: "2026-03-02T01:00:00.000Z")

        #expect(try parts.link.sync(allowLarge: true) == .synced())

        #expect(!FileManager.default.fileExists(atPath: original.path))
        #expect(!FileManager.default.fileExists(atPath: unnamed.path))
        #expect(try parts.captures.recent().isEmpty)
    }

    /// A cleanup that cannot delete is no trouble of the pass, and the next pass finishes it.
    @Test func aCleanupThatFailsLeavesThePassAsItWasAndTheNextPassFinishesIt() throws {
        try sent()
        try backUp(at: "2026-03-02T01:00:00.000Z")
        let blobs = original.deletingLastPathComponent()
        try FileManager.default.setAttributes([.posixPermissions: 0o500], ofItemAtPath: blobs.path)
        defer { try? FileManager.default.setAttributes([.posixPermissions: 0o700], ofItemAtPath: blobs.path) }

        #expect(try parts.link.sync(allowLarge: true) == .synced())
        #expect(FileManager.default.fileExists(atPath: original.path))

        try FileManager.default.setAttributes([.posixPermissions: 0o700], ofItemAtPath: blobs.path)
        #expect(try parts.link.sync(allowLarge: true) == .synced())
        #expect(!FileManager.default.fileExists(atPath: original.path))
    }

    /// The link is in the Keychain, so passes go on over a database lost and made anew: the original it named, sent to no
    /// Hub yet, stays.
    @Test func anOriginalOutlivesADatabaseThatWasLost() throws {
        _ = try parts.shares.keep(
            origin: Origin(type: .import), text: nil, files: [.bytes(Data(content.utf8), filename: "합성.txt", mime: "text/plain")]
        )
        try FileManager.default.removeItem(at: directory.appending(path: "store.db"))
        let again = try Self.parts(launch)

        #expect(try again.link.sync(allowLarge: true) == .synced())

        #expect(try again.captures.recent().isEmpty)
        #expect(try String(contentsOf: original, encoding: .utf8) == content)
    }

    /// A database that does not read stops the start: no pass runs, and nothing goes.
    @Test func aCorruptDatabaseStopsTheStartAndKeepsTheOriginals() throws {
        _ = try parts.shares.keep(
            origin: Origin(type: .import), text: nil, files: [.bytes(Data(content.utf8), filename: "합성.txt", mime: "text/plain")]
        )
        let store = directory.appending(path: "store.db")
        try FileManager.default.removeItem(at: store)
        try Data(repeating: UInt8(ascii: "x"), count: 8192).write(to: store)

        guard case .failure(let error) = Result(catching: { try Self.parts(launch) }) else {
            Issue.record("the app starts on a corrupt database")
            return
        }
        #expect(error is SQLiteError)

        #expect(FileManager.default.fileExists(atPath: original.path))
    }

    /// The done criterion of #168: a dropped original opens again as a copy fetched from the Hub.
    @Test func anOriginalDroppedOpensAgainFromTheHub() throws {
        try sent()
        #expect(try parts.materials.open(sha256) == .ready(original))
        let screen = screen()
        screen.ask()
        screen.free(try #require(screen.asked))
        #expect(!FileManager.default.fileExists(atPath: original.path))

        guard case .ready(let copy) = try parts.materials.open(sha256) else {
            Issue.record("the original does not open again")
            return
        }

        #expect(copy.deletingLastPathComponent().lastPathComponent == "hub-copies")
        #expect(try String(contentsOf: copy, encoding: .utf8) == content)
        #expect(!FileManager.default.fileExists(atPath: original.path))
    }

    @Test func theSidebarHasTheStorageScreen() {
        #expect(SidebarSection.storage.title == "저장 공간")
    }
}
