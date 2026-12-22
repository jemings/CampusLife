import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// The form of a new Item in its window (#176 PR3): it stays until its Items are stored, a save that fails says so on the
/// form it was pressed on or, that form gone, over the list, and no failure, no other window and no window closed by the
/// system loses what was typed. Case for case with Android's ItemCreatorTest where it has the case.
extension AgendaModelTests {
    // MARK: a new Item

    @Test func aTaskFilledInIsStoredPlannedAndShowsInTheListAndItsFormCloses() throws {
        window.startNew()
        window.fill {
            $0.title = "보고서"
            $0.isDated = true
        }
        window.saveNew()
        work.idle()

        #expect(try made() == [ItemData(kind: .task, title: "보고서", dueAt: .at(try Instant(parsing: "2026-03-04T02:00:00.000Z")), fields: ["progress": .string("planned")])])
        #expect(window.state.new == nil)
        #expect(model.state.list?.rows.map(\.title) == ["보고서"])
        #expect(!model.state.isStoring)
    }

    /// #117 decision 7: a repeat's are all stored, or none.
    @Test func aRepeatWhoseSecondItemIsNotStoredStoresNoneAndTheNextSaveStoresEach() throws {
        try repeating()
        try store.db.connection.execute(script: """
            CREATE TRIGGER second BEFORE INSERT ON mutation_outbox WHEN (SELECT count(*) FROM mutation_outbox) = 1
            BEGIN SELECT RAISE(ABORT, 'database or disk is full'); END;
            """)
        window.saveNew()
        work.idle()

        #expect(try made().isEmpty)
        #expect(window.state.new?.saving == .failed)

        try store.db.connection.execute(script: "DROP TRIGGER second")
        window.saveNew()
        work.idle()
        #expect(try made().map(\.title) == ["동아리", "동아리"])
        #expect(window.state.new == nil)
    }

    @Test func aSaveTheStoreFailsKeepsTheFormAsTypedAndSaysSoAndTheNextOneStoresItOnce() throws {
        try fillTheDisk()
        typed()
        let draft = window.state.new?.draft
        window.saveNew()
        work.idle()

        #expect(window.state.new?.draft == draft)
        #expect(window.state.new?.saving == .failed)
        #expect(window.state.new?.misses == 1)
        #expect(model.state.lost.isEmpty)
        #expect(try made().isEmpty)

        try emptyTheDisk()
        window.saveNew()
        work.idle()
        #expect(try made().count == 1)
        #expect(window.state.new == nil)
    }

    /// The failure stays said while it is typed on.
    @Test func aFormWhoseSaveFailedIsTypedOnAndStoredAsItStandsThen() throws {
        try fillTheDisk()
        typed()
        window.saveNew()
        work.idle()

        window.fill { $0.title = "보고서 2" }
        #expect(window.state.new?.saving == .failed)
        try emptyTheDisk()
        window.saveNew()
        work.idle()

        #expect(try made().map(\.title) == ["보고서 2"])
    }

    @Test func theFormStaysUntilItsItemsAreStoredAndASecondPressMeanwhileMakesNothingMore() throws {
        typed()
        gate.hold()
        window.saveNew()
        window.saveNew()

        #expect(window.state.new?.saving == .storing)
        #expect(window.state.new?.draft.title == "보고서")
        #expect(model.state.isStoring)
        #expect(model.state.storing.isEmpty)

        gate.release()
        work.idle()
        #expect(try made().count == 1)
        #expect(window.state.new == nil)
    }

    @Test func whatIsTypedWhileTheFormIsBeingStoredIsNotTaken() throws {
        typed()
        gate.hold()
        window.saveNew()
        window.fill { $0.title = "고친 제목" }
        window.addNewReminder()
        #expect(window.state.new?.draft.title == "보고서")

        gate.release()
        work.idle()
        #expect(try made() == [ItemData(kind: .task, title: "보고서", fields: ["progress": .string("planned")])])
    }

    @Test func aFormStartedAnewWhileOneIsBeingStoredIsNotClosedByThatSaveAndTakesTyping() throws {
        typed()
        gate.hold()
        window.saveNew()
        window.closeNew()
        window.startNew()
        window.fill { $0.title = "다음" }

        gate.release()
        work.idle()

        #expect(try made().map(\.title) == ["보고서"])
        #expect(window.state.new?.draft.title == "다음")
        #expect(window.state.new?.saving == .notYet)
        #expect(model.state.lost.isEmpty)
    }

    /// Pressed twice, it is lost once.
    @Test func aSaveThatFailsAfterItsFormWasClosedIsLostInEveryWindowAndNotSaidOnTheNextForm() throws {
        let other = model.window()
        try fillTheDisk()
        typed()
        gate.hold()
        window.saveNew()
        window.saveNew()
        window.closeNew()
        window.startNew()
        window.fill { $0.title = "다음" }
        other.startNew()

        gate.release()
        work.idle()

        #expect(model.state.lost.map(\.draft.title) == ["보고서"])
        #expect(model.state.lost.first?.saving == .failed)
        for form in [window.state.new, other.state.new] { #expect(form?.saving == .notYet) }
    }

    @Test func aLostOneIsOpenedAgainAsTypedInAnyWindowOnceAndStored() throws {
        let other = model.window()
        let lost = try lose()

        other.reopen(lost)
        #expect(model.state.lost.isEmpty)
        #expect(other.state.new?.draft == lost.draft)
        #expect(other.state.new?.saving == .failed)
        #expect(other.state.new?.isTyped == true)
        window.reopen(lost)
        #expect(window.state.new == nil)

        try emptyTheDisk()
        other.saveNew()
        work.idle()
        #expect(try made().map(\.title) == ["보고서"])
    }

    /// Two that are lost each stay, and one is not opened over a form that is open.
    @Test func aLostOneStaysThroughFormsOpenedSinceAndUntilItIsThrownAway() throws {
        let first = try lose()
        let second = try lose("발표")
        window.startNew()
        window.reopen(first)
        #expect(window.state.new?.draft.title == "")
        window.closeNew()
        #expect(model.state.lost == [first, second])

        window.drop(first)
        #expect(model.state.lost == [second])
        #expect(try made().isEmpty)
    }

    @Test func aFormThatMakesNothingSaysWhyUntilItIsTypedOnAndQueuesNothing() throws {
        window.startNew()
        window.fill { $0.isDated = true }
        window.saveNew()
        work.idle()

        #expect(window.state.new?.refusal == .noTitle)
        #expect(window.state.new?.saving == .notYet)
        #expect(try made().isEmpty)
        #expect(window.state.new?.misses == 1)
        window.saveNew()
        #expect(window.state.new?.misses == 2)

        window.fill { $0.title = "보고서" }
        #expect(window.state.new?.refusal == nil)
        window.saveNew()
        work.idle()
        #expect(try made().count == 1)
    }

    @Test func aFormWithNothingTypedClosesAsAnItemOpensOrTheListIsLeftAndOneTypedStays() throws {
        window.startNew()
        #expect(window.state.new?.isTyped == false)
        window.open(Self.task)
        #expect(window.state.new == nil)
        window.startNew()
        window.leave()
        #expect(window.state.new == nil)

        typed()
        let form = window.state.new
        #expect(form?.isTyped == true)
        window.open(Self.task)
        window.leave()
        window.enter()
        model.reload()
        try pass(milliseconds: 86_400_000)
        window.startNew()
        #expect(window.state.new == form)

        window.closeNew()
        #expect(window.state.new == nil)
    }

    @Test func aFormIsOfTheWindowItIsOpenedIn() throws {
        let other = model.window()
        typed()
        #expect(other.state.new == nil)
        other.startNew()
        other.fill { $0.title = "발표" }
        window.saveNew()
        work.idle()

        #expect(window.state.new == nil)
        #expect(other.state.new?.draft.title == "발표")
    }

    // MARK: a window the system closed

    @Test func aFormComesBackWithItsWindowAsItWasTypedAndIsStoredOnce() throws {
        typed()
        let kept = try kept()
        let again = model.window()
        again.restore(kept)
        // Until the store tells whether it was stored, it takes nothing.
        #expect(again.state.new?.saving == .storing)
        work.idle()

        #expect(again.state.new == window.state.new)
        #expect(again.state.new?.isTyped == true)
        again.saveNew()
        work.idle()
        #expect(try made().map(\.title) == ["보고서"])
    }

    /// The window closed as the save was pressed, and what it kept may be from before that.
    @Test(arguments: [false, true]) func aFormStoredAsItsWindowClosedDoesNotComeBack(isKeptAsStoring: Bool) throws {
        typed()
        var form = try kept()
        gate.hold()
        window.saveNew()
        if isKeptAsStoring { form = try kept() }
        let again = model.window()
        again.restore(form)

        gate.release()
        work.idle()

        #expect(again.state.new == nil)
        #expect(try made().count == 1)
    }

    /// The process ended before the store had it: it says that it was not stored.
    @Test func aFormWhoseSaveNeverRanComesBackNotStored() throws {
        typed()
        gate.hold()
        window.saveNew()
        let form = try kept()
        gate.release()
        work.idle()
        try store.db.connection.execute(script: "DELETE FROM mutation_outbox")
        let again = model.window()
        again.restore(form)
        work.idle()

        #expect(again.state.new?.saving == .failed)
        #expect(again.state.new?.draft.title == "보고서")
    }

    /// The app lived on as its window was gone, so the failure was said over the lists: the form has it back.
    @Test func aFormLostWhileItsWindowWasGoneComesBackWithItAndIsLostNoMore() throws {
        try fillTheDisk()
        var closing: AgendaWindow? = model.window()
        closing?.startNew()
        closing?.fill { $0.title = "보고서" }
        gate.hold()
        closing?.saveNew()
        let form = try #require(closing?.state.new)
        closing = nil
        let again = model.window()
        again.restore(form)
        gate.release()
        work.idle()

        #expect(model.state.lost.isEmpty)
        #expect(again.state.new?.saving == .failed)
        #expect(try made().isEmpty)
    }

    /// It lives on where it was opened again, and comes back with that window; thrown away, it comes back nowhere.
    @Test(arguments: [false, true]) func aLostOneThatIsOverDoesNotComeBackWithItsFirstWindow(isOpenedAgain: Bool) throws {
        let first = try lose()
        let other = model.window()
        if isOpenedAgain { other.reopen(first) } else { other.drop(first) }

        let again = model.window()
        again.restore(first)
        work.idle()
        #expect(again.state.new == nil)
        #expect(model.state.lost.isEmpty)

        guard let taken = other.state.new else { return #expect(!isOpenedAgain) }
        again.restore(taken)
        work.idle()
        #expect(again.state.new?.draft == first.draft)
    }

    @Test func aFormWhoseWindowIsGoneAsItsSaveFailsIsLostNotForgotten() throws {
        try fillTheDisk()
        var closing: AgendaWindow? = model.window()
        closing?.startNew()
        closing?.fill { $0.title = "보고서" }
        gate.hold()
        closing?.saveNew()
        closing = nil
        gate.release()
        work.idle()

        #expect(model.state.lost.map(\.draft.title) == ["보고서"])
    }

    /// Whether it was stored cannot be read: it may be saved again, which makes its Items once.
    @Test func aFormThatComesBackAsTheStoreCannotBeReadIsKeptAndMadeOnceHoweverOftenItIsSaved() throws {
        typed()
        let form = try kept()
        window.saveNew()
        work.idle()
        try store.db.connection.execute(script: "ALTER TABLE mutation_outbox RENAME TO away")
        let again = model.window()
        again.restore(form)
        work.idle()
        #expect(again.state.new?.saving == .notYet)

        try store.db.connection.execute(script: "ALTER TABLE away RENAME TO mutation_outbox")
        again.saveNew()
        work.idle()
        #expect(again.state.new == nil)
        #expect(try made().count == 1)
    }

    @Test func aFormThatComesBackLeavesOneOpenAloneAndOneClosedMeanwhileIsLost() throws {
        typed()
        let form = try kept()
        let again = model.window()
        again.startNew()
        again.fill { $0.title = "발표" }
        again.restore(form)
        work.idle()
        #expect(again.state.new?.draft.title == "발표")

        let third = model.window()
        gate.hold()
        third.restore(form)
        third.closeNew()
        gate.release()
        work.idle()
        #expect(third.state.new == nil)
        #expect(model.state.lost.map(\.draft.title) == ["보고서"])
    }

    @Test func textThatIsNoFormComesBackAsNone() {
        #expect(NewItem(text: "") == nil)
        #expect(NewItem(text: "{}") == nil)
    }

    // MARK: -

    /// A task typed in window.
    private func typed(_ title: String = "보고서") {
        window.startNew()
        window.fill { $0.title = title }
    }

    /// Two Mondays of a weekly event typed in window.
    private func repeating() throws {
        window.startNew()
        window.fill {
            $0.kind = .event
            $0.title = "동아리"
            $0.repeats = true
            $0.weekdays = [1]
            $0.until = CalendarDate(daysSinceEpoch: $0.from.daysSinceEpoch + 14)
        }
    }

    /// One whose save failed on a full disk after its form was closed.
    private func lose(_ title: String = "보고서") throws -> NewItem {
        if model.state.lost.isEmpty { try fillTheDisk() }
        typed(title)
        gate.hold()
        window.saveNew()
        window.closeNew()
        gate.release()
        work.idle()
        return try #require(model.state.lost.last)
    }

    /// The form of window as text and back, as a window of the app keeps it.
    private func kept() throws -> NewItem {
        let text = try #require(window.state.new?.text)
        return try #require(NewItem(text: text))
    }

    /// The Items that wait to be made at the Hub, in the order they go out.
    private func made() throws -> [ItemData] {
        try store.db.outboxRows(in: [.pending]).sorted { $0.seq < $1.seq }.compactMap { row in
            guard case .createItem(let create) = try WireJSON.decode(Mutation.self, from: Data(row.body.utf8)) else { return nil }
            return create.data
        }
    }
}
