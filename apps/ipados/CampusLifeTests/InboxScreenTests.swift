import CampusLifeKit
import Foundation
import Testing
import Wire

@testable import CampusLife

/// The Inbox screen's model (#16 PR8 decision 12), as Android's InboxScreenTest checks it below the drawing: which
/// decisions a card takes, what it says, the badge, the editor's ways out, and the evidence that opens a page.
@MainActor
final class InboxScreenTests {
    static let hub = "c56a4180-65aa-42ec-a945-5fd21dec0538"
    static let epoch = "e4eaaaf2-d142-41ff-9e1f-2b3c4d5e6f70"
    static let item = "16fd2706-8baf-433b-82eb-8c7fada847da"
    static let sha = "2c26b46b68ffc68ff99b453c1d30413413422d706483bfa0f98a5e886266e7ae"

    /// Work held until the test runs it, as a pass holding the store holds it.
    final class Held: @unchecked Sendable {
        private let lock = NSLock()
        private var jobs: [@Sendable () -> Void] = []

        var count: Int {
            lock.lock()
            defer { lock.unlock() }
            return jobs.count
        }

        func add(_ job: @escaping @Sendable () -> Void) {
            lock.lock()
            jobs.append(job)
            lock.unlock()
        }

        func runAll() {
            lock.lock()
            let taken = jobs
            jobs = []
            lock.unlock()
            taken.forEach { $0() }
        }
    }

    let root: URL
    let db: StoreDatabase
    let sync: SyncStore
    let review: Review
    let now: StoreWork
    var rev: Int64 = 0

    init() throws {
        let root = FileManager.default.temporaryDirectory.appending(path: "inbox-\(UUID().uuidString)", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        let db = try StoreDatabase(path: root.appending(path: "store.db").path)
        let sync = SyncStore(
            db: db, files: BlobFiles(directory: root.appending(path: "blobs", directoryHint: .isDirectory)),
            copies: HubCopies(directory: root.appending(path: "copies", directoryHint: .isDirectory), now: { 0 }),
            now: { try! Instant(parsing: "2026-03-02T01:00:00.000Z") }
        )
        try sync.knowHub(hubID: Self.hub, epoch: Self.epoch)
        self.root = root
        self.db = db
        self.sync = sync
        review = Review(db: db)
        now = StoreWork(gate: Ungated(), run: { $0() })
    }

    deinit {
        try? FileManager.default.removeItem(at: root)
    }

    func screen(_ work: StoreWork? = nil) -> InboxScreen {
        InboxScreen(
            review: review, excerpts: Excerpts(open: { _, _, _ in .unavailable(.offline) }, clears: { 0 }),
            work: work ?? now, fetch: now
        )
    }

    func pull(_ entity: EntityName, _ data: [String: JSONValue]) throws -> String {
        guard case .string(let id)? = data["id"] else { throw StoreError.refused("no id") }
        rev += 1
        try sync.beginPull()
        let page = ChangesPage(
            hubID: Self.hub, epoch: Self.epoch, changes: [Change(entity: entity, id: id, rev: rev, deleted: false, data: data)],
            nextSince: rev, hasMore: false
        )
        try sync.applyPage(try ReceivedPage(try WireJSON.encode(page)))
        return id
    }

    func suggestion(
        _ proposed: [String: JSONValue], action: String = "create_item", id: String = UUID().uuidString.lowercased(),
        evidence: [JSONValue] = [], conflictsWith: [String]? = nil, state: String = "open"
    ) throws -> String {
        var row: [String: JSONValue] = [
            "id": .string(id), "source_artifact_id": .string("7a6b5c4d-3e2f-4a1b-9c8d-7e6f5a4b3c2d"), "action": .string(action),
            "proposed": .object(proposed), "evidence": .array(evidence), "fingerprint": .string(Self.sha), "state": .string(state),
        ]
        if let conflictsWith { row["conflicts_with"] = .array(conflictsWith.map { .string($0) }) }
        return try pull(.suggestion, row)
    }

    static func note(_ title: String) -> [String: JSONValue] {
        ["kind": .string("note"), "title": .string(title), "fields": .object([:])]
    }

    func capture() throws -> String {
        let id = UUID().uuidString.lowercased()
        return try pull(.capture, [
            "id": .string(id), "device_id": .string("6f1e2d3c-4b5a-4968-8776-5e4d3c2b1a09"),
            "created_at": .string("2026-03-02T00:30:00.000Z"), "origin": .object(["type": .string("manual")]),
        ])
    }

    func queued() throws -> Int64 {
        try sync.backlog().pendingMutations
    }

    func card(_ screen: InboxScreen, _ id: String) throws -> Review.Card {
        try #require(screen.shown?.card(id))
    }

    /// Two presses before the store answers the first queue one decision: the second is held back at the press.
    @Test func twoPressesOfAcceptQueueOneMutation() throws {
        let id = try suggestion(Self.note("메모"))
        let held = Held()
        let screen = screen(StoreWork(gate: Ungated(), run: { held.add($0) }))
        screen.reload()
        held.runAll()
        let shown = try card(screen, id)

        screen.accept(shown)
        screen.accept(shown)
        screen.dismiss(shown)

        #expect(held.count == 1)
        #expect(!screen.decides(shown))
        held.runAll()
        #expect(try queued() == 1)
        #expect(try review.shown().card(shown.id)?.decision == .sending)
    }

    @Test func aCardWaitingToBeSentIsLockedAndARefusedOneIsDecidedAgain() throws {
        let id = try suggestion(Self.note("메모"))
        let screen = screen()
        screen.reload()

        screen.accept(try card(screen, id))

        #expect(try card(screen, id).decision == .sending)
        #expect(!screen.decides(try card(screen, id)))
        #expect(screen.pressed.isEmpty)

        let batch = try sync.nextBatch()
        try sync.onResults(batch.map { MutationResult(mutationID: $0.mutationID, result: .rejected, reason: .schema) })
        screen.reload()

        let refused = try card(screen, id)
        #expect(screen.decides(refused))
        #expect(CardRow.line(refused.decision)?.hasPrefix("Hub가 받지 않았습니다") == true)
    }

    /// A card is accepted as proposed only when the proposal keeps the contract's rules; else the editor says why.
    @Test func aCardWhoseProposalBreaksItsItemsOrderIsNotAcceptedAsProposed() throws {
        _ = try pull(.item, [
            "id": .string(Self.item), "kind": .string("event"), "schema_version": .integer(1), "title": .string("박람회"),
            "starts_at": .string("2026-03-09T01:00:00.000Z"), "ends_at": .string("2026-03-09T03:00:00.000Z"), "fields": .object([:]),
            "rev": .integer(1),
        ])
        let broken = try suggestion([
            "entity": .string("item"), "id": .string(Self.item),
            "set": .object(["starts_at": .object(["from": .string("2026-03-09T01:00:00.000Z"), "to": .string("2026-03-09T04:00:00.000Z")])]),
        ], action: "patch_item")
        let fine = try suggestion(Self.note("메모"))
        let unknown = try suggestion(["ids": .array([.string(Self.item)])], action: "merge_items")
        let screen = screen()
        screen.reload()

        #expect(!screen.acceptsAsProposed(try card(screen, broken)))
        #expect(screen.acceptsAsProposed(try card(screen, fine)))
        #expect(!screen.acceptsAsProposed(try card(screen, unknown)))
        #expect(screen.decides(try card(screen, unknown)))
    }

    /// #16 PR8 decision 12: a card whose pair was accepted says so, and is still decided on its own.
    @Test func aCardWhosePairWasAcceptedSaysSo() throws {
        let first = UUID().uuidString.lowercased()
        let second = UUID().uuidString.lowercased()
        _ = try suggestion(Self.note("시험 3월 20일"), id: first, conflictsWith: [second])
        _ = try suggestion(Self.note("시험 3월 27일"), id: second, conflictsWith: [first])
        let screen = screen()
        screen.reload()
        #expect(CardRow.pairLine(try card(screen, first)) == nil)

        screen.accept(try card(screen, second))

        #expect(CardRow.pairLine(try card(screen, first)) == "짝을 수락함")
        #expect(screen.decides(try card(screen, first)))
    }

    @Test func theBadgeCountsTheCardsAndCapturesThatWaitOnTheUserNotThoseOnTheirWay() throws {
        let decided = try suggestion(Self.note("메모 1"))
        _ = try suggestion(Self.note("메모 2"))
        let made = try capture()
        _ = try capture()
        let screen = screen()
        screen.reload()
        #expect(screen.waiting == 4)

        screen.accept(try card(screen, decided))
        screen.make(try #require(screen.captures.first { $0.id == made }), title: "공지", kind: .announcement)

        #expect(screen.waiting == 2)
    }

    /// #16 PR8a review: leaving the accept form with an unsaved change asks first; with none it leaves at once.
    @Test func closingTheAcceptFormAsksOnlyWhenSomethingChanged() throws {
        let id = try suggestion(Self.note("메모"))
        let screen = screen()
        screen.reload()
        var left = 0
        let editor = try #require(AcceptEditor(card: try card(screen, id), leave: { left += 1 }))

        editor.requestClose()
        #expect(left == 1)

        editor.changes[.title] = .text("메모 (고침)")
        editor.requestClose()
        #expect(editor.asking)
        #expect(left == 1)
        editor.keepEditing()
        #expect(!editor.asking)

        editor.changes[.title] = .text("메모")
        editor.requestClose()
        #expect(left == 2)

        editor.changes[.title] = .text("메모 (고침)")
        editor.requestClose()
        editor.discard()
        #expect(left == 3)
    }

    /// The accept form shows what goes out of each cell, and the rule a change breaks.
    @Test func theAcceptFormShowsWhatGoesOutAndWhyItCannot() throws {
        let id = try suggestion([
            "kind": .string("event"), "title": .string("박람회"), "starts_at": .string("2026-03-09T01:00:00.000Z"), "fields": .object([:]),
        ])
        let screen = screen()
        screen.reload()
        let editor = try #require(AcceptEditor(card: try card(screen, id), leave: {}))

        #expect(editor.value(.startsAt) == .when(try CalendarDate(parsing: "2026-03-09"), try WallTime(parsing: "10:00")))
        editor.changes[.url] = .text("example.com")
        #expect(editor.judged == .invalid(.url, .url))
    }

    /// #16 PR8 decision 12: evidence opens a page in "Hub의 자료" only for a pdf_page, as on Android.
    @Test func onlyAPDFPageOpens() {
        #expect(InboxScreen.opens(.pdfPage(blob: Self.sha, page: 2, box: nil)))
        #expect(!InboxScreen.opens(.docPath(blob: Self.sha, headingPath: ["제목"], blockIndex: 0)))
        #expect(!InboxScreen.opens(.webSnapshot(blob: Self.sha, url: "https://example.invalid/", anchor: nil)))
        #expect(!InboxScreen.opens(.slide(blob: Self.sha, slide: 3, shape: nil)))
        #expect(!InboxScreen.opens(.document(blob: Self.sha)))
    }
}
