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
        #expect(window.state.new?.refusal == nil)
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
        work.idle()

        #expect(again.state.new == window.state.new)
        #expect(again.state.new?.isTyped == true)
        again.saveNew()
        work.idle()
        #expect(try made().map(\.title) == ["보고서"])
    }

    /// It is not said to be stored while the store is asked, however often its window is made again, and what the user makes
    /// of it meanwhile stands: typed on it stays, and closed it is thrown away, not lost.
    @Test func aFormNeverSavedTakesTypingAtOnceAsItComesBack() throws {
        typed()
        let form = try kept()
        gate.hold()
        let again = model.window(), third = model.window(), closed = model.window()
        again.restore(form)
        #expect(again.state.new?.saving == .notYet)
        third.restore(try #require(again.state.kept))
        closed.restore(form)
        closed.closeNew()
        again.fill { $0.title = "보고서 2" }
        gate.release()
        work.idle()

        #expect(again.state.new?.draft.title == "보고서 2")
        #expect(third.state.new?.saving == .notYet)
        #expect(closed.state.new == nil)
        #expect(model.state.lost.isEmpty)
    }

    /// One whose failure was said says so again at once, and closed meanwhile it is thrown away too.
    @Test func aFormWhoseSaveFailedComesBackSayingSoAtOnce() throws {
        try fillTheDisk()
        typed()
        window.saveNew()
        work.idle()
        let form = try kept()
        gate.hold()
        let again = model.window(), closed = model.window()
        again.restore(form)
        closed.restore(form)
        closed.closeNew()
        #expect(again.state.new?.saving == .failed)
        gate.release()
        work.idle()

        #expect(again.state.new == window.state.new)
        #expect(model.state.lost.isEmpty)
    }

    /// D4: the Outbox forgets its answers after 60 days, and with them from what the Items here were made. So the form is
    /// said to be stored, not to have failed, and saved again it makes nothing.
    @Test(arguments: [1, 3]) func aFormStoredLongAgoComesBackSaidToBeStored(weeks: Int) throws {
        try repeating(weeks: weeks)
        let form = try keptAsItIsStored()
        #expect(try creates().count == weeks)
        try hubTakes(try creates())

        let again = try restarted().window()
        again.restore(form)
        work.idle()
        #expect(again.state.new?.saving == .notYet)
        #expect(again.state.new?.refusal == .made)

        again.saveNew()
        work.idle()
        #expect(again.state.new?.refusal == .made)
        #expect(try creates().isEmpty)
    }

    /// Nothing here tells of it any more, as of an Item purged since: it may be saved again, and that is the same create, of
    /// which the Hub makes nothing more.
    @Test(arguments: [1, 3]) func aFormNothingHereTellsOfMakesTheSameItemsAgain(weeks: Int) throws {
        try repeating(weeks: weeks)
        let form = try keptAsItIsStored()
        let first = try creates()
        try hubTakes(first, purges: true)

        let again = try restarted().window()
        again.restore(form)
        work.idle()
        #expect(again.state.new?.saving == .failed)
        again.saveNew()
        work.idle()

        #expect(again.state.new == nil)
        #expect(first.count == weeks)
        #expect(try creates() == first)
    }

    /// Nothing here tells that it was stored. The Hub answers a Mutation it knows without a look at what it holds now, so a
    /// change goes out as a Mutation of its own for the same Item: refused (id_reuse) where the Hub has that, or else made.
    @Test func aFormChangedSinceGoesOutAsAnotherMutationOfTheSameItem() throws {
        typed()
        let form = try keptAsItIsStored()
        let first = try #require(try creates().first)
        try hubTakes([first], purges: true)

        let again = try restarted().window()
        again.restore(form)
        work.idle()
        again.fill { $0.title = "보고서 2" }
        again.saveNew()
        work.idle()

        let second = try #require(try creates().first)
        #expect(second.data.title == "보고서 2")
        #expect(second.id == first.id)
        #expect(second.mutationID != first.mutationID)
    }

    /// How a form is changed after it made its Items: of one Item and of Mondays, more of them, fewer and as many.
    enum Edit: CaseIterable {
        case title, titles, weekday, longer, shorter

        func make(_ draft: inout ItemCreate.Draft) {
            switch self {
            case .title, .titles: draft.title = "발표"
            case .weekday: draft.weekdays = [1, 3]
            case .longer: draft.until = CalendarDate(daysSinceEpoch: draft.until.daysSinceEpoch + 7)
            case .shorter: draft.until = CalendarDate(daysSinceEpoch: draft.until.daysSinceEpoch - 14)
            }
        }
    }

    /// What a form made is not changed by that form (D39). The Hub would refuse the changed Items one by one and make the
    /// others, so a day would be there twice; and fewer of them would go out as nothing, as if they were stored.
    @Test(arguments: Edit.allCases, [false, true])
    func aFormChangedSinceItMadeItsItemsMakesNothingMoreAndSaysSo(edit: Edit, isForgotten: Bool) throws {
        if edit == .title { typed() } else { try repeating(weeks: 5) }
        let form = try kept()
        window.saveNew()
        work.idle()
        if isForgotten { try hubTakes(try creates()) }
        let first = try creates()
        gate.hold()
        let again = model.window()
        again.restore(form)
        again.fill(edit.make)
        let draft = again.state.new?.draft
        gate.release()
        work.idle()

        // It is not taken from under the user, who is told as soon as the store tells.
        #expect(again.state.new?.draft == draft)
        #expect(again.state.new?.refusal == .made)
        #expect(again.state.new?.saving == .notYet)
        #expect(again.state.new?.misses == 1)

        for misses in 2...3 {
            again.saveNew()
            work.idle()
            #expect(try creates() == first)
            #expect(again.state.new?.draft == draft)
            #expect(again.state.new?.refusal == .made)
            #expect(again.state.new?.saving == .notYet)
            #expect(again.state.new?.misses == misses)
        }
    }

    /// What was done last in a form said to be made as the app ends.
    enum Last: CaseIterable { case nothing, typed, saved }

    /// The app ends over it: what was typed comes back, and why it is not stored.
    @Test(arguments: Edit.allCases, Last.allCases)
    func aFormChangedSinceItMadeItsItemsComesBackWithItsWindow(edit: Edit, last: Last) throws {
        if edit == .title { typed() } else { try repeating(weeks: 5) }
        let form = try kept()
        window.saveNew()
        work.idle()
        let first = try creates()
        gate.hold()
        let changed = model.window()
        changed.restore(form)
        changed.fill(edit.make)
        gate.release()
        work.idle()
        if last == .typed { changed.fill { $0.title += " 2" } }
        gate.hold()
        if last == .saved { changed.saveNew() }
        let text = try #require(changed.state.kept)
        gate.release()
        work.idle()

        let again = try restarted().window()
        again.restore(text)
        work.idle()

        #expect(again.state.new?.draft == changed.state.new?.draft)
        #expect(again.state.new?.refusal == .made)
        #expect(again.state.new?.saving == .notYet)
        #expect(try creates() == first)
    }

    /// Said to be made, and nothing here tells of it any more: the save goes out, and that it failed is what is said.
    @Test func aSaveThatFailsOnceNothingTellsOfTheItemsSaysOnlyThat() throws {
        typed()
        let form = try keptAsItIsStored()
        try hubTakes(try creates())
        let again = model.window()
        again.restore(form)
        work.idle()
        #expect(again.state.new?.refusal == .made)

        let ids = try #require(again.state.new.map { derivedID($0.seed, "item", 0) })
        try pull([Change(entity: .item, id: ids, rev: rev + 1, deleted: true)])
        try fillTheDisk()
        again.saveNew()
        work.idle()
        #expect(again.state.new?.saving == .failed)
        #expect(again.state.new?.refusal == nil)
    }

    /// Changed back it is as it was made, which is stored.
    @Test func aFormChangedBackToWhatItMadeClosesAsStored() throws {
        try repeating(weeks: 5)
        let form = try kept(), draft = try #require(window.state.new?.draft)
        window.saveNew()
        work.idle()
        let first = try creates()
        gate.hold()
        let again = model.window()
        again.restore(form)
        again.fill(Edit.weekday.make)
        gate.release()
        work.idle()

        again.fill { $0 = draft }
        #expect(again.state.new?.refusal == nil)
        again.saveNew()
        work.idle()
        #expect(again.state.new == nil)
        #expect(try creates() == first)
    }

    /// Saved again before the store told that it was stored: that save tells, once.
    @Test func aFormSavedAgainBeforeTheStoreToldIsToldOnce() throws {
        try repeating(weeks: 5)
        let form = try kept()
        window.saveNew()
        work.idle()
        let first = try creates()
        gate.hold()
        let same = model.window(), changed = model.window()
        same.restore(form)
        same.saveNew()
        changed.restore(form)
        changed.fill(Edit.weekday.make)
        changed.saveNew()
        gate.release()
        work.idle()

        #expect(same.state.new == nil)
        #expect(changed.state.new?.refusal == .made)
        #expect(changed.state.new?.misses == 1)
        #expect(model.state.lost.isEmpty)
        #expect(try creates() == first)
    }

    /// Two windows came back with one form: one of its save, and one reopened there after that failed.
    @Test func aFormThatTwoWindowsKeptMakesItsItemsOnce() throws {
        try fillTheDisk()
        try repeating(weeks: 5)
        gate.hold()
        window.saveNew()
        let one = try kept()
        window.closeNew()
        gate.release()
        work.idle()
        window.reopen(try #require(model.state.lost.first))
        window.fill(Edit.weekday.make)
        let two = try kept()
        try emptyTheDisk()

        let app = try restarted()
        let first = app.window(), second = app.window()
        first.restore(one)
        second.restore(two)
        work.idle()
        first.saveNew()
        work.idle()
        #expect(try creates().count == 5)
        second.saveNew()
        work.idle()

        #expect(try creates().count == 5)
        #expect(second.state.new?.refusal == .made)
    }

    /// The first of its Items was deleted for good since, and the others are here. From what they were made is forgotten.
    @Test func aRepeatWhoseFirstItemIsGoneIsMadeStill() throws {
        try repeating(weeks: 5)
        let form = try keptAsItIsStored()
        let first = try #require(try creates().first)
        try hubTakes(try creates())
        try pull([Change(entity: .item, id: first.id, rev: rev + 1, deleted: true)])
        let again = model.window(), changed = model.window()
        gate.hold()
        again.restore(form)
        changed.restore(form)
        changed.fill(Edit.longer.make)
        changed.saveNew()
        gate.release()
        work.idle()

        #expect(again.state.new?.refusal == .made)
        #expect(changed.state.new?.refusal == .made)
        #expect(try creates().isEmpty)
    }

    /// Closed while that was not known yet, it is lost as any other, and says why as it is opened again.
    @Test func aFormChangedSinceItMadeItsItemsAndClosedAsItIsSavedIsLost() throws {
        typed()
        let form = try kept()
        window.saveNew()
        work.idle()
        gate.hold()
        let again = model.window()
        again.restore(form)
        again.fill(Edit.title.make)
        again.saveNew()
        again.closeNew()
        gate.release()
        work.idle()

        let lost = try #require(model.state.lost.first)
        #expect(lost.refusal == .made)
        again.reopen(lost)
        #expect(again.state.new?.draft.title == "발표")
        #expect(again.state.new?.saving == .notYet)
        #expect(try made().map(\.title) == ["보고서"])
    }

    /// Another window went on with it, and has not made its Items: nothing is said to be stored.
    @Test func aFormTypedOnWhoseOwnWentOnInAnotherWindowIsNotSaidToBeMade() throws {
        let first = try lose()
        model.window().reopen(first)
        gate.hold()
        let again = model.window()
        again.restore(try #require(first.text))
        again.fill(Edit.title.make)
        gate.release()
        work.idle()

        #expect(again.state.new?.draft.title == "발표")
        #expect(again.state.new?.saving == .failed)
        #expect(again.state.new?.refusal == nil)
    }

    /// The first window's text is from before: the Item made from the other window is this form's. While the app remembers that
    /// it went on there it is over; after that what it says is stored or not, which it tells. It never comes back as failed.
    @Test(arguments: [false, true], [false, true])
    func aLostOneStoredFromAnotherWindowIsMade(isChanged: Bool, isRestarted: Bool) throws {
        try fillTheDisk()
        typed()
        gate.hold()
        window.saveNew()
        let form = try kept()
        window.closeNew()
        gate.release()
        work.idle()
        try emptyTheDisk()
        let other = model.window()
        other.reopen(try #require(model.state.lost.first))
        if isChanged { other.fill { $0.title = "보고서 2" } }
        other.saveNew()
        work.idle()
        #expect(try creates().count == 1)

        let again = isRestarted ? try restarted().window() : model.window()
        again.restore(form)
        work.idle()

        let isSaid = isChanged && isRestarted
        #expect(again.state.new?.draft.title == (isSaid ? "보고서" : nil))
        #expect(again.state.new?.refusal == (isSaid ? .made : nil))
        again.saveNew()
        work.idle()
        #expect(try creates().count == 1)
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
        let form = try #require(closing?.state.kept)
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
        again.restore(try #require(first.text))
        work.idle()
        #expect(again.state.new == nil)
        #expect(model.state.lost.isEmpty)

        guard let taken = other.state.new else { return #expect(!isOpenedAgain) }
        again.restore(try #require(taken.text))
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

        try fillTheDisk()
        gate.hold()
        window.saveNew()
        let storing = try kept()
        gate.release()
        work.idle()
        let third = model.window()
        gate.hold()
        third.restore(storing)
        #expect(third.state.new?.saving == .storing)
        third.closeNew()
        gate.release()
        work.idle()
        #expect(third.state.new == nil)
        #expect(model.state.lost.map(\.draft.title) == ["보고서"])
    }

    /// As one another build kept. The user hears of it once: until "할 일", where it is said, is left, or a form typed there
    /// since is kept in its place.
    @Test func aFormThatCannotBeReadIsToldOnce() throws {
        for text in ["", "{}"] {
            let again = model.window()
            again.restore(text)
            #expect(again.state.new == nil)
            #expect(again.state.unreadable == text)
            // Its window may be made again before "할 일" was seen.
            again.leave()
            #expect(again.state.kept == text)

            again.enter()
            again.startNew()
            #expect(again.state.kept == text)
            // Its window made again from here on, as after the app ended, says it no more; this one does until it is left.
            again.showedUnreadable()
            #expect(again.state.kept == nil)
            #expect(again.state.unreadable == text)
            again.fill { $0.title = "보고서" }
            #expect(again.state.kept == again.state.new?.text)
            again.closeNew()
            again.leave()
            #expect(again.state.unreadable == nil)
            #expect(again.state.kept == nil)
        }
    }

    /// The Item of a tapped reminder covers the list that says so, so nobody saw it yet: not as the app ends there, nor as the
    /// user goes elsewhere from there.
    @Test func aFormThatCannotBeReadIsNotTakenAsToldUnderAnItem() throws {
        try pull(task(Self.task, "보고서", "planned"))
        window.restore("{}")
        window.open(Self.task)
        #expect(window.state.unreadableLine == nil)
        window.showedUnreadable()
        #expect(window.state.kept == "{}")
        window.leave()
        #expect(window.state.kept == "{}")
        #expect(window.state.unreadableLine == nil)

        window.enter()
        window.close()
        #expect(window.state.unreadableLine == "{}")
        window.showedUnreadable()
        #expect(window.state.kept == nil)
        window.leave()
        #expect(window.state.unreadable == nil)
    }

    /// Said to be made as it comes back, and thrown away before the store told of it: it stays away.
    @Test(arguments: [false, true]) func aFormThrownAwayBeforeTheStoreToldOfItIsNotLost(isForgotten: Bool) throws {
        typed()
        var text = try kept()
        window.saveNew()
        work.idle()
        if isForgotten {
            try hubTakes(try creates())
        } else {
            let changed = model.window()
            changed.restore(text)
            changed.fill { $0.title = "발표" }
            work.idle()
            #expect(changed.state.new?.refusal == .made)
            text = try #require(changed.state.kept)
        }

        let app = try restarted()
        let back = app.window()
        gate.hold()
        back.restore(text)
        back.closeNew()
        gate.release()
        work.idle()
        #expect(back.state.new == nil)
        #expect(app.state.lost.isEmpty)
    }

    /// The text of the first window, closed there before the store told: what it said went on in another.
    @Test func aFormThatWentOnElsewhereAndIsClosedHereIsNotLost() throws {
        try fillTheDisk()
        typed()
        gate.hold()
        window.saveNew()
        let text = try kept()
        window.closeNew()
        gate.release()
        work.idle()
        model.window().reopen(try #require(model.state.lost.first))

        let back = model.window()
        gate.hold()
        back.restore(text)
        back.closeNew()
        gate.release()
        work.idle()
        #expect(model.state.lost.isEmpty)
    }

    /// One fewer than a repeat's most is another list, told by its last Item alone.
    @Test func theLastOfTheMostItemsARepeatMakesCounts() throws {
        let data = UserData(db: store.db)
        let list = (1...ItemCreate.repeatLimit).map { ItemData(kind: .event, title: "\($0)", fields: [:]) }
        let seed = newID()
        try data.createAll(list, from: seed)
        #expect(throws: ItemCreate.Refusal.made) { try data.createAll(list.dropLast(), from: seed) }
    }

    /// A form open there by then is not said to be the one that cannot be read.
    @Test func aFormThatCannotBeReadIsNotToldOverOneOpen() throws {
        typed()
        window.restore("{}")
        #expect(window.state.unreadable == nil)
    }

    // MARK: -

    /// A task typed in window.
    private func typed(_ title: String = "보고서") {
        window.startNew()
        window.fill { $0.title = title }
    }

    /// Mondays of a weekly event typed in window.
    private func repeating(weeks: Int = 2) throws {
        window.startNew()
        window.fill {
            $0.kind = .event
            $0.title = "동아리"
            $0.repeats = true
            $0.weekdays = [1]
            $0.until = CalendarDate(daysSinceEpoch: $0.from.daysSinceEpoch + 7 * weeks)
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

    /// The form of window as the text a window of the app keeps.
    private func kept() throws -> String { try #require(window.state.kept) }

    /// The same, as its window closed while it was being stored; it is stored now.
    private func keptAsItIsStored() throws -> String {
        gate.hold()
        window.saveNew()
        let text = try kept()
        gate.release()
        work.idle()
        return text
    }

    /// The app started again over the same store.
    private func restarted() throws -> AgendaModel {
        let clock = store.clock
        let again = AgendaModel(data: UserData(db: store.db), work: work, now: { clock.now }, timer: timer)
        again.reload()
        work.idle()
        return again
    }

    /// The Hub took creates so long ago that the Outbox forgot them (D24); with purges their Items are gone from it since.
    private func hubTakes(_ creates: [CreateItem], purges: Bool = false) throws {
        try answerAll()
        try pull(creates.map { item($0.id, $0.data.title, $0.data.kind.rawValue, fields: $0.data.fields) })
        if purges { try pull(creates.map { Change(entity: .item, id: $0.id, rev: rev + 1, deleted: true) }) }
        try store.clock.advance(milliseconds: (SyncStore.sentRetentionDays + 1) * 86_400_000)
        #expect(try store.sync.forgetSent() == creates.count)
        #expect(try store.db.outbox(mutationID: creates[0].mutationID) == nil)
    }

    /// The Items that wait to be made at the Hub, in the order they go out.
    private func made() throws -> [ItemData] { try creates().map(\.data) }

    private func creates() throws -> [CreateItem] {
        try store.db.outboxRows(in: [.pending]).sorted { $0.seq < $1.seq }.compactMap { row in
            guard case .createItem(let create) = try WireJSON.decode(Mutation.self, from: Data(row.body.utf8)) else { return nil }
            return create
        }
    }
}
