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
        #expect(CardRow.pairLine(try card(screen, first)) == "이 제안과 맞지 않는 제안이 함께 있습니다. 하나씩 결정하세요.")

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

    /// #219 re-review 8: a proposal that breaks a rule is not the user's change; the cell it breaks, mended, is.
    @Test func anAcceptFormOfAProposalThatBreaksARuleIsNotChangedUntilTheUserChangesIt() throws {
        let id = try suggestion([
            "kind": .string("event"), "title": .string("박람회"), "starts_at": .string("2026-03-09T04:00:00.000Z"),
            "ends_at": .string("2026-03-09T03:00:00.000Z"), "fields": .object([:]),
        ])
        let screen = screen()
        screen.reload()
        var left = 0
        let editor = try #require(AcceptEditor(card: try card(screen, id), leave: { left += 1 }))
        #expect(!editor.sends)

        #expect(!editor.isChanged)
        // A text field hands back the text it has as the user only enters it.
        editor.changes[.title] = .text("박람회")
        editor.changes[.placeText] = .text("")
        #expect(!editor.isChanged)
        editor.requestClose()
        #expect(left == 1)

        editor.changes[.title] = .text("박람회 (고침)")
        #expect(editor.isChanged)
        editor.requestClose()
        #expect(editor.asking)
        #expect(left == 1)
    }

    /// #219 re-review of Fix 2: a title cleared first, to be typed again, goes out as proposed for now, and is a change all
    /// the same.
    @Test func aCellClearedFirstIsAChange() throws {
        let id = try suggestion(Self.note("메모"))
        let screen = screen()
        screen.reload()
        var left = 0
        let editor = try #require(AcceptEditor(card: try card(screen, id), leave: { left += 1 }))

        editor.changes[.title] = .text("")

        #expect(editor.isChanged)
        editor.requestClose()
        #expect(editor.asking)
        #expect(left == 0)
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

    /// #16 PR8c review: a card with no pair says nothing of one.
    @Test func aCardWithoutAPairSaysNothingOfOne() throws {
        let id = try suggestion(Self.note("메모"))
        let screen = screen()
        screen.reload()

        #expect(CardRow.pairLine(try card(screen, id)) == nil)
    }

    /// #16 PR8c review: a refused card offers "다시 결정" first, as on Android, and its decisions after it; a decision
    /// queued again asks for it again at the next refusal.
    @Test func aRefusedCardOffersDecidingAgainBeforeItsDecisions() throws {
        let id = try suggestion(Self.note("메모"))
        let screen = screen()
        screen.reload()
        #expect(screen.offersDecisions(try card(screen, id)))
        #expect(!screen.offersAgain(try card(screen, id)))

        screen.accept(try card(screen, id))
        try refuseAll()
        screen.reload()

        let refused = try card(screen, id)
        #expect(screen.offersAgain(refused))
        #expect(!screen.offersDecisions(refused))
        screen.decideAgain(refused)
        #expect(!screen.offersAgain(refused))
        #expect(screen.offersDecisions(refused))

        screen.dismiss(refused)
        try refuseAll()
        screen.reload()
        #expect(screen.offersAgain(try card(screen, id)))
        #expect(!screen.offersDecisions(try card(screen, id)))
    }

    func refuseAll() throws {
        let batch = try sync.nextBatch()
        try sync.onResults(batch.map { MutationResult(mutationID: $0.mutationID, result: .rejected, reason: .schema) })
    }

    /// #16 PR8c review: the sidebar's Inbox row counts what waits in the Inbox; the other rows count their own.
    @Test func theInboxRowsBadgeIsWhatWaitsInTheInbox() throws {
        _ = try suggestion(Self.note("메모 1"))
        _ = try suggestion(Self.note("메모 2"))
        let screen = screen()
        screen.reload()

        #expect(SidebarSection.inbox.badge(inbox: screen.waiting, conflicts: 5, rejected: 7) == 2)
        #expect(SidebarSection.conflicts.badge(inbox: screen.waiting, conflicts: 5, rejected: 7) == 5)
        #expect(SidebarSection.rejected.badge(inbox: screen.waiting, conflicts: 5, rejected: 7) == 7)
        #expect(SidebarSection.materials.badge(inbox: screen.waiting, conflicts: 5, rejected: 7) == 0)
    }

    // MARK: the accept editor

    /// #16 PR8c review, counterexample 1: a date the proposal lacks is not taken as typed text, and a change its cell
    /// does not take is not swallowed as no change.
    @Test func aDateTheProposalLacksIsNotTakenAsTypedText() throws {
        let id = try suggestion(Self.note("메모"))
        let screen = screen()
        screen.reload()
        let editor = try #require(AcceptEditor(card: try card(screen, id), leave: {}))
        #expect(editor.form.cells.contains(.dueAt))
        #expect(editor.value(.dueAt) == .empty)

        editor.changes[.dueAt] = .text("3월 16일")

        #expect(throws: AcceptFormMisuse.self) { try editor.form.edits(editor.changes) }
        #expect(editor.judged != .ok(nil))
        #expect(editor.isChanged)
        #expect(!editor.sends)
    }

    /// #16 PR8c review: each cell is drawn by what it is, so a date the proposal left out is given by picking a day,
    /// and taken back.
    /// #16 PR8c re-review: "고르지 않음" is offered only on a choice the proposal leaves empty, where it does something;
    /// on one the proposal gives, picking it would only snap back to the proposal.
    @Test func noChoiceIsOfferedOnlyWhereTheProposalGivesNone() throws {
        let id = try suggestion([
            "kind": .string("task"), "title": .string("과제 내기"), "fields": .object(["progress": .string("planned")]),
        ])
        let screen = screen()
        screen.reload()
        let editor = try #require(AcceptEditor(card: try card(screen, id), leave: {}))

        #expect(!editor.offersNone(.progress))
        #expect(editor.offersNone(.priority))
    }

    @Test func aDateCellIsADatePickedAndOneTheProposalLacksCanBeGiven() throws {
        let id = try suggestion(Self.note("메모"))
        let screen = screen()
        screen.reload()
        let editor = try #require(AcceptEditor(card: try card(screen, id), leave: {}))
        #expect(AcceptEditor.input(.dueAt) == .when)
        #expect(AcceptEditor.input(.startsAt) == .when)
        #expect(AcceptEditor.input(.endsAt) == .when)
        #expect(AcceptEditor.input(.allDay) == .flag)
        #expect(AcceptEditor.input(.progress) == .progress)
        #expect(AcceptEditor.input(.priority) == .priority)
        #expect(AcceptEditor.input(.body) == .longText)
        #expect(AcceptEditor.input(.title) == .text)

        let day = try CalendarDate(parsing: "2026-03-16")
        editor.pick(.dueAt, on: day)

        #expect(editor.value(.dueAt) == .when(day, .midnight))
        #expect(editor.sends)
        guard case .ok(let edits?)? = editor.judged else {
            Issue.record("judged \(String(describing: editor.judged))")
            return
        }
        #expect(edits["due_at"] != nil)

        editor.undo(.dueAt)
        #expect(editor.value(.dueAt) == .empty)
        #expect(!editor.isChanged)
    }

    /// #16 PR8c review: a value typed in that the contract refuses turns accepting off until it is mended.
    @Test func aTypedValueTheContractRefusesTurnsAcceptingOff() throws {
        let id = try suggestion([
            "kind": .string("event"), "title": .string("박람회"), "starts_at": .string("2026-03-09T01:00:00.000Z"), "fields": .object([:]),
        ])
        let screen = screen()
        screen.reload()
        let editor = try #require(AcceptEditor(card: try card(screen, id), leave: {}))
        #expect(editor.sends)

        editor.changes[.url] = .text("example.com")
        #expect(!editor.sends)
        #expect(editor.isChanged)

        editor.changes[.url] = .text("https://example.com/")
        #expect(editor.sends)
    }

    /// #16 PR8c review: the editor shows the card as the Inbox shows it now, and goes once that card takes no decision.
    @Test func theEditorGoesOnceItsCardTakesNoDecision() throws {
        let id = try suggestion(Self.note("메모"))
        let screen = screen()
        screen.reload()
        let window = screen.window()
        window.edit(try card(screen, id))
        #expect(window.open?.card.id == id)

        _ = try review.dismiss(id)
        screen.reload()

        #expect(window.open == nil)
    }

    /// #16 PR8c review: an edited accept the Outbox does not take is told in the editor, which stays with its changes;
    /// the Inbox's own notice says nothing under it.
    @Test func anEditedAcceptNotTakenIsToldInTheEditor() throws {
        let id = try suggestion(Self.note("메모"))
        let screen = screen()
        screen.reload()
        let window = screen.window()
        window.edit(try card(screen, id))
        _ = try review.dismiss(id)

        window.open?.editor.changes[.title] = .text("메모 (고침)")
        window.accept()

        #expect(window.notSent)
        #expect(window.open?.card.id == id)
        #expect(screen.notice == nil)
        #expect(!window.busy)
    }

    @Test func anEditedAcceptTakenClosesTheEditor() throws {
        let id = try suggestion(Self.note("메모"))
        let screen = screen()
        screen.reload()
        let window = screen.window()
        window.edit(try card(screen, id))

        window.open?.editor.changes[.title] = .text("메모 (고침)")
        window.accept()

        #expect(window.open == nil)
        #expect(!window.notSent)
        #expect(try queued() == 1)
    }

    /// #219 review 9: each window's editor is its own, whatever another window opens, closes or sends.
    @Test func eachWindowsEditorIsItsOwn() throws {
        let one = try suggestion(Self.note("메모"))
        let two = try suggestion(Self.note("읽기"))
        let screen = screen()
        screen.reload()
        let first = screen.window()
        let second = screen.window()
        first.edit(try card(screen, one))
        first.open?.editor.changes[.title] = .text("메모 (고침)")

        second.edit(try card(screen, two))
        #expect(first.open?.card.id == one)
        #expect(second.open?.card.id == two)
        second.close()
        #expect(second.open == nil)
        #expect(first.open?.editor.changes[.title] == .text("메모 (고침)"))

        second.edit(try card(screen, two))
        second.accept()
        #expect(second.open == nil)
        #expect(first.open?.editor.changes[.title] == .text("메모 (고침)"))
        #expect(!first.busy)
    }

    /// #219 review 9: a card decided on another device, or in another window, takes no change with it that the user made.
    @Test func anEditorWithAChangeStaysAsItsCardIsDecidedElsewhereAndSaysSo() throws {
        let id = try suggestion(Self.note("메모"))
        let screen = screen()
        screen.reload()
        let window = screen.window()
        window.edit(try card(screen, id))
        window.open?.editor.changes[.title] = .text("메모 (고침)")
        #expect(window.open?.decided == false)

        _ = try review.dismiss(id)
        screen.reload()

        #expect(window.open?.decided == true)
        #expect(window.open?.editor.changes[.title] == .text("메모 (고침)"))
        // Typed back as it was, it is still open in front of the user, who closes it.
        window.open?.editor.changes[.title] = .text("메모")
        #expect(window.open != nil)
        window.open?.editor.requestClose()
        #expect(window.open == nil)
    }

    /// A way takes the window from an editor nothing was changed in: it does not open again as the user comes back.
    @Test func anEditorWithoutAChangeGoesAsItsWindowShowsAnotherSection() throws {
        let id = try suggestion(Self.note("메모"))
        let screen = screen()
        screen.reload()
        let window = screen.window()
        window.edit(try card(screen, id))

        window.leave()
        #expect(window.open == nil)

        window.edit(try card(screen, id))
        window.open?.editor.changes[.title] = .text("메모 (고침)")
        window.leave()
        #expect(window.open?.editor.changes[.title] == .text("메모 (고침)"))
    }

    /// #219 review 9: a title is of the window it is typed in, and only of the captures the Inbox still shows. The window
    /// stays with it from the first letter until its Item is made, and while a cleared one is typed again.
    @Test func aCapturesTitleIsItsWindowsUntilTheItemIsMade() throws {
        let id = try capture()
        let screen = screen()
        screen.reload()
        let first = screen.window()
        let second = screen.window()
        first.type("", for: id)
        #expect(!first.isTitling(focused: id))

        first.type("스터디", for: id)
        first.choose(.event, for: id)
        #expect(first.isTitling(focused: nil))
        #expect(second.making(of: id) == InboxWindow.Making())
        #expect(!second.isTitling(focused: id))

        first.type("", for: id)
        #expect(first.isTitling(focused: id))
        #expect(!first.isTitling(focused: nil))

        first.type("스터디 모임", for: id)
        first.leave()
        #expect(first.making(of: id).title == "스터디 모임")
        first.make(id)

        // The Item and its evidence.
        #expect(try queued() == 2)
        #expect(screen.captures.isEmpty)
        #expect(!first.isTitling(focused: id))
        #expect(first.making(of: id).title.isEmpty)
    }

    /// What was typed for a capture the store does not take stays (#205).
    @Test func aTitleWhoseItemIsNotMadeStays() throws {
        let id = try capture()
        let screen = screen(StoreWork(gate: Locked(), run: { $0() }))
        let window = screen.window()
        window.type("스터디 모임", for: id)

        window.make(id)

        #expect(window.making(of: id).title == "스터디 모임")
    }

    struct Locked: StoreGate {
        func betweenPasses<T>(_ body: () throws -> T) throws -> T {
            throw StoreError.refused("잠김")
        }
    }

    /// #16 PR8c review: an Inbox that cannot be read says so, not that something was not sent.
    @Test func aReadThatFailsIsNotToldAsASendThatFailed() {
        let screen = screen(StoreWork(gate: Locked(), run: { $0() }))
        screen.reload()

        guard case .unread? = screen.notice else {
            Issue.record("notice \(String(describing: screen.notice))")
            return
        }
    }

    // MARK: excerpts

    final class Clears: @unchecked Sendable {
        var value: Int64 = 0
    }

    final class Opens: @unchecked Sendable {
        var count = 0
        var offlineFirst: Int
        init(offlineFirst: Int) { self.offlineFirst = offlineFirst }
    }

    /// An extraction body with one block, written where an open finds it.
    func extraction(_ text: String) throws -> URL {
        let file = root.appending(path: "body-\(UUID().uuidString).json")
        let id = String(repeating: "0", count: 64)
        try Data(#"{"blob":"\#(Self.sha)","blocks":[{"block_type":"paragraph","id":"\#(id)","refs":[],"text":"\#(text)"}],"extractor":{"id":"html","params":{},"version":"1"},"v":1}"#.utf8)
            .write(to: file)
        return file
    }

    func ask(_ extraction: String = "e") -> Excerpts.Ask {
        Excerpts.Ask(snapshot: Self.sha, extraction: Excerpts.Extraction(id: extraction, body: Self.sha), at: nil)
    }

    /// #16 PR8c review, counterexample 2 (decision 12, the clears): what a cleared copy said is not shown after the
    /// clear; the screen keeps none of it.
    @Test func anExcerptReadBeforeAClearIsNotShownAfterIt() throws {
        let file = try extraction("본문")
        let clears = Clears()
        let screen = InboxScreen(
            review: review, excerpts: Excerpts(open: { _, _, _ in .ready(file) }, clears: { clears.value }), work: now, fetch: now
        )
        let ask = ask()
        screen.appeared(ask)
        #expect(screen.excerpt(of: ask) == .shown(text: "본문", cut: false, missed: false))

        clears.value += 1

        #expect(screen.excerpt(of: ask) == nil)
        screen.appeared(ask)
        #expect(screen.excerpt(of: ask) == .shown(text: "본문", cut: false, missed: false))
    }

    /// #16 PR8c re-review: a clear that lands while an excerpt is read (another window's "내려받은 자료 지우기") must not
    /// leave the evidence in view drawn as coming, with nothing asking again: Evidence asks only on appear.
    @Test func anExcerptReadAcrossAClearDoesNotStayComing() throws {
        let file = try extraction("본문")
        let clears = Clears()
        final class Count: @unchecked Sendable { var opened = 0 }
        let count = Count()
        let screen = InboxScreen(
            review: review,
            excerpts: Excerpts(open: { _, _, _ in
                count.opened += 1
                if count.opened == 1 { clears.value += 1 }   // the copies are cleared while this body is on its way
                return .ready(file)
            }, clears: { clears.value }),
            work: now, fetch: now
        )
        let ask = ask()

        screen.appeared(ask)

        #expect(screen.excerpt(of: ask) != nil)
        // As gone as the copies it was read from, and asked again by "다시 시도" or the next appearance.
        #expect(screen.excerpt(of: ask) == .unavailable(.cleared))
        #expect(InboxScreen.retries(.cleared))
        screen.appeared(ask)
        #expect(count.opened == 2)
        #expect(screen.excerpt(of: ask) == .shown(text: "본문", cut: false, missed: false))
    }

    /// #16 PR8c review: an excerpt that did not come is asked again when its evidence comes into view again, and one
    /// that came is not read again.
    @Test func anExcerptThatDidNotComeIsAskedAgainWhenItsEvidenceAppearsAgain() throws {
        let file = try extraction("본문")
        let opens = Opens(offlineFirst: 1)
        let screen = InboxScreen(
            review: review,
            excerpts: Excerpts(open: { _, _, _ in
                opens.count += 1
                return opens.count <= opens.offlineFirst ? .unavailable(.offline) : .ready(file)
            }, clears: { 0 }),
            work: now, fetch: now
        )
        let ask = ask()

        screen.appeared(ask)
        #expect(screen.excerpt(of: ask) == .unavailable(.offline))
        #expect(InboxScreen.asksAgain(screen.excerpt(of: ask)))

        screen.appeared(ask)
        #expect(screen.excerpt(of: ask) == .shown(text: "본문", cut: false, missed: false))
        screen.appeared(ask)
        #expect(opens.count == 2)
    }

    @Test func onlyTheReasonsARetryMendsAreAskedAgain() {
        #expect(MaterialFiles.Reason.allCases.filter(InboxScreen.retries) == [.offline, .damaged, .cleared])
        #expect(!InboxScreen.asksAgain(.unavailable(.notOnHub)))
        #expect(!InboxScreen.asksAgain(.large(bytes: 1)))
        #expect(!InboxScreen.asksAgain(.coming))
    }

    /// #16 PR8c review: the screen shows no more of the asks than Excerpts keeps, its last 256.
    @Test func theScreenShowsNoMoreExcerptsThanExcerptsKeeps() throws {
        let file = try extraction("본문")
        let screen = InboxScreen(
            review: review, excerpts: Excerpts(open: { _, _, _ in .ready(file) }, clears: { 0 }), work: now, fetch: now
        )
        let first = ask("e-0")
        screen.appeared(first)
        #expect(screen.excerpt(of: first) != nil)

        for index in 1...Excerpts.kept {
            screen.appeared(ask("e-\(index)"))
        }

        #expect(screen.excerpt(of: first) == nil)
        #expect(screen.excerpt(of: ask("e-\(Excerpts.kept)")) != nil)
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
