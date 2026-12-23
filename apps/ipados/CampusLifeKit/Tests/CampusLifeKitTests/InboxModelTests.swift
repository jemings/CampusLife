import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// The Inbox as its windows observe it (#16 PR8 decision 12), as Android's InboxScreenTest checks it below the drawing:
/// which decisions a card takes, the badge, the accept editor and its ways out, and what is typed for a capture.
@MainActor
final class InboxModelTests {
    static let item = "16fd2706-8baf-433b-82eb-8c7fada847da"
    static let sha = "2c26b46b68ffc68ff99b453c1d30413413422d706483bfa0f98a5e886266e7ae"

    /// The store's work, run as it is asked for, or held until the test lets it go, as while a pass holds the store.
    final class Work: @unchecked Sendable {
        private var jobs: [@Sendable () -> Void] = []
        private var isHeld = false

        var count: Int { jobs.count }

        func hold() { isHeld = true }

        /// Runs what waits, and what that asks for.
        func release() {
            isHeld = false
            while !jobs.isEmpty { jobs.removeFirst()() }
        }

        func run(_ job: @escaping @Sendable () -> Void) {
            if isHeld { jobs.append(job) } else { job() }
        }
    }

    let store: StoreFixture
    let review: Review
    let work = Work()
    let model: InboxModel
    var rev: Int64 = 0

    init() throws {
        let store = try StoreFixture(clock: "2026-03-02T01:00:00.000Z")
        try store.sync.knowHub(hubID: StoreFixture.hubID, epoch: StoreFixture.epoch)
        self.store = store
        review = Review(db: store.db)
        let work = work
        model = InboxModel(review: review, work: StoreWork(gate: Ungated(), run: { work.run($0) }, back: { MainActor.assumeIsolated($0) }))
    }

    /// Two presses before the store answers the first queue one decision: the second is held back at the press.
    @Test func twoPressesOfAcceptQueueOneMutation() throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        let shown = try card(id)

        work.hold()
        model.accept(shown)
        model.accept(shown)
        model.dismiss(shown)

        #expect(work.count == 1)
        #expect(!model.state.decides(shown))
        work.release()
        #expect(try queued() == 1)
        #expect(try review.shown().card(shown.id)?.decision == .sending)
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
        model.reload()

        #expect(try !card(broken).acceptsAsProposed)
        #expect(try card(fine).acceptsAsProposed)
        #expect(try !card(unknown).acceptsAsProposed)
        #expect(try model.state.decides(card(unknown)))
    }

    @Test func theBadgeCountsTheCardsAndCapturesThatWaitOnTheUserNotThoseOnTheirWay() throws {
        let decided = try suggestion(Self.note("메모 1"))
        _ = try suggestion(Self.note("메모 2"))
        let made = try capture()
        _ = try capture()
        model.reload()
        #expect(model.state.waiting == 4)

        model.accept(try card(decided))
        let window = model.window()
        window.type("공지", for: made)
        window.make(made)

        #expect(model.state.waiting == 2)
    }

    /// #16 PR8a review: leaving the accept form with an unsaved change asks first; with none it leaves at once.
    @Test func closingTheAcceptFormAsksOnlyWhenSomethingChanged() throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        let window = model.window()
        window.edit(try card(id))
        window.requestClose()
        #expect(window.open == nil)

        window.edit(try card(id))
        window.change(.title, .text("메모 (고침)"))
        window.requestClose()
        #expect(window.open?.editor.asking == true)
        window.keepEditing()
        #expect(window.open?.editor.asking == false)

        window.change(.title, .text("메모"))
        window.requestClose()
        #expect(window.open == nil)

        window.edit(try card(id))
        window.change(.title, .text("메모 (고침)"))
        window.requestClose()
        window.discard()
        #expect(window.open == nil)
    }

    /// #219 re-review 8: a proposal that breaks a rule is not the user's change; the cell it breaks, mended, is.
    @Test func anAcceptFormOfAProposalThatBreaksARuleIsNotChangedUntilTheUserChangesIt() throws {
        let id = try suggestion([
            "kind": .string("event"), "title": .string("박람회"), "starts_at": .string("2026-03-09T04:00:00.000Z"),
            "ends_at": .string("2026-03-09T03:00:00.000Z"), "fields": .object([:]),
        ])
        model.reload()
        var editor = try #require(AcceptEditor(card: card(id)))
        #expect(!editor.sends)

        #expect(!editor.isChanged)
        // A text field hands back the text it has as the user only enters it.
        editor.change(.title, .text("박람회"))
        editor.change(.placeText, .text(""))
        #expect(!editor.isChanged)

        editor.change(.title, .text("박람회 (고침)"))
        #expect(editor.isChanged)
    }

    /// #219 re-review of Fix 2: a title cleared first, to be typed again, goes out as proposed for now, and is a change all
    /// the same.
    @Test func aCellClearedFirstIsAChange() throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        var editor = try #require(AcceptEditor(card: card(id)))

        editor.change(.title, .text(""))

        #expect(editor.isChanged)
    }

    /// The accept form shows what goes out of each cell, and the rule a change breaks.
    @Test func theAcceptFormShowsWhatGoesOutAndWhyItCannot() throws {
        let id = try suggestion([
            "kind": .string("event"), "title": .string("박람회"), "starts_at": .string("2026-03-09T01:00:00.000Z"), "fields": .object([:]),
        ])
        model.reload()
        var editor = try #require(AcceptEditor(card: card(id)))

        #expect(editor.value(.startsAt) == .when(try CalendarDate(parsing: "2026-03-09"), try WallTime(parsing: "10:00")))
        editor.change(.url, .text("example.com"))
        #expect(editor.judged == .invalid(.url, .url))
    }

    /// #16 PR8c review: a refused card offers "다시 결정" first, as on Android, and its decisions after it; a decision
    /// queued again asks for it again at the next refusal.
    @Test func aRefusedCardOffersDecidingAgainBeforeItsDecisions() throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        #expect(try model.state.offersDecisions(card(id)))
        #expect(try !model.state.offersAgain(card(id)))

        model.accept(try card(id))
        try refuseAll()
        model.reload()

        let refused = try card(id)
        #expect(model.state.offersAgain(refused))
        #expect(!model.state.offersDecisions(refused))
        model.decideAgain(refused)
        #expect(!model.state.offersAgain(refused))
        #expect(model.state.offersDecisions(refused))

        model.dismiss(refused)
        try refuseAll()
        model.reload()
        #expect(try model.state.offersAgain(card(id)))
        #expect(try !model.state.offersDecisions(card(id)))
    }

    /// #16 PR8c review, counterexample 1: a date the proposal lacks is not taken as typed text, and a change its cell
    /// does not take is not swallowed as no change.
    @Test func aDateTheProposalLacksIsNotTakenAsTypedText() throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        var editor = try #require(AcceptEditor(card: card(id)))
        #expect(editor.form.cells.contains(.dueAt))
        #expect(editor.value(.dueAt) == .empty)

        editor.change(.dueAt, .text("3월 16일"))

        #expect(throws: AcceptFormMisuse.self) { try editor.form.edits(editor.changes) }
        #expect(editor.judged != .ok(nil))
        #expect(editor.isChanged)
        #expect(!editor.sends)
    }

    /// #16 PR8c re-review: "고르지 않음" is offered only on a choice the proposal leaves empty, where it does something;
    /// on one the proposal gives, picking it would only snap back to the proposal.
    @Test func noChoiceIsOfferedOnlyWhereTheProposalGivesNone() throws {
        let id = try suggestion([
            "kind": .string("task"), "title": .string("과제 내기"), "fields": .object(["progress": .string("planned")]),
        ])
        model.reload()
        var editor = try #require(AcceptEditor(card: card(id)))

        #expect(!editor.offersNone(.progress))
        #expect(editor.offersNone(.priority))
    }

    /// #16 PR8c review: each cell is drawn by what it is, so a date the proposal left out is given by picking a day,
    /// and taken back.
    @Test func aDateCellIsADatePickedAndOneTheProposalLacksCanBeGiven() throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        var editor = try #require(AcceptEditor(card: card(id)))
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
        model.reload()
        var editor = try #require(AcceptEditor(card: card(id)))
        #expect(editor.sends)

        editor.change(.url, .text("example.com"))
        #expect(!editor.sends)
        #expect(editor.isChanged)

        editor.change(.url, .text("https://example.com/"))
        #expect(editor.sends)
    }

    /// #16 PR8c review: the editor shows the card as the Inbox shows it now, and goes once that card takes no decision.
    @Test func theEditorGoesOnceItsCardTakesNoDecision() throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        let window = model.window()
        window.edit(try card(id))
        #expect(window.open?.card.id == id)

        _ = try review.dismiss(id)
        model.reload()

        #expect(window.open == nil)
    }

    /// #16 PR8c review: an edited accept the Outbox does not take is told in the editor, which stays with its changes;
    /// the Inbox's own notice says nothing under it.
    @Test func anEditedAcceptNotTakenIsToldInTheEditor() throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        let window = model.window()
        window.edit(try card(id))
        _ = try review.dismiss(id)

        window.change(.title, .text("메모 (고침)"))
        window.accept()

        #expect(window.open?.editor.saving == .failed)
        #expect(window.open?.card.id == id)
        #expect(model.state.notice == nil)
        #expect(!window.busy)
    }

    @Test func anEditedAcceptTakenClosesTheEditor() throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        let window = model.window()
        window.edit(try card(id))

        window.change(.title, .text("메모 (고침)"))
        window.accept()

        #expect(window.open == nil)
        #expect(try queued() == 1)
    }

    /// #219 review 9: each window's editor is its own, whatever another window opens, closes or sends.
    @Test func eachWindowsEditorIsItsOwn() throws {
        let one = try suggestion(Self.note("메모"))
        let two = try suggestion(Self.note("읽기"))
        model.reload()
        let first = model.window()
        let second = model.window()
        first.edit(try card(one))
        first.change(.title, .text("메모 (고침)"))

        second.edit(try card(two))
        #expect(first.open?.card.id == one)
        #expect(second.open?.card.id == two)
        second.close()
        #expect(second.open == nil)
        #expect(first.open?.editor.changes[.title] == .text("메모 (고침)"))

        second.edit(try card(two))
        second.accept()
        #expect(second.open == nil)
        #expect(first.open?.editor.changes[.title] == .text("메모 (고침)"))
        #expect(!first.busy)
    }

    /// #219 review 9: a card decided on another device, or in another window, takes no change with it that the user made.
    @Test func anEditorWithAChangeStaysAsItsCardIsDecidedElsewhereAndSaysSo() throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        let window = model.window()
        window.edit(try card(id))
        window.change(.title, .text("메모 (고침)"))
        #expect(window.open?.decided == false)

        _ = try review.dismiss(id)
        model.reload()

        #expect(window.open?.decided == true)
        #expect(window.open?.editor.changes[.title] == .text("메모 (고침)"))
        // Typed back as it was, it is still open in front of the user, who closes it.
        window.change(.title, .text("메모"))
        #expect(window.open != nil)
        window.requestClose()
        #expect(window.open == nil)
    }

    /// A way takes the window from an editor nothing was changed in: it does not open again as the user comes back.
    @Test func anEditorWithoutAChangeGoesAsItsWindowShowsAnotherSection() throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        let window = model.window()
        window.edit(try card(id))

        window.leave()
        #expect(window.open == nil)

        window.edit(try card(id))
        window.change(.title, .text("메모 (고침)"))
        window.leave()
        #expect(window.open?.editor.changes[.title] == .text("메모 (고침)"))
    }

    /// #219 review 9: a title is of the window it is typed in, and only of the captures the Inbox still shows. The window
    /// stays with it from the first letter until its Item is made, and while a cleared one is typed again.
    @Test func aCapturesTitleIsItsWindowsUntilTheItemIsMade() throws {
        let id = try capture()
        model.reload()
        let first = model.window()
        let second = model.window()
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
        #expect(model.state.captures.isEmpty)
        #expect(!first.isTitling(focused: id))
        #expect(first.making(of: id).title.isEmpty)
    }

    /// What was typed for a capture the store does not take stays (#205).
    @Test func aTitleWhoseItemIsNotMadeStays() throws {
        let id = try capture()
        model.reload()
        try fillTheDisk()
        let window = model.window()
        window.type("스터디 모임", for: id)

        window.make(id)

        #expect(window.making(of: id).title == "스터디 모임")
    }

    // MARK: -

    @discardableResult
    func pull(_ entity: EntityName, _ data: [String: JSONValue]) throws -> String {
        guard case .string(let id)? = data["id"] else { throw StoreError.refused("no id") }
        try pull(Change(entity: entity, id: id, rev: rev + 1, deleted: false, data: data))
        return id
    }

    func pull(_ change: Change) throws {
        rev += 1
        try store.sync.beginPull()
        try store.sync.applyPage(store.lastPage(cursor: rev, [change]))
    }

    func suggestion(_ proposed: [String: JSONValue], action: String = "create_item", id: String = newID(), state: String = "open") throws -> String {
        try pull(.suggestion, [
            "id": .string(id), "source_artifact_id": .string("7a6b5c4d-3e2f-4a1b-9c8d-7e6f5a4b3c2d"), "action": .string(action),
            "proposed": .object(proposed), "evidence": .array([]), "fingerprint": .string(Self.sha), "state": .string(state),
        ])
    }

    static func note(_ title: String) -> [String: JSONValue] {
        ["kind": .string("note"), "title": .string(title), "fields": .object([:])]
    }

    func capture(_ id: String = newID()) throws -> String {
        try pull(.capture, [
            "id": .string(id), "device_id": .string("6f1e2d3c-4b5a-4968-8776-5e4d3c2b1a09"),
            "created_at": .string("2026-03-02T00:30:00.000Z"), "origin": .object(["type": .string("manual")]),
        ])
    }

    func queued() throws -> Int64 { try store.sync.backlog().pendingMutations }

    func card(_ id: String) throws -> Review.Card { try #require(model.state.shown?.card(id)) }

    func refuseAll() throws {
        let batch = try store.sync.nextBatch()
        try store.sync.onResults(batch.map { MutationResult(mutationID: $0.mutationID, result: .rejected, reason: .schema) })
    }

    func fillTheDisk() throws {
        try store.db.connection.execute(script: """
            CREATE TRIGGER full BEFORE INSERT ON mutation_outbox BEGIN SELECT RAISE(ABORT, 'database or disk is full'); END;
            """)
    }

    func emptyTheDisk() throws { try store.db.connection.execute(script: "DROP TRIGGER full") }
}
