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

        /// Runs the first that waits, and goes on holding.
        func step() { jobs.removeFirst()() }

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
        review = Review(db: store.db, files: store.files, copies: store.copies)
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

    /// A card cites documents of the Hub before; a capture made here is the user's, whatever Hub there is.
    @Test func afterAMoveToAnotherHubNoCardIsOfferedAndTheCapturesStay() throws {
        let decided = try suggestion(Self.note("메모 1"))
        _ = try suggestion(Self.note("메모 2"))
        let made = try capture()
        model.reload()
        model.accept(try card(decided))
        #expect(model.state.cards.count + model.state.decided.count == 2)

        model.hubMoved()

        #expect(model.state.cards.isEmpty && model.state.decided.isEmpty && model.state.shown?.card(decided) == nil)
        #expect(model.state.captures.map(\.id) == [made])
        try store.sync.changeHub()
        model.reload()
        #expect(model.state.captures.isEmpty)
    }

    /// "이 기기에서 결정한 것" draws its cards with their evidence too.
    @Test func whatThisDeviceDecidedIsNotOfferedAfterAMove() throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        model.accept(try card(id))
        try store.sync.onResults(store.batch().map { MutationResult(mutationID: $0, result: .applied) })
        _ = try suggestion(Self.note("메모"), id: id, state: "accepted")
        model.reload()
        #expect(model.state.decided.map(\.id) == [id])

        model.hubMoved()

        #expect(model.state.decided.isEmpty)
    }

    /// Whoever waits for it hears once, when the Inbox shows what is there now.
    @Test func anInboxReadBeforeTheMoveShowsNothingAndTheInboxIsReadAgain() throws {
        _ = try suggestion(Self.note("이전 Hub"))
        let back = Box<[@MainActor @Sendable () -> Void]>([])
        let model = InboxModel(review: review, work: StoreWork(gate: Ungated(), run: { $0() }, back: { back.value.append($0) }))
        var told = 0
        model.reload { told += 1 }
        try store.sync.changeHub()
        model.hubMoved()
        let id = try suggestionOfAnotherHub()

        back.value.removeFirst()()
        #expect(model.state.shown == nil && told == 0)
        try #require(back.value.count == 1, "the Inbox is left unread")
        back.value.removeFirst()()

        #expect(model.state.cards.map(\.id) == [id])
        #expect(told == 1 && back.value.isEmpty)
    }

    /// Reads wait for the store side by side, so the one begun before the move may be the last to end.
    @Test func anInboxReadBeforeTheMoveTakesNothingOfTheNewHubAway() throws {
        let old = try suggestion(Self.note("이전 Hub"))
        let back = Box<[@MainActor @Sendable () -> Void]>([])
        let model = InboxModel(review: review, work: StoreWork(gate: Ungated(), run: { $0() }, back: { back.value.append($0) }))
        model.reload()
        try store.sync.changeHub()
        model.hubMoved()
        let id = try suggestionOfAnotherHub()
        model.reload()
        try #require(old != id && back.value.count == 2)

        back.value.remove(at: 1)()
        #expect(model.state.cards.map(\.id) == [id])
        while !back.value.isEmpty {
            back.value.removeFirst()()
            #expect(model.state.cards.map(\.id) == [id])
        }
    }

    /// The Hub may be changed again before the Inbox was read for the first change.
    @Test func anInboxReadBeforeTwoMovesEndsAsOneOfTheHubThereIs() throws {
        _ = try suggestion(Self.note("이전 Hub"))
        let back = Box<[@MainActor @Sendable () -> Void]>([])
        let model = InboxModel(review: review, work: StoreWork(gate: Ungated(), run: { $0() }, back: { back.value.append($0) }))
        var told = 0
        model.reload { told += 1 }
        for _ in 0..<2 {
            model.hubMoved()
            try #require(back.value.count == 1, "the Inbox is left unread")
            back.value.removeFirst()()
            #expect(model.state.shown == nil && told == 0)
        }
        try store.sync.changeHub()
        model.hubMoved()
        while !back.value.isEmpty { back.value.removeFirst()() }

        #expect(model.state.shown != nil && model.state.cards.isEmpty && told == 1)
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

    // MARK: an accept that is not taken

    /// The editor of id, open in window with its title changed, and its accept pressed while a pass holds the store.
    private func acceptHeld(_ id: String, title: String? = "메모 (고침)", in window: InboxWindow) throws {
        window.edit(try card(id))
        if let title { window.change(.title, .text(title)) }
        work.hold()
        window.accept()
    }

    /// How the user goes from an editor whose accept is being stored.
    enum Way: CaseIterable {
        case close, elsewhere, window
    }

    /// Whichever way the user went from its editor, without a question, as it was asked for already: the failure is lost in
    /// every window, not told as a notice, and nothing went out.
    @Test(arguments: Way.allCases, [false, true]) func aChangedAcceptNotTakenOnceItsEditorIsGoneIsLost(way: Way, isDecided: Bool) throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        var window: InboxWindow? = model.window()
        try acceptHeld(id, in: #require(window))

        switch way {
        case .close:
            window?.requestClose()
            #expect(window?.open == nil)
        case .elsewhere:
            window?.leave()
            #expect(window?.open == nil)
        case .window: window = nil
        }
        #expect(model.state.lost.isEmpty)
        if isDecided { _ = try review.dismiss(id) } else { try fillTheDisk() }
        work.release()

        #expect(model.state.lost.map(\.card.id) == [id])
        #expect(model.state.notice == nil)
        #expect(window?.open == nil)
        #expect(model.state.pressed.isEmpty)
        #expect(try queued() == (isDecided ? 1 : 0))
    }

    @Test(arguments: Way.allCases) func anAcceptTakenOnceItsEditorIsGoneIsToldByItsCardAlone(way: Way) throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        var window: InboxWindow? = model.window()
        try acceptHeld(id, in: #require(window))
        switch way {
        case .close: window?.requestClose()
        case .elsewhere: window?.leave()
        case .window: window = nil
        }
        work.release()

        #expect(model.state.lost.isEmpty)
        #expect(model.state.notice == nil)
        #expect(try card(id).decision == .sending)
    }

    /// There is nothing to open again.
    @Test(arguments: [false, true]) func anAcceptWithNothingChangedNotTakenOnceItsEditorIsClosedIsANotice(isDecided: Bool) throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        let window = model.window()
        try acceptHeld(id, title: nil, in: window)
        window.requestClose()
        if isDecided { _ = try review.dismiss(id) } else { try fillTheDisk() }
        work.release()

        #expect(model.state.lost.isEmpty)
        if isDecided {
            #expect(model.state.notice == .notTaken)
        } else if case .failed? = model.state.notice {} else {
            Issue.record("notice \(String(describing: model.state.notice))")
        }
    }

    /// The store cannot be read either: what was not sent is told, not that.
    @Test func aReadThatFailsAfterADecisionNotTakenDoesNotHideIt() throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        try store.db.connection.execute(script: "ALTER TABLE mutation_outbox RENAME TO away")
        model.accept(try card(id))
        guard case .failed? = model.state.notice else {
            Issue.record("notice \(String(describing: model.state.notice))")
            return
        }
        model.noticeSeen()
        model.reload()
        guard case .unread? = model.state.notice else {
            Issue.record("notice \(String(describing: model.state.notice))")
            return
        }
    }

    /// Open as it fails, the editor says so itself, and is closed like any with a change.
    @Test func aChangedAcceptThatFailsInItsOpenEditorIsToldThereAndLostNowhere() throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        let window = model.window()
        try fillTheDisk()
        try acceptHeld(id, in: window)
        work.release()

        #expect(window.open?.editor.saving == .failed)
        #expect(window.open?.editor.changes[.title] == .text("메모 (고침)"))
        #expect(model.state.lost.isEmpty)
        #expect(model.state.notice == nil)
        window.requestClose()
        #expect(window.open?.editor.asking == true)
        window.discard()
        #expect(window.open == nil)
        #expect(model.state.lost.isEmpty)
    }

    /// Each failure in the open editor is one to tell, though the form was never drawn as storing in between.
    @Test func eachFailureInTheOpenEditorIsCounted() throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        let window = model.window()
        window.edit(try card(id))
        window.change(.title, .text("메모 (고침)"))
        #expect(window.open?.editor.misses == 0)
        try fillTheDisk()
        window.accept()
        #expect(window.open?.editor.misses == 1)
        window.accept()
        #expect(window.open?.editor.misses == 2)
        window.change(.title, .text("다른 제목"))
        #expect(window.open?.editor.misses == 2)
    }

    /// How a failure and its user's leaving meet: the window goes behind, or another section opens, before or just after.
    enum Unseen: CaseIterable {
        case failsBehind, failsThenBehind, failsThenElsewhere
    }

    /// Nobody has the editor in front, and its window may be closed there: the failure is every window's, and the edits are
    /// open nowhere else.
    @Test(arguments: Unseen.allCases) func aChangedAcceptThatFailsInAnEditorNotInFrontIsLost(how: Unseen) throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        var window: InboxWindow? = model.window()
        try acceptHeld(id, in: #require(window))
        try fillTheDisk()
        if how == .failsBehind { window?.wentBehind() }
        work.release()
        if how == .failsThenBehind { window?.wentBehind() }
        if how == .failsThenElsewhere { window?.leave() }

        #expect(window?.open == nil)
        window?.dismissed()
        window?.wentBehind()
        window = nil
        #expect(model.state.lost.map(\.card.id) == [id])
        #expect(model.state.notice == nil)
        #expect(try queued() == 0)
    }

    /// With nothing changed: while it is stored it is let go, and the notice tells; once it failed its editor still says so.
    @Test(arguments: [false, true]) func anUnchangedAcceptThatFailsBehindIsStillTold(failsFirst: Bool) throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        let window = model.window()
        try fillTheDisk()
        try acceptHeld(id, title: nil, in: window)
        if failsFirst { work.release() }
        window.wentBehind()
        work.release()

        #expect(model.state.lost.isEmpty)
        #expect((window.open?.editor.saving == .failed) == failsFirst)
        #expect((model.state.notice != nil) == !failsFirst)
    }

    /// What was not asked for is not failed: the editor is there as the user comes back.
    @Test func anEditorBeingTypedInStaysAsItsWindowGoesBehind() throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        let window = model.window()
        window.edit(try card(id))
        window.change(.title, .text("메모 (고침)"))
        window.wentBehind()
        #expect(window.open?.editor.changes == [.title: .text("메모 (고침)")])
        #expect(model.state.lost.isEmpty)
    }

    /// The sheet may be swiped away while the accept is stored, and the swipe ends after it failed.
    @Test func aSwipeThatEndsAfterTheFailureTakesNoEdits() throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        let window = model.window()
        try acceptHeld(id, in: window)
        try fillTheDisk()
        work.release()
        window.close()
        window.dismissed()

        #expect(window.open == nil)
        #expect(model.state.lost.map(\.card.id) == [id])
    }

    /// Accepted as it was proposed from its open editor, and decided on another device meanwhile: the editor says so.
    @Test func anUnchangedAcceptNotTakenInItsOpenEditorIsToldThere() throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        let window = model.window()
        window.edit(try card(id))
        _ = try review.dismiss(id)
        window.accept()
        #expect(window.open?.editor.saving == .failed)
        #expect(window.open?.decided == true)
        #expect(model.state.notice == nil)
        window.leave()
        #expect(window.open == nil)
        #expect(model.state.lost.isEmpty)
    }

    /// Changed and typed back it stays as its window shows another section, as one that is changed does.
    @Test func anEditorTypedBackStaysAsItsWindowShowsAnotherSection() throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        let window = model.window()
        window.edit(try card(id))
        window.change(.title, .text("다른 제목"))
        window.change(.title, .text("메모"))
        window.leave()
        #expect(window.open != nil)
    }

    /// A card whose decision was taken takes no other until the Inbox shows it.
    @Test func aCardIsPressedUntilTheInboxShowsItsDecision() throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        work.hold()
        model.accept(try card(id))
        work.step()
        #expect(model.state.pressed == [id])
        #expect(model.state.waiting == 0)
        work.release()
        #expect(model.state.pressed.isEmpty)
    }

    /// The read after an accept that was taken fails: the card is offered again, and takes no second accept.
    @Test func aCardWhoseDecisionCannotBeReadIsNotPressedForEverAndGoesOutOnce() throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        let window = model.window()
        try acceptHeld(id, in: window)
        window.requestClose()
        work.step()
        try store.db.connection.execute(script: "ALTER TABLE entity_cache RENAME TO away")
        work.release()
        #expect(model.state.pressed.isEmpty)
        try store.db.connection.execute(script: "ALTER TABLE away RENAME TO entity_cache")

        window.edit(try card(id))
        window.change(.title, .text("또"))
        window.accept()
        #expect(try queued() == 1)
    }

    /// #239 decision 7: what goes out is what was there as it was pressed, so nothing typed meanwhile is lost with it.
    @Test func anEditorWhoseAcceptIsBeingStoredTakesNoChangeAndNoQuestion() throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        let window = model.window()
        window.edit(try card(id))
        window.change(.title, .text("메모 (고침)"))
        window.requestClose()
        work.hold()
        window.accept()
        let asked = try #require(window.open?.editor)
        #expect(!asked.asking)

        window.change(.title, .text("다른 제목"))
        window.pick(.dueAt, on: try CalendarDate(parsing: "2026-03-16"))
        window.undo(.title)
        window.discard()
        #expect(window.open?.editor.changes == asked.changes)
        try fillTheDisk()
        work.release()

        window.undo(.title)
        #expect(window.open?.editor.changes.isEmpty == true)
    }

    /// Decided elsewhere, a card's editor has nothing on its way: closing it asks.
    @Test func anEditorWhoseCardAnotherWindowIsDecidingAsksAsItCloses() throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        let window = model.window()
        window.edit(try card(id))
        window.change(.title, .text("메모 (고침)"))
        work.hold()
        model.dismiss(try card(id))

        window.accept()
        #expect(window.open?.editor.saving == .notYet)
        window.requestClose()
        #expect(window.open?.editor.asking == true)
    }

    // MARK: a title whose capture is gone

    /// How a capture leaves the Inbox of this device while a title is typed for it.
    enum Leaving: CaseIterable {
        case classifiedOnAnotherDevice, classifiedInAnotherWindow, gone
    }

    private func leave(_ capture: String, _ how: Leaving) throws {
        switch how {
        case .classifiedOnAnotherDevice: try classify(capture)
        case .classifiedInAnotherWindow:
            let other = model.window()
            other.type("다른 제목", for: capture)
            other.make(capture)
        case .gone: try pull(Change(entity: .capture, id: capture, rev: rev + 1, deleted: true))
        }
        model.reload()
    }

    /// The evidence another device gave it.
    func classify(_ capture: String, deleted: Bool = false) throws {
        let id = "item:\(Self.item)|evidence|capture:\(capture)"
        let relation: [String: JSONValue] = [
            "id": .string(id), "from": .string("item:\(Self.item)"), "type": .string("evidence"), "to": .string("capture:\(capture)"),
            "rev": .integer(rev + 1),
        ]
        try pull(Change(entity: .relation, id: id, rev: rev + 1, deleted: deleted, data: deleted ? nil : relation))
    }

    /// #239 decision 8: nothing takes the title but the user, in the window it was typed in.
    @Test(arguments: Leaving.allCases) func aTitleWhoseCaptureLeftStaysUntilItIsThrownAway(how: Leaving) throws {
        let id = try capture()
        model.reload()
        let window = model.window()
        let other = model.window()
        window.type("스터디 모임", for: id)
        #expect(window.strays.isEmpty)

        try leave(id, how)
        #expect(model.state.captures.isEmpty)
        #expect(window.strays == [InboxWindow.Stray(id: id, title: "스터디 모임")])
        #expect(!window.isTitling(focused: nil))
        #expect(other.strays.isEmpty)
        window.leave()
        #expect(window.strays.count == 1)

        window.dropTitle(of: id)
        #expect(window.strays.isEmpty)
        #expect(window.making(of: id).title.isEmpty)
    }

    /// It is there with its capture again, as the kind chosen.
    @Test func aTitleIsBackWithItsCapture() throws {
        let id = try capture()
        model.reload()
        let window = model.window()
        window.type("스터디 모임", for: id)
        window.choose(.event, for: id)
        try leave(id, .classifiedOnAnotherDevice)
        #expect(window.strays.count == 1)

        try classify(id, deleted: true)
        model.reload()
        #expect(model.state.captures.map(\.id) == [id])
        #expect(window.strays.isEmpty)
        #expect(window.making(of: id).title == "스터디 모임")
        #expect(window.making(of: id).kind == .event)
        window.make(id)
        #expect(try queued() == 2)
    }

    /// Nothing typed is nothing lost: a kind chosen, a title cleared, or spaces alone.
    @Test func aCaptureThatLeftWithNoTitleTypedLeavesNothing() throws {
        let ids = try [capture(), capture(), capture()]
        model.reload()
        let window = model.window()
        window.choose(.event, for: ids[0])
        window.type("스터디", for: ids[1])
        window.type("", for: ids[1])
        window.type("  ", for: ids[2])
        for id in ids { try leave(id, .gone) }
        #expect(window.strays.isEmpty)
    }

    /// In an order that does not change with each drawing.
    @Test func theTitlesWhoseCapturesLeftKeepOneOrder() throws {
        let ids = try (0..<6).map { _ in try capture() }
        model.reload()
        let window = model.window()
        for id in ids { window.type(id, for: id) }
        for id in ids { try leave(id, .gone) }
        #expect(window.strays.map(\.id) == ids.sorted())
    }

    /// The Inbox is read while the Item is being made: what came of it is not said before it is known.
    @Test func aTitleBeingMadeIsNotSaidToBeLostUntilItIsKnown() throws {
        let id = try capture()
        model.reload()
        let window = model.window()
        window.type("스터디 모임", for: id)
        try classify(id)
        work.hold()
        model.reload()
        window.make(id)

        work.step()
        #expect(model.state.captures.isEmpty)
        #expect(window.strays.isEmpty)
        work.release()
        #expect(window.strays.map(\.title) == ["스터디 모임"])
    }

    /// Asked while the capture was gone and answered once it is back: its title is in its row, not on the line dropped.
    @Test func aTitleThatIsBackIsNotThrownAwayWithItsLine() throws {
        let id = try capture()
        model.reload()
        let window = model.window()
        window.type("스터디 모임", for: id)
        try leave(id, .classifiedOnAnotherDevice)
        try classify(id, deleted: true)
        model.reload()

        window.dropTitle(of: id)
        #expect(window.making(of: id).title == "스터디 모임")
    }

    /// Pressed as another device had classified it: it is said of the capture, not of a proposal, and the title stays.
    @Test func anItemNotMadeOfACaptureThatWasClassifiedSaysSoAndKeepsItsTitle() throws {
        let id = try capture()
        model.reload()
        let window = model.window()
        window.type("스터디 모임", for: id)
        try classify(id)

        window.make(id)

        #expect(model.state.notice == .notMade)
        #expect(window.strays.map(\.title) == ["스터디 모임"])
        #expect(try queued() == 0)
    }

    /// What is typed as its Item is being stored would go with the title it is made of.
    @Test func aCapturePressedTakesNoTypingUntilTheInboxShowsWhatCameOfIt() throws {
        let id = try capture()
        model.reload()
        let window = model.window()
        window.type("스터디 모임", for: id)
        work.hold()
        window.make(id)
        window.type("스터디", for: id)
        window.choose(.event, for: id)
        #expect(window.making(of: id).title == "스터디 모임")
        #expect(window.making(of: id).kind == .note)

        try fillTheDisk()
        work.release()
        window.type("스터디", for: id)
        #expect(window.making(of: id).title == "스터디")
    }

    // MARK: a lost accept

    /// One accept of id with its title changed that failed after its editor was closed.
    private func lose(_ id: String, title: String = "메모 (고침)") throws -> LostAccept {
        let window = model.window()
        try fillTheDisk()
        try acceptHeld(id, title: title, in: window)
        window.requestClose()
        work.release()
        try emptyTheDisk()
        return try #require(model.state.lost.last)
    }

    /// In any window, once, as it was changed; and it goes out as that.
    @Test func aLostAcceptIsOpenedAgainOnceAndGoesOutAsItWasChanged() throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        let lost = try lose(id)
        let first = model.window()
        let second = model.window()

        second.reopen(lost)
        first.reopen(lost)
        #expect(first.open == nil)
        #expect(model.state.lost.isEmpty)
        #expect(second.open?.editor.changes == [.title: .text("메모 (고침)")])
        #expect(second.open?.editor.saving == .notYet)
        #expect(second.open?.decided == false)
        second.requestClose()
        #expect(second.open?.editor.asking == true)
        second.keepEditing()

        second.accept()
        #expect(second.open == nil)
        let sent = try store.db.outboxRows(in: [.pending]).map { try WireJSON.decode(Mutation.self, from: Data($0.body.utf8)) }
        guard case .acceptSuggestion(let accept)? = sent.first else {
            Issue.record("sent \(sent)")
            return
        }
        #expect(sent.count == 1)
        #expect(accept.edits?["title"] == .string("메모 (고침)"))
    }

    /// Opened again it is an accept that failed all the same: its window, behind or on another section, may be closed there.
    @Test(arguments: [Way.elsewhere, .window]) func aLostAcceptOpenedAgainIsNotLeftToAWindowNotInFront(way: Way) throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        let lost = try lose(id)
        var window: InboxWindow? = model.window()
        window?.reopen(lost)
        window?.change(.title, .text("또 고침"))
        #expect(model.state.lost.isEmpty)

        if way == .elsewhere { window?.leave() } else { window?.wentBehind() }
        #expect(window?.open == nil)
        window?.wentBehind()
        window = nil
        #expect(model.state.lost.map(\.changes) == [[.title: .text("또 고침")]])
    }

    /// The user's own answer throws it away, and one that is taken is over: neither comes back as a line, whatever the
    /// closing sheet and the window do after it.
    @Test(arguments: [false, true]) func aLostAcceptOpenedAgainAndEndedLeavesNoLine(isTaken: Bool) throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        let lost = try lose(id)
        let window = model.window()
        window.reopen(lost)
        if isTaken {
            work.hold()
            window.accept()
            work.release()
        } else {
            window.requestClose()
            #expect(window.open?.editor.asking == true)
            window.discard()
        }
        #expect(window.open == nil)
        window.close()
        window.dismissed()
        window.wentBehind()
        window.leave()

        #expect(model.state.lost.isEmpty)
        #expect(try queued() == (isTaken ? 1 : 0))
    }

    /// Typed back to what was proposed it holds nothing of the user's: no line comes of it. Behind it stays open, as any
    /// editor that was changed, and its close asks nothing.
    @Test(arguments: [false, true]) func aFailedAcceptTypedBackHoldsNothingToLose(isOpenedAgain: Bool) throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        let window = model.window()
        if isOpenedAgain {
            window.reopen(try lose(id))
        } else {
            window.edit(try card(id))
            window.change(.title, .text("메모 (고침)"))
            try fillTheDisk()
            window.accept()
            #expect(window.open?.editor.saving == .failed)
        }
        window.change(.title, .text("메모"))

        window.wentBehind()
        #expect(window.open?.editor.isChanged == false)
        window.requestClose()
        #expect(window.open == nil)
        #expect(model.state.lost.isEmpty)
    }

    /// Two that failed are two, and one that fails again is told again.
    @Test func eachAcceptThatFailsIsLostOnItsOwn() throws {
        let one = try suggestion(Self.note("메모"))
        let two = try suggestion(Self.note("읽기"))
        model.reload()
        let first = try lose(one)
        let second = try lose(two, title: "읽기 (고침)")
        #expect(model.state.lost.map(\.id) == [first.id, second.id])
        model.window().drop(second)
        #expect(model.state.lost.map(\.id) == [first.id])
        let again = try lose(two, title: "읽기 (고침)")
        #expect(model.state.lost.map(\.id) == [first.id, again.id])

        let window = model.window()
        window.reopen(first)
        try fillTheDisk()
        work.hold()
        window.accept()
        window.requestClose()
        work.release()
        #expect(model.state.lost.map(\.card.id) == [two, one])
        #expect(model.state.lost.last?.id != first.id)
        #expect(model.state.lost.last?.changes == first.changes)
    }

    /// Thrown away it is over in every window, and never goes out.
    @Test func aLostAcceptThrownAwayIsOver() throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        let lost = try lose(id)
        model.window().drop(lost)

        #expect(model.state.lost.isEmpty)
        let window = model.window()
        window.reopen(lost)
        #expect(window.open == nil)
        #expect(try queued() == 0)
        #expect(try card(id).decision == .open)
    }

    /// Opened while the sheet of the last editor still closes: the end of that sheet closes nothing.
    @Test func theEndOfTheLastSheetClosesNoEditorOpenedMeanwhile() throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        let lost = try lose(id)
        let window = model.window()
        window.reopen(lost)
        window.dismissed()
        #expect(window.open?.editor.changes == lost.changes)
    }

    /// The editor open is the user's: the lost one waits for it.
    @Test func aLostAcceptDoesNotOpenOverAnEditor() throws {
        let one = try suggestion(Self.note("메모"))
        let two = try suggestion(Self.note("읽기"))
        model.reload()
        let lost = try lose(one)
        let window = model.window()
        window.edit(try card(two))
        window.change(.title, .text("읽기 (고침)"))

        window.reopen(lost)
        #expect(window.open?.card.id == two)
        #expect(model.state.lost.count == 1)
    }

    /// Another editor open here by the time the first one's accept failed is left alone.
    @Test func anAcceptThatFailsUnderAnotherEditorIsLost() throws {
        let one = try suggestion(Self.note("메모"))
        let two = try suggestion(Self.note("읽기"))
        model.reload()
        let window = model.window()
        try fillTheDisk()
        try acceptHeld(one, in: window)
        window.requestClose()
        window.edit(try card(two))
        window.change(.title, .text("읽기 (고침)"))
        work.release()

        #expect(model.state.lost.map(\.card.id) == [one])
        #expect(window.open?.card.id == two)
        #expect(window.open?.editor.saving == .notYet)
        #expect(window.open?.editor.changes == [.title: .text("읽기 (고침)")])
    }

    /// Decided since, or gone from here: its line says so, and its editor shows what was changed to the user, who closes it.
    @Test(arguments: [false, true]) func aLostAcceptOfACardThatTakesNoneAnyMoreStillShowsWhatWasChanged(isGone: Bool) throws {
        let id = try suggestion(Self.note("메모"))
        model.reload()
        let lost = try lose(id)
        #expect(model.state.takesAccept(id))
        if isGone { try pull(Change(entity: .suggestion, id: id, rev: rev + 1, deleted: true)) } else { _ = try review.dismiss(id) }
        model.reload()

        #expect(!model.state.takesAccept(id))
        #expect(model.state.lost.count == 1)
        let window = model.window()
        window.reopen(lost)
        #expect(window.open?.decided == true)
        #expect(window.open?.editor.changes == lost.changes)
    }

    /// The proposal shown now has no place for the change: it opens over the one that was edited, not without the change.
    @Test func aLostAcceptOpensOverTheCardEditedWhenTheOneShownLacksWhatWasChanged() throws {
        func patch(_ cell: String, _ from: String, _ to: String) -> [String: JSONValue] {
            [
                "entity": .string("item"), "id": .string(Self.item),
                "set": .object([cell: .object(["from": .string(from), "to": .string(to)])]),
            ]
        }
        let id = try suggestion(patch("title", "메모", "메모 2"), action: "patch_item")
        model.reload()
        let lost = try lose(id)
        _ = try suggestion(patch("body", "", "본문"), action: "patch_item", id: id)
        model.reload()
        #expect(model.state.shown?.card(id)?.form?.cells == [.body])

        let window = model.window()
        window.reopen(lost)
        #expect(window.open?.editor.form.cells == [.title])
        #expect(window.open?.editor.value(.title) == .text("메모 (고침)"))
    }

    /// Its form is the card's as it is now: the day another device gave the Item meanwhile stands beside the change.
    @Test func aLostAcceptOpensOverTheItemAsItIsNow() throws {
        func event(until end: String) -> [String: JSONValue] {
            [
                "id": .string(Self.item), "kind": .string("event"), "schema_version": .integer(1), "title": .string("박람회"),
                "starts_at": .string("2026-03-09T01:00:00.000Z"), "ends_at": .string(end), "fields": .object([:]), "rev": .integer(rev + 1),
            ]
        }
        try pull(.item, event(until: "2026-03-09T03:00:00.000Z"))
        let id = try suggestion([
            "entity": .string("item"), "id": .string(Self.item),
            "set": .object(["starts_at": .object(["from": .string("2026-03-09T01:00:00.000Z"), "to": .string("2026-03-09T02:00:00.000Z")])]),
        ], action: "patch_item")
        model.reload()
        let window = model.window()
        window.edit(try card(id))
        let moved = CellValue.when(try CalendarDate(parsing: "2026-03-09"), try WallTime(parsing: "11:30"))
        window.change(.startsAt, moved)
        #expect(window.open?.editor.sends == true)
        try fillTheDisk()
        work.hold()
        window.accept()
        window.requestClose()
        work.release()
        try emptyTheDisk()

        try pull(.item, event(until: "2026-03-09T02:00:00.000Z"))
        model.reload()
        window.reopen(try #require(model.state.lost.first))
        #expect(window.open?.editor.value(.startsAt) == moved)
        #expect(window.open?.editor.sends == false)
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

    /// The first pass at another Hub brings one card.
    func suggestionOfAnotherHub() throws -> String {
        try store.sync.knowHub(hubID: StoreFixture.otherHubID, epoch: StoreFixture.epoch2)
        let id = newID()
        try store.sync.beginPull()
        try store.sync.applyPage(ChangesPage(
            hubID: StoreFixture.otherHubID, epoch: StoreFixture.epoch2,
            changes: [Change(entity: .suggestion, id: id, rev: 1, deleted: false, data: [
                "id": .string(id), "source_artifact_id": .string("7a6b5c4d-3e2f-4a1b-9c8d-7e6f5a4b3c2d"), "action": .string("create_item"),
                "proposed": .object(Self.note("새 Hub")), "evidence": .array([]), "fingerprint": .string(Self.sha), "state": .string("open"),
            ])], nextSince: 1, hasMore: false
        ))
        return id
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
