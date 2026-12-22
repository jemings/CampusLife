import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// The Item's screen as a window edits on it (#117 decisions 6 and 9, #176 PR2): what each edit goes out over, what is
/// refused, stored or not, and what ends an edit; case for case with Android's ItemScreenEditTest where it has the case.
extension AgendaModelTests {
    /// Held out of order: the screen shows them sorted, and what goes out as seen is the array as it is.
    static let late = "2026-03-05T00:00:00.000Z"
    static let early = "2026-03-04T12:00:00.000Z"

    // MARK: progress

    @Test func aTasksProgressChosenOnItsScreenIsSentOverTheProgressShown() throws {
        try open(task(Self.task, "보고서", "planned"))

        window.setProgress(.blocked, of: try drawn())
        work.idle()

        #expect(try sent() == [set("planned", "blocked")])
        #expect(try row(Self.task).progress == .blocked)
    }

    @Test func anAssignmentsProgressCanBeNoneAndOneItLacksIsSeenAsNone() throws {
        try open(item(Self.task, "과제", "assignment", fields: [:]))

        window.setProgress(.planned, of: try drawn())
        work.idle()
        window.setProgress(nil, of: try drawn())
        work.idle()

        #expect(try sent() == [set(nil, "planned"), set("planned", nil)])
    }

    @Test func aProgressPressedTwiceOnOneDrawingGoesTheSecondTimeOverTheFirst() throws {
        try open(task(Self.task, "보고서", "planned"))
        let once = try drawn()

        window.setProgress(.inProgress, of: once)
        window.setProgress(.blocked, of: once)
        work.idle()

        #expect(try sent() == [set("planned", "in_progress"), set("in_progress", "blocked")])
    }

    /// The input gives a choice again as it is pressed again. What it is measured by is the last one pressed.
    @Test func theProgressTheItemHasAlreadyWritesNothing() throws {
        try open(task(Self.task, "보고서", "planned"))
        let once = try drawn()

        window.setProgress(.planned, of: once)
        work.idle()
        #expect(try sent().isEmpty)

        window.setProgress(.blocked, of: once)
        window.setProgress(.planned, of: once)
        work.idle()
        #expect(try sent() == [set("planned", "blocked"), set("blocked", "planned")])
    }

    /// The check is not "right after" any more once its Item is edited; another Item's still is.
    @Test func aProgressChosenEndsTheUndoOfThatItemAlone() throws {
        try open(task(Self.task, "보고서", "planned"), task(Self.other, "읽기", "planned"))
        window.check(try row(Self.other))
        window.setProgress(.blocked, of: try drawn())
        #expect(window.state.lastCheck?.row.itemID == Self.other)

        window.check(try row(Self.task))
        window.setProgress(.inProgress, of: try drawn())
        #expect(window.state.lastCheck == nil)
    }

    // MARK: reminders

    @Test func aReminderRemovedOnTheScreenIsSentOverTheArrayAsHeldNotAsShown() throws {
        try open(report())

        window.removeReminder(try Instant(parsing: Self.early), of: try drawn())
        work.idle()

        #expect(try sent() == [reminders([Self.late, Self.early], [Self.late])])
    }

    @Test func aReminderAddedOnTheScreenGoesAfterTheOnesHeldOverTheArrayAsHeld() throws {
        try open(report())

        window.startReminder(of: try drawn())
        window.pickReminder(try minute("2026-03-03", "09:00"))
        window.addReminder(to: try drawn())
        #expect(window.state.reminder?.saving == .storing)
        work.idle()

        #expect(try sent() == [reminders([Self.late, Self.early], [Self.late, Self.early, "2026-03-03T00:00:00.000Z"])])
        #expect(window.state.reminder == nil)
    }

    /// The input begins at the due time, which is what most reminders are counted from, or at the hour that begins next.
    @Test func aReminderIsAddedFromTheDueTimeOrFromTheNextHourOnceThatIsPast() throws {
        try open(report())
        window.startReminder(of: try drawn())
        #expect(try window.state.reminder?.picked == minute("2026-03-05", "10:00"))
        #expect(window.state.reminder?.isChanged == false)
        window.cancelReminder()

        try pass(milliseconds: 25 * 3_600_000)
        window.startReminder(of: try drawn())
        #expect(try window.state.reminder?.picked == minute("2026-03-05", "12:00"))
    }

    @Test func aReminderTheItemHasIsRefusedOnTheScreenAndNeverQueued() throws {
        try open(report())
        window.startReminder(of: try drawn())
        window.pickReminder(try minute("2026-03-05", "09:00"))

        window.addReminder(to: try drawn())
        work.idle()

        #expect(window.state.refusal == .alreadyThere)
        #expect(try window.state.reminder?.picked == minute("2026-03-05", "09:00"))
        #expect(window.state.reminder?.saving == .notYet)
        #expect(try sent().isEmpty)
        window.pickReminder(try minute("2026-03-05", "08:00"))
        #expect(window.state.refusal == nil)
    }

    @Test func remindersRemovedTwiceOnOneDrawingGoTheSecondTimeOverTheFirstRemoval() throws {
        try open(report())
        let once = try drawn()

        window.removeReminder(try Instant(parsing: Self.early), of: once)
        window.removeReminder(try Instant(parsing: Self.late), of: once)
        work.idle()

        #expect(try sent() == [reminders([Self.late, Self.early], [Self.late]), reminders([Self.late], [])])
    }

    @Test func remindersThisBuildCannotReadAreEditedOnTheHubAndTheDueTimeStillMovesAlone() throws {
        try open(report(reminders: [Self.late, "내일"]))
        window.removeReminder(try Instant(parsing: Self.late), of: try drawn())
        window.startReminder(of: try drawn())
        window.addReminder(to: try drawn())
        window.cancelReminder()
        work.idle()
        #expect(try sent().isEmpty)

        window.startDue(of: try drawn())
        #expect(window.state.due?.hasReminders == false)
        window.pickDue(try minute("2026-03-04", "10:00"))
        #expect(try move().late == [Instant(parsing: Self.late)])
        window.saveDue()
        work.idle()

        #expect(try sent() == [due("2026-03-05T01:00:00.000Z", "2026-03-04T01:00:00.000Z")])
    }

    // MARK: the due time

    @Test func aDueTimeMovedOnTheScreenProposesItsRemindersMovedByWiresRuleAndSavesBothInOnePatch() throws {
        try open(report())

        window.startDue(of: try drawn())
        #expect(try window.state.due?.picked == minute("2026-03-05", "10:00"))
        #expect(window.dueChange == .unchanged)
        window.pickDue(try minute("2026-03-06", "10:00"))
        #expect(try move().reminders == [Instant(parsing: "2026-03-06T00:00:00.000Z"), Instant(parsing: "2026-03-05T12:00:00.000Z")])
        window.saveDue()
        work.idle()

        #expect(try sent() == [
            due("2026-03-05T01:00:00.000Z", "2026-03-06T01:00:00.000Z")
                .merging(reminders([Self.late, Self.early], ["2026-03-06T00:00:00.000Z", "2026-03-05T12:00:00.000Z"])) { $1 },
        ])
        #expect(window.state.due == nil)
    }

    @Test func aDueTimeMovedBeforeItsRemindersLeftWhereTheyAreWarnsOfTheLateOnesAndSavesTheDueTimeAlone() throws {
        try open(report())

        window.startDue(of: try drawn())
        window.moveReminders(false)
        window.pickDue(try minute("2026-03-04", "20:00"))
        #expect(try move().late == [Instant(parsing: Self.late), Instant(parsing: Self.early)])
        window.saveDue()
        work.idle()

        #expect(try sent() == [due("2026-03-05T01:00:00.000Z", "2026-03-04T11:00:00.000Z")])
    }

    /// The shape is the Hub's to change: the time an input gives with the day says nothing.
    @Test func anAllDayDueDateIsPickedAsADateInItsOwnZone() throws {
        let day: JSONValue = .object(["date": .string("2026-03-05"), "tz": .string("America/New_York")])
        try open(change(["due_at": day, "all_day": .bool(true)]))

        window.startDue(of: try drawn())
        #expect(window.state.due?.allDay == true)
        window.pickDue(try minute("2026-03-05", "17:00"))
        #expect(window.state.due?.isChanged == false)
        window.pickDue(try minute("2026-03-07", "17:00"))
        window.saveDue()
        work.idle()

        let to: JSONValue = .object(["date": .string("2026-03-07"), "tz": .string("America/New_York")])
        #expect(try sent() == [[ItemEdits.due: SetEntry(seen: .value(day), to: to)]])
    }

    /// #176 decision 5: an input gives back a minute, so an untouched one would cut the seconds off.
    @Test func savingADueTimeLeftAsDrawnQueuesNothingAndClosesTheEdit() throws {
        try open(report(due: "2026-03-05T14:59:59.999Z"))

        window.startDue(of: try drawn())
        window.moveReminders(false)
        window.pickDue(try minute("2026-03-06", "23:59"))
        window.pickDue(try minute("2026-03-05", "23:59"))
        window.saveDue()
        work.idle()

        #expect(window.state.due == nil)
        #expect(try sent().isEmpty)
    }

    @Test func anItemWithoutADueTimeIsGivenTheOneTheInputShows() throws {
        try open(change(["fields": .object(["progress": .string("planned")])]))

        window.startDue(of: try drawn())
        #expect(try window.state.due?.picked == minute("2026-03-04", "11:00"))
        #expect(window.state.due?.isMove == false)
        window.saveDue()
        work.idle()

        #expect(try sent() == [[ItemEdits.due: SetEntry(seen: .value(.null), to: .string("2026-03-04T02:00:00.000Z"))]])
    }

    /// D18: the Hub decides between the two, so both must reach it as they were seen.
    @Test func aDueTimeAnotherDeviceMovedWhileItWasEditedIsNeitherSavedOverNorTakenAsTheDrawnOne() throws {
        try open(report())
        window.startDue(of: try drawn())
        window.pickDue(try minute("2026-03-06", "10:00"))

        try pull(report(due: "2026-03-09T01:00:00.000Z", reminders: []))
        #expect(try window.state.due?.picked == minute("2026-03-06", "10:00"))
        window.saveDue()
        work.idle()

        #expect(try sent() == [
            due("2026-03-05T01:00:00.000Z", "2026-03-06T01:00:00.000Z")
                .merging(reminders([Self.late, Self.early], ["2026-03-06T00:00:00.000Z", "2026-03-05T12:00:00.000Z"])) { $1 },
        ])
    }

    @Test func whileTheDueTimeIsEditedItsRemindersTakeNoEditAndTheyDoAgainOnceItIsClosed() throws {
        try open(report())
        window.startReminder(of: try drawn())
        window.startDue(of: try drawn())
        #expect(window.state.reminder == nil)

        window.removeReminder(try Instant(parsing: Self.early), of: try drawn())
        #expect(window.state.refusal == .dueOpen)
        window.startReminder(of: try drawn())
        #expect(window.state.reminder == nil)
        work.idle()
        #expect(try sent().isEmpty)

        window.cancelDue()
        #expect(window.state.refusal == nil)
        window.removeReminder(try Instant(parsing: Self.early), of: try drawn())
        work.idle()
        #expect(try sent() == [reminders([Self.late, Self.early], [Self.late])])
    }

    @Test func aReminderRemovedBeforeTheDueTimeIsEditedMovesWithItAsEdited() throws {
        try open(report())
        let once = try drawn()

        window.removeReminder(try Instant(parsing: Self.early), of: once)
        window.startDue(of: once)
        window.pickDue(try minute("2026-03-06", "10:00"))
        window.saveDue()
        work.idle()

        #expect(try sent() == [
            reminders([Self.late, Self.early], [Self.late]),
            due("2026-03-05T01:00:00.000Z", "2026-03-06T01:00:00.000Z")
                .merging(reminders([Self.late], ["2026-03-06T00:00:00.000Z"])) { $1 },
        ])
    }

    @Test func aDueTimeSavedTwiceOnOneDrawingStartsTheSecondTimeFromTheFirstSaveItsRemindersToo() throws {
        try open(report(reminders: [Self.late]))
        let once = try drawn()
        window.startDue(of: once)
        window.pickDue(try minute("2026-03-06", "10:00"))
        window.saveDue()
        work.idle()

        window.startDue(of: once)
        #expect(try window.state.due?.picked == minute("2026-03-06", "10:00"))
        window.pickDue(try minute("2026-03-07", "10:00"))
        window.saveDue()
        work.idle()

        #expect(try sent().last == due("2026-03-06T01:00:00.000Z", "2026-03-07T01:00:00.000Z")
            .merging(reminders(["2026-03-06T00:00:00.000Z"], ["2026-03-07T00:00:00.000Z"])) { $1 })
    }

    @Test func aDueTimeOutsideTheYearsTheContractWritesIsRefusedOnTheScreenAndNeverQueued() throws {
        try open(report())
        window.startDue(of: try drawn())
        window.pickDue(try minute("0001-01-01", "08:00"))

        window.saveDue()
        work.idle()

        #expect(window.state.refusal == .outOfYears)
        #expect(try window.state.due?.picked == minute("0001-01-01", "08:00"))
        #expect(try sent().isEmpty)
    }

    // MARK: writes that wait, and writes that are not stored (#205)

    @Test func aDueTimeBeingStoredTakesNoEditAndNoSecondSaveAndClosesOnceItIsStored() throws {
        try open(report(reminders: []))
        window.startDue(of: try drawn())
        window.pickDue(try minute("2026-03-06", "10:00"))
        gate.hold()
        window.saveDue()
        #expect(model.state.storing == [Self.task])

        window.pickDue(try minute("2026-03-07", "10:00"))
        window.moveReminders(false)
        window.saveDue()
        #expect(try window.state.due?.picked == minute("2026-03-06", "10:00"))
        #expect(window.state.due?.movesReminders == true)
        gate.release()
        work.idle()

        #expect(window.state.due == nil)
        #expect(try sent() == [due("2026-03-05T01:00:00.000Z", "2026-03-06T01:00:00.000Z")])
    }

    /// The save asked for ends on its own, and does not touch the edit begun since.
    @Test func aDueTimeClosedWhileItIsBeingStoredIsStoredAndLeavesTheNextEditAlone() throws {
        try open(report(reminders: []))
        window.startDue(of: try drawn())
        window.pickDue(try minute("2026-03-06", "10:00"))
        gate.hold()
        window.saveDue()

        window.cancelDue()
        window.startDue(of: try drawn())
        window.pickDue(try minute("2026-03-08", "10:00"))
        gate.release()
        work.idle()

        #expect(try sent() == [due("2026-03-05T01:00:00.000Z", "2026-03-06T01:00:00.000Z")])
        #expect(try window.state.due?.picked == minute("2026-03-08", "10:00"))
        #expect(window.state.due?.saving == .notYet)
    }

    @Test func aProgressTheStoreFailsIsNotTakenAndSaysSoAndTheNextOneGoesOverTheProgressShown() throws {
        try open(task(Self.task, "보고서", "planned"))
        try fillTheDisk()
        window.setProgress(.blocked, of: try drawn())
        work.idle()
        #expect(try row(Self.task).progress == .planned)
        #expect(saysOfItem(window) == .unsaved("보고서"))

        try emptyTheDisk()
        window.setProgress(.inProgress, of: try drawn())
        #expect(saysOfItem(window) == nil)
        work.idle()

        #expect(try sent() == [set("planned", "in_progress")])
    }

    @Test func aReminderTheStoreFailsKeepsWhatWasPickedAndTheNextPressStoresIt() throws {
        try open(report(reminders: [Self.late]))
        window.startReminder(of: try drawn())
        window.pickReminder(try minute("2026-03-03", "09:00"))
        try fillTheDisk()
        window.addReminder(to: try drawn())
        work.idle()
        #expect(saysOfItem(window) == .unsaved("보고서"))
        #expect(try window.state.reminder?.picked == minute("2026-03-03", "09:00"))
        #expect(window.state.reminder?.saving == .failed)

        try emptyTheDisk()
        window.addReminder(to: try drawn())
        work.idle()

        #expect(try sent() == [reminders([Self.late], [Self.late, "2026-03-03T00:00:00.000Z"])])
        #expect(window.state.reminder == nil)
        #expect(saysOfItem(window) == nil)
    }

    @Test func aDueTimeTheStoreFailsKeepsWhatWasPickedAndTheNextPressStoresIt() throws {
        try open(report(reminders: []))
        window.startDue(of: try drawn())
        window.pickDue(try minute("2026-03-06", "10:00"))
        try fillTheDisk()
        window.saveDue()
        work.idle()
        #expect(saysOfItem(window) == .unsaved("보고서"))
        #expect(try window.state.due?.picked == minute("2026-03-06", "10:00"))
        #expect(window.state.due?.saving == .failed)

        try emptyTheDisk()
        window.saveDue()
        work.idle()

        #expect(try sent() == [due("2026-03-05T01:00:00.000Z", "2026-03-06T01:00:00.000Z")])
        #expect(window.state.due == nil)
        #expect(saysOfItem(window) == nil)
    }

    /// A save lost after its Item was closed is said on the list, and a check lost there on the Item's screen.
    @Test func whatIsNotStoredIsSaidWhereTheUserIs() throws {
        try open(report(reminders: []), task(Self.other, "읽기", "planned"))
        window.startDue(of: try drawn())
        window.pickDue(try minute("2026-03-06", "10:00"))
        try fillTheDisk()
        gate.hold()
        window.saveDue()
        window.close()
        gate.release()
        work.idle()
        #expect(saysOfItem(window) == nil)
        #expect(says(window) == .unsaved("보고서"))

        window.check(try row(Self.other))
        work.idle()
        window.open(Self.other)

        #expect(says(window) == nil)
        #expect(saysOfItem(window) == .failed("읽기"))
        // Said there, it is not said again on the list the user comes back to later.
        window.showed(window.state.itemLine(over: model.state))
        window.leave()
        window.enter()
        #expect(saysOfItem(window) == nil)
        window.close()
        #expect(says(window) == .unsaved("보고서"))
    }

    /// Two edits of two keys that both fail are two things lost, and the next edit of the Item ends both.
    @Test func editsOfTwoKeysThatFailAreEachCounted() throws {
        try open(report())
        try fillTheDisk()
        gate.hold()
        window.removeReminder(try Instant(parsing: Self.early), of: try drawn())
        window.setProgress(.blocked, of: try drawn())
        window.close()
        gate.release()
        work.idle()
        #expect(says(window) == .unsaved("보고서"))
        #expect(others(window) == 1)

        window.check(try row(Self.task))
        #expect(others(window) == 0)
    }

    /// What another device cancelled can still be edited on its screen, unlike the check of its row.
    @Test func aProgressNotStoredIsSaidThoughAnotherDeviceCancelledTheItem() throws {
        try open(task(Self.task, "보고서", "planned"))
        try fillTheDisk()
        window.setProgress(.blocked, of: try drawn())
        work.idle()

        try pull(task(Self.task, "보고서", "cancelled"))

        #expect(saysOfItem(window) == .unsaved("보고서"))
    }

    @Test func afterTheHubTakesAnEditBackTheNextOneGoesOverTheValueDrawnAgain() throws {
        try open(task(Self.task, "보고서", "planned"))
        window.setProgress(.blocked, of: try drawn())
        work.idle()
        try store.sync.onResults(try store.batch().map { MutationResult(mutationID: $0, result: .rejected, reason: .schema) })
        model.reload()
        work.idle()
        #expect(try row(Self.task).progress == .planned)

        window.setProgress(.inProgress, of: try drawn())
        work.idle()

        #expect(try sent() == [set("planned", "in_progress")])
    }

    // MARK: what ends an edit, and what does not

    @Test func closingTheItemOrOpeningAnotherEndsWhatWasEditedAndOpeningTheSameOneKeepsIt() throws {
        try open(report(), task(Self.other, "읽기", "planned"))
        window.startDue(of: try drawn())
        window.pickDue(try minute("2026-03-06", "10:00"))

        window.open(Self.task)
        #expect(try window.state.due?.picked == minute("2026-03-06", "10:00"))
        window.open(Self.other)
        #expect(window.state.due == nil)

        window.open(Self.task)
        window.startReminder(of: try drawn())
        window.pickReminder(try minute("2026-03-03", "09:00"))
        window.close()
        #expect(window.state.reminder == nil)
    }

    /// Neither another section, a pass, midnight nor the app coming to the front takes what was picked; an edit in which
    /// nothing was does not wait for the user to come back.
    @Test func goingElsewhereAPassAndMidnightLeaveWhatWasPicked() throws {
        try open(report())
        window.startDue(of: try drawn())
        window.leave()
        #expect(window.state.due == nil)
        window.enter()

        window.startDue(of: try drawn())
        window.pickDue(try minute("2026-03-06", "10:00"))
        window.leave()
        window.enter()
        try pull(report(due: "2026-03-09T01:00:00.000Z"))
        try pass(milliseconds: 24 * 3_600_000)
        model.lookAgain()
        #expect(try window.state.due?.picked == minute("2026-03-06", "10:00"))
        #expect(window.state.due?.isChanged == true)
        window.cancelDue()

        window.startReminder(of: try drawn())
        window.leave()
        #expect(window.state.reminder == nil)
        window.enter()
        window.startReminder(of: try drawn())
        window.pickReminder(try minute("2026-03-03", "09:00"))
        window.leave()
        window.enter()
        #expect(try window.state.reminder?.picked == minute("2026-03-03", "09:00"))
    }

    /// The Item is gone: there is nothing to save to and nothing to press again.
    @Test func aSaveOfAnItemThatWentToTheTrashMeanwhileClosesTheEditAndIsNoFailure() throws {
        try open(report())
        window.startDue(of: try drawn())
        window.pickDue(try minute("2026-03-06", "10:00"))
        try pull(Change(entity: .item, id: Self.task, rev: rev + 1, deleted: true))

        window.saveDue()
        work.idle()

        #expect(window.state.due == nil)
        #expect(saysOfItem(window) == nil)
        #expect(try sent().isEmpty)
    }

    // MARK: windows

    @Test func anEditIsOfTheWindowItIsMadeIn() throws {
        try open(report())
        let second = model.window()
        second.enter()
        second.open(Self.task)

        window.startDue(of: try drawn())
        window.pickDue(try minute("2026-03-06", "10:00"))
        #expect(second.state.due == nil)
        second.startReminder(of: try drawn())
        second.pickReminder(try minute("2026-03-05", "09:00"))
        second.addReminder(to: try drawn())
        #expect(second.state.refusal == .alreadyThere)
        #expect(window.state.refusal == nil)
        #expect(window.state.reminder == nil)
        second.close()
        #expect(try window.state.due?.picked == minute("2026-03-06", "10:00"))
    }

    /// Another window's edits are this device's own: the save goes over them, and moves the reminders they left. The Hub
    /// would answer the values drawn before them with a conflict of this device with itself.
    @Test func aDueTimeSavedAfterAnotherWindowsEditsGoesOverThem() throws {
        try open(report())
        let second = model.window()
        window.startDue(of: try drawn())
        window.pickDue(try minute("2026-03-07", "10:00"))
        second.removeReminder(try Instant(parsing: Self.early), of: try drawn())
        work.idle()
        second.startDue(of: try drawn())
        second.pickDue(try minute("2026-03-06", "10:00"))
        second.saveDue()
        work.idle()

        #expect(try move().reminders == [Instant(parsing: "2026-03-07T00:00:00.000Z")])
        window.saveDue()
        work.idle()

        #expect(try sent().last == due("2026-03-06T01:00:00.000Z", "2026-03-07T01:00:00.000Z")
            .merging(reminders(["2026-03-06T00:00:00.000Z"], ["2026-03-07T00:00:00.000Z"])) { $1 })
    }

    /// What the input shows is no pick: saved as it was, it does not put back what another window moved since.
    @Test func aDueTimeLeftAsDrawnWritesNothingThoughAnotherWindowMovedItSince() throws {
        try open(report())
        let second = model.window()
        window.startDue(of: try drawn())
        second.startDue(of: try drawn())
        second.pickDue(try minute("2026-03-06", "10:00"))
        second.saveDue()
        work.idle()

        window.saveDue()
        work.idle()

        #expect(window.state.due == nil)
        #expect(try sent().count == 1)
    }

    // MARK: -

    /// changes pulled, and the Item task open in window.
    func open(_ changes: Change...) throws {
        rev = changes.map(\.rev).max() ?? rev
        try store.sync.beginPull()
        try store.sync.applyPage(store.lastPage(cursor: rev, changes))
        model.reload()
        work.idle()
        window.open(Self.task)
    }

    /// The Item task as the screen draws it now.
    func drawn() throws -> AgendaModel.ItemDrawn {
        guard case .here(let item) = model.state.shown(Self.task) else { throw StoreError.refused("the Item does not show") }
        return item
    }

    /// The task due 2026-03-05 10:00 in Seoul, with reminders.
    func report(due: String = "2026-03-05T01:00:00.000Z", reminders: [String] = [AgendaModelTests.late, AgendaModelTests.early]) -> Change {
        let held: JSONValue = reminders.isEmpty ? .null : .array(reminders.map(JSONValue.string))
        return change([
            "due_at": .string(due), "fields": .object(["progress": .string("planned"), "reminders": held].filter { $0.value != .null }),
        ])
    }

    /// The task with columns over those every Item has.
    func change(_ columns: [String: JSONValue]) -> Change {
        rev += 1
        let every: [String: JSONValue] = [
            "id": .string(Self.task), "kind": .string("task"), "schema_version": .integer(1), "title": .string("보고서"),
            "fields": .object(["progress": .string("planned")]), "rev": .integer(rev),
        ]
        return Change(entity: .item, id: Self.task, rev: rev, deleted: false, data: every.merging(columns) { $1 })
    }

    func reminders(_ seen: [String], _ to: [String]) -> [String: SetEntry] {
        func json(_ held: [String]) -> JSONValue { held.isEmpty ? .null : .array(held.map(JSONValue.string)) }
        return [ItemEdits.reminders: SetEntry(seen: .value(json(seen)), to: json(to))]
    }

    func due(_ seen: String, _ to: String) -> [String: SetEntry] {
        [ItemEdits.due: SetEntry(seen: .value(.string(seen)), to: .string(to))]
    }

    func minute(_ date: String, _ time: String) throws -> DisplayedMinute {
        DisplayedMinute(date: try CalendarDate(parsing: date), time: try WallTime(parsing: time))
    }

    /// What the due time picked in window would write.
    func move() throws -> ItemEdits.DueMove {
        guard case .saves(let move)? = window.dueChange else { throw StoreError.refused("\(String(describing: window.dueChange)) saves nothing") }
        return move
    }

    /// What window says on the screen of the Item open.
    func saysOfItem(_ window: AgendaWindow) -> Says? {
        says(window.state.itemLine(over: model.state))
    }

    func emptyTheDisk() throws {
        try store.db.connection.execute(script: "DROP TRIGGER full;")
    }
}
