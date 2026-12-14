import CampusLifeKit
import Foundation
import Testing
import Wire

@testable import CampusLife

/// The screens of notes, conflicts and the rejected list: what they show after a reload and what they say after an
/// action, with the store's work run at once on the test's thread.
@MainActor
final class UserDataScreensTests {
    static let hub = "c56a4180-65aa-42ec-a945-5fd21dec0538"
    static let epoch = "e4eaaaf2-d142-41ff-9e1f-2b3c4d5e6f70"

    /// Counts the work that went through it.
    final class Gate: StoreGate, @unchecked Sendable {
        private let lock = NSLock()
        private var count = 0

        var passes: Int {
            lock.lock()
            defer { lock.unlock() }
            return count
        }

        func betweenPasses<T>(_ body: () throws -> T) throws -> T {
            lock.lock()
            count += 1
            lock.unlock()
            return try body()
        }
    }

    let root: URL
    let db: StoreDatabase
    let sync: SyncStore
    let gate: Gate
    let work: StoreWork
    var rev: Int64 = 0

    init() throws {
        let root = FileManager.default.temporaryDirectory.appending(path: "screens-\(UUID().uuidString)", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        let db = try StoreDatabase(path: root.appending(path: "store.db").path)
        let sync = SyncStore(
            db: db, files: BlobFiles(directory: root.appending(path: "blobs", directoryHint: .isDirectory)),
            copies: HubCopies(directory: root.appending(path: "copies", directoryHint: .isDirectory), now: { 0 }),
            now: { try! Instant(parsing: "2026-03-02T01:00:00.000Z") }
        )
        try sync.knowHub(hubID: Self.hub, epoch: Self.epoch)
        let gate = Gate()
        self.root = root
        self.db = db
        self.sync = sync
        self.gate = gate
        work = StoreWork(gate: gate, run: { $0() })
    }

    deinit {
        try? FileManager.default.removeItem(at: root)
    }

    @Test func aNoteMadeOnTheScreenShowsInItsListAndTheScreenSaysItWent() throws {
        let screen = NotesScreen(notes: Notes(data: UserData(db: db)), work: work)
        var made: Bool?

        screen.create(title: "트리 정리", body: "본문") { made = $0 }

        #expect(made == true)
        #expect(screen.notes.map(\.title) == ["트리 정리"])
        #expect(gate.passes >= 2)
    }

    @Test func aNoteWithNoTitleIsNotMadeAndTheScreenSaysWhy() throws {
        let screen = NotesScreen(notes: Notes(data: UserData(db: db)), work: work)
        var made: Bool?

        screen.create(title: "", body: "본문") { made = $0 }

        #expect(made == false)
        #expect(screen.failure != nil)
        #expect(screen.notes.isEmpty)
    }

    @Test func aResolveThatQueuedClosesAndOneThatWouldBreakSaysWhichRule() throws {
        let screen = ConflictsScreen(conflicts: Conflicts(db: db), work: work)
        let live = try cachedEvent(trashed: false)
        let trashed = try cachedEvent(trashed: true)
        try pullRecord(live)
        try pullRecord(trashed)
        screen.reload()
        #expect(screen.records.count == 2)

        var queued: [Bool] = []
        for record in screen.records {
            let choices = Dictionary(uniqueKeysWithValues: record.units.map { ($0.unit, Conflicts.Choice.submitted) })
            screen.resolve(record, choices: choices) { queued.append($0) }
        }

        #expect(queued.count == 2)
        #expect(queued.filter { $0 }.count == 1)
        #expect(screen.notice == .wouldBreak([.endsNeedStart]))
        #expect(screen.records.map(\.state).sorted { "\($0)" < "\($1)" } == [.open, .sending])
    }

    @Test func aRefusedWriteIsListedAndDroppedFromTheScreen() throws {
        let data = UserData(db: db)
        _ = try data.create(ItemData(kind: .course, title: "자료구조", fields: [:]))
        let sent = try #require(try sync.nextBatch().first)
        try sync.onResults([MutationResult(mutationID: sent.mutationID, result: .rejected, reason: .schema)])
        let screen = RejectedScreen(rejected: Rejected(db: db), work: work)
        screen.reload()
        let entry = try #require(screen.entries.first)
        #expect(entry.refusal == .reason(.schema))

        screen.discard(entry)

        #expect(screen.entries.isEmpty)
    }

    @Test func storeWorkRunsBetweenPassesOffTheMainThreadAndAnswersOnIt() async throws {
        let background = StoreWork(gate: gate, run: { DispatchQueue.global().async(execute: $0) })

        let answered: (Bool, Bool) = await withCheckedContinuation { continuation in
            background.perform({ Thread.isMainThread }, then: { result in
                continuation.resume(returning: ((try? result.get()) == false, Thread.isMainThread))
            })
        }

        #expect(answered.0)
        #expect(answered.1)
        #expect(gate.passes == 1)
    }

    // MARK: helpers

    func cachedEvent(trashed: Bool) throws -> String {
        let id = UUID().uuidString.lowercased()
        rev += 1
        var row: [String: JSONValue] = [
            "id": .string(id), "kind": .string("event"), "schema_version": .integer(1), "title": .string("박람회"),
            "fields": .object([:]), "rev": .integer(rev),
            "starts_at": .string("2026-03-02T01:00:00.000Z"), "ends_at": .string("2026-03-02T02:00:00.000Z"),
        ]
        if trashed { row["deleted_at"] = .string("2026-03-01T00:00:00.000Z") }
        try pull(Change(entity: .item, id: id, rev: rev, deleted: false, data: row))
        return id
    }

    func pullRecord(_ id: String) throws {
        rev += 1
        let record = UUID().uuidString.lowercased()
        try pull(Change(entity: .conflictRecord, id: record, rev: rev, deleted: false, data: [
            "id": .string(record), "entity_ref": .string("item:\(id)"),
            "set": .object(["starts_at": .object(["from": .string("2026-03-02T01:00:00.000Z"), "to": .null])]),
        ]))
    }

    func pull(_ changes: Change...) throws {
        try sync.beginPull()
        let page = ChangesPage(hubID: Self.hub, epoch: Self.epoch, changes: changes, nextSince: rev, hasMore: false)
        try sync.applyPage(try ReceivedPage(try WireJSON.encode(page)))
    }
}
