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

    /// The input gives a choice again as it is pressed again; the last one pressed is what it is the same as.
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
        let item = try drawn()
        window.close()
        window.check(try row(Self.other))
        window.setProgress(.blocked, of: item)
        #expect(says(window) == .storing("읽기"))

        window.check(try row(Self.task))
        window.setProgress(.inProgress, of: item)
        #expect(says(window) == nil)
    }

    /// #238 review F1: a progress chosen in any window is this device's later word on the Item, so no window takes the
    /// check before it back; a check made since does not bring that one's 되돌리기 back.
    @Test func aProgressChosenInOneWindowEndsTheUndoInEveryWindow() throws {
        try open(task(Self.task, "보고서", "planned"))
        window.close()
        let second = model.window()
        second.enter()
        second.open(Self.task)
        window.check(try row(Self.task))
        work.idle()
        #expect(says(window) == .stored("보고서"))
        second.setProgress(.blocked, of: try drawn())
        #expect(says(window) == nil)
        work.idle()
        #expect(says(window) == nil)

        window.undoCheck()
        work.idle()
        #expect(try row(Self.task).progress == .blocked)
        #expect(try sent() == [set("planned", "completed"), set("completed", "blocked")])

        second.check(try row(Self.task))
        work.idle()
        window.undoCheck()
        work.idle()
        #expect(says(window) == nil)
        #expect(try row(Self.task).progress == .completed)
    }

    /// One that is not stored is no word at all: the check is the last again.
    @Test func aProgressChosenThatIsNotStoredLeavesTheUndoOfTheCheck() throws {
        try open(task(Self.task, "보고서", "planned"))
        window.close()
        let second = model.window()
        window.check(try row(Self.task))
        work.idle()
        try fillTheDisk()
        second.setProgress(.blocked, of: try drawn())
        work.idle()
        try emptyTheDisk()

        window.undoCheck()
        work.idle()

        #expect(try sent() == [set("planned", "completed"), set("completed", "planned")])
    }

    /// A due time or a reminder is no word on the progress.
    @Test func aReminderRemovedLeavesTheUndoOfTheCheck() throws {
        try open(report())
        window.close()
        window.check(try row(Self.task))
        work.idle()

        window.removeReminder(try Instant(parsing: Self.early), of: try drawn())
        work.idle()

        #expect(says(window) == .stored("보고서"))
    }

    /// The Hub refused the check: nothing is there to take back, and the row shows that.
    @Test func anUndoOfACheckTheHubRefusedIsNotOfferedAndWritesNothing() throws {
        try open(task(Self.task, "보고서", "planned"))
        window.close()
        window.check(try row(Self.task))
        work.idle()
        try refuseAll()

        window.undoCheck()
        work.idle()
        #expect(try sent().isEmpty)
        #expect(try row(Self.task).progress == .planned)

        window.check(try row(Self.task))
        work.idle()
        try refuseAll()
        model.reload()
        work.idle()
        #expect(says(window) == nil)
    }

    /// Taken back while it waits, a check that is then not stored leaves nothing to put back.
    @Test func anUndoOfAWaitingCheckThatIsNotStoredWritesNothing() throws {
        try open(task(Self.task, "보고서", "planned"))
        window.close()
        try failWrites(to: "completed")
        gate.hold()
        window.check(try row(Self.task))
        window.undoCheck()
        gate.release()
        work.idle()

        #expect(try sent().isEmpty)
        #expect(says(window) == nil)
        #expect(try row(Self.task).progress == .planned)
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

    /// #238 review F5: the time shown is a time to add, unlike a due time left as it was.
    @Test func aReminderAddedAsTheInputShowsItIsThatTime() throws {
        try open(report(reminders: []))
        window.startReminder(of: try drawn())
        #expect(window.state.reminder?.isChanged == false)

        window.addReminder(to: try drawn())
        work.idle()

        #expect(try sent() == [reminders([], ["2026-03-05T01:00:00.000Z"])])
    }

    /// Pressed again while it is stored, "저장" does not find the reminder it is adding.
    @Test func aReminderSavedTwiceWhileItIsBeingStoredIsAddedOnceAndRefusedNothing() throws {
        try open(report(reminders: []))
        gate.hold()
        window.startReminder(of: try drawn())
        window.addReminder(to: try drawn())
        window.addReminder(to: try drawn())
        #expect(window.state.refusal == nil)
        gate.release()
        work.idle()

        #expect(window.state.reminder == nil)
        #expect(try sent().count == 1)
    }

    @Test func aReminderBeingStoredTakesNoEditAndOneClosedMeanwhileLeavesTheNextAlone() throws {
        try open(report(reminders: []))
        gate.hold()
        window.startReminder(of: try drawn())
        window.pickReminder(try minute("2026-03-05", "09:30"))
        window.addReminder(to: try drawn())
        window.pickReminder(try minute("2026-03-05", "09:45"))
        #expect(try window.state.reminder?.picked == minute("2026-03-05", "09:30"))

        window.cancelReminder()
        window.startReminder(of: try drawn())
        window.pickReminder(try minute("2026-03-05", "09:50"))
        gate.release()
        work.idle()

        #expect(try window.state.reminder?.picked == minute("2026-03-05", "09:50"))
        #expect(window.state.reminder?.saving == .notYet)
        #expect(try sent() == [reminders([], ["2026-03-05T00:30:00.000Z"])])
    }

    /// Why an edit was refused is said until the next one, whatever that is.
    @Test func aRefusalGoesWithTheNextEdit() throws {
        try open(report(reminders: ["2026-03-05T01:00:00.000Z"]))
        func refuse() throws {
            window.startReminder(of: try drawn())
            window.addReminder(to: try drawn())
            #expect(window.state.refusal == .alreadyThere)
        }
        try refuse()
        window.setProgress(.blocked, of: try drawn())
        #expect(window.state.refusal == nil)

        try refuse()
        window.leave()
        window.enter()
        window.startReminder(of: try drawn())
        #expect(window.state.refusal == nil)

        window.startDue(of: try drawn())
        window.pickDue(try minute("0001-01-01", "08:00"))
        window.saveDue()
        #expect(window.state.refusal == .outOfYears)
        window.pickDue(try minute("2026-03-08", "10:00"))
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
        try refuseAll()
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

    // MARK: what 되돌리기 puts back, and whether the last act is a check (#238 re-review R1 to R3)

    /// What the check went over is what it puts back, not what its row drew: here a choice that waited with it.
    @Test func anUndoPutsBackTheProgressChosenBeforeTheCheckThoughTheRowDidNotShowItYet() throws {
        try open(task(Self.task, "보고서", "planned"))
        gate.hold()
        window.setProgress(.blocked, of: try drawn())
        window.close()
        window.check(try row(Self.task))
        gate.release()
        work.idle()
        #expect(says(window) == .stored("보고서"))

        window.undoCheck()
        work.idle()

        #expect(try row(Self.task).progress == .blocked)
        #expect(try sent() == [set("planned", "blocked"), set("blocked", "completed"), set("completed", "blocked")])
    }

    /// The Hub refused that choice since: what it went over in its turn is put back. The undo finds that out as it is
    /// stored, the list read again or not.
    @Test(arguments: [true, false]) func anUndoOfACheckOverAChoiceTheHubRefusedSincePutsBackWhatThatWentOver(isReadAgain: Bool) throws {
        try open(task(Self.task, "보고서", "planned"))
        window.setProgress(.blocked, of: try drawn())
        work.idle()
        window.close()
        window.check(try row(Self.task))
        work.idle()
        try refuse(at: 0)
        if isReadAgain {
            model.reload()
            work.idle()
        }

        window.undoCheck()
        work.idle()

        #expect(try row(Self.task).progress == .planned)
        #expect(try sent() == [set("blocked", "completed"), set("completed", "planned")])
    }

    /// The pass the undo waits for brings the Hub's refusal of both: there is nothing to take back any more.
    @Test func anUndoThatWaitsAsTheHubRefusesTheCheckAndTheChoiceBeforeItWritesNothing() throws {
        try open(task(Self.task, "보고서", "planned"))
        window.setProgress(.blocked, of: try drawn())
        work.idle()
        window.close()
        window.check(try row(Self.task))
        work.idle()
        gate.hold()
        window.undoCheck()
        try refuseAll()
        gate.release()
        work.idle()

        #expect(try sent().isEmpty)
        #expect(try row(Self.task).progress == .planned)
    }

    /// The same where the check stands and only the choice before it was refused: what that went over comes back.
    @Test func anUndoThatWaitsAsTheHubRefusesTheChoiceBeforeTheCheckPutsBackWhatThatWentOver() throws {
        try open(task(Self.task, "보고서", "planned"))
        let before = try row(Self.task)
        window.setProgress(.blocked, of: try drawn())
        work.idle()
        window.close()
        window.check(before)
        work.idle()
        gate.hold()
        window.undoCheck()
        try refuse(at: 0)
        gate.release()
        work.idle()

        #expect(try sent() == [set("blocked", "completed"), set("completed", "planned")])
        #expect(try row(Self.task).progress == .planned)
    }

    /// The circle still shows empty while the 끝냄 chosen on the Item's screen waits: pressed, it is a check like any other.
    @Test func aCheckOfARowWhoseCompletionChosenOnItsScreenWaitsCanBeTakenBack() throws {
        try open(task(Self.task, "보고서", "planned"))
        gate.hold()
        window.setProgress(.completed, of: try drawn())
        window.close()
        window.check(try row(Self.task))
        #expect(says(window) == .storing("보고서"))
        gate.release()
        work.idle()
        #expect(says(window) == .stored("보고서"))
        #expect(try sent() == [set("planned", "completed")])

        window.undoCheck()
        work.idle()

        #expect(try sent() == [set("planned", "completed"), set("completed", "planned")])
    }

    /// The other way round: the user's last act is a choice, the same as the check that waits or not.
    @Test(arguments: [true, false]) func aCompletionChosenAfterTheCheckEndsItsUndo(isWaiting: Bool) throws {
        try open(task(Self.task, "보고서", "planned"))
        let item = try drawn()
        window.close()
        if isWaiting { gate.hold() }
        window.check(try row(Self.task))
        if !isWaiting { work.idle() }

        window.setProgress(.completed, of: item)

        #expect(says(window) == nil)
        if isWaiting { gate.release() }
        work.idle()
        #expect(says(window) == nil)
        #expect(try sent() == [set("planned", "completed")])
    }

    /// Its row not drawn again yet, a check pressed once more ends as the first did, and is taken back as it.
    @Test func aCheckPressedAgainAfterItIsStoredOnTheSameRowIsTakenBackAsTheFirst() throws {
        try open(task(Self.task, "보고서", "planned"))
        window.close()
        let before = try row(Self.task)
        window.check(before)
        work.idle()

        window.check(before)
        work.idle()
        #expect(says(window) == .stored("보고서"))
        #expect(try sent() == [set("planned", "completed")])

        window.undoCheck()
        work.idle()
        #expect(try sent() == [set("planned", "completed"), set("completed", "planned")])
    }

    /// And goes with the first, once the Hub did not take that.
    @Test(arguments: [false, true]) func aCheckThatChangedNothingIsNotOfferedOnceTheHubDidNotTakeTheOneItRepeats(isConflict: Bool) throws {
        try open(task(Self.task, "보고서", "planned"))
        window.close()
        let before = try row(Self.task)
        window.check(before)
        work.idle()
        window.check(before)
        work.idle()

        if isConflict { try conflictAll() } else { try refuseAll() }
        model.reload()
        work.idle()

        #expect(says(window) == nil)
    }

    /// The uncheck between two checks was refused, so the first still stands and the second has nothing under it to put back.
    @Test func aCheckOverAnUncheckTheHubRefusedIsNotOfferedToTakeBack() throws {
        try open(task(Self.task, "보고서", "planned"))
        window.setProgress(.completed, of: try drawn())
        work.idle()
        window.close()
        window.uncheck(try row(Self.task))
        work.idle()
        window.check(try row(Self.task))
        work.idle()
        #expect(says(window) == .stored("보고서"))

        try refuse(at: 1)
        model.reload()
        work.idle()

        #expect(says(window) == nil)
    }

    /// The choice was made on a screen drawn before another device's value and waits to meet a conflict. The check after it
    /// is the last thing chosen, so it goes out too, and is what is taken back: to what its row showed, not the choice.
    /// The Hub has 완료 from the first check by then, so the second changes nothing there. The rule does not look for that.
    @Test func aCheckAfterAChoiceOfAnOlderDrawingGoesOutAndIsTheOneToTakeBack() throws {
        try open(task(Self.task, "보고서", "planned"))
        let old = try drawn()
        window.close()
        try pull(task(Self.task, "보고서", "inbox"))
        let second = model.window()
        let row = try row(Self.task)
        gate.hold()
        window.check(row)
        second.setProgress(.blocked, of: old)
        window.check(row)
        gate.release()
        work.idle()
        #expect(says(window) == .stored("보고서"))

        window.undoCheck()
        work.idle()

        let choices = [set("inbox", "completed"), set("planned", "blocked"), set("inbox", "completed")]
        #expect(try sent() == choices + [set("completed", "inbox")])
    }

    /// A choice the Hub refused is as if it was never made: the check before it is the last act again.
    @Test func aCheckIsOfferedAgainOnceTheHubRefusedTheProgressChosenSince() throws {
        try open(task(Self.task, "보고서", "planned"))
        window.close()
        let second = model.window()
        window.check(try row(Self.task))
        work.idle()
        second.setProgress(.blocked, of: try drawn())
        work.idle()
        #expect(says(window) == nil)

        try refuse(at: 1)
        model.reload()
        work.idle()
        #expect(says(window) == .stored("보고서"))

        window.undoCheck()
        work.idle()

        #expect(try row(Self.task).progress == .planned)
    }

    /// The Hub kept another device's value: the item is not completed, and nothing is there to take back.
    @Test func aCheckTheHubAnsweredWithAConflictIsNotOfferedToTakeBack() throws {
        try open(task(Self.task, "보고서", "planned"))
        window.close()
        window.check(try row(Self.task))
        work.idle()
        try conflictAll()
        try pull(task(Self.task, "보고서", "blocked"))
        #expect(try row(Self.task).progress == .blocked)
        #expect(says(window) == nil)

        window.undoCheck()
        work.idle()

        #expect(try sent().isEmpty)
    }

    /// A choice made after the check is the user's last act though the Hub kept another device's value for it.
    @Test func aProgressChosenSinceTheCheckEndsTheUndoThoughTheHubAnsweredItWithAConflict() throws {
        try open(task(Self.task, "보고서", "planned"))
        window.close()
        let second = model.window()
        window.check(try row(Self.task))
        work.idle()
        try answerAll()
        second.setProgress(.blocked, of: try drawn())
        work.idle()
        try conflictAll()
        try pull(task(Self.task, "보고서", "in_progress"))

        #expect(says(window) == nil)
        window.undoCheck()
        work.idle()
        #expect(try sent().isEmpty)
    }

    /// So does an uncheck in another window that met another device's value: that is what is there.
    @Test func anUncheckTheHubAnsweredWithAConflictEndsTheUndoOfTheCheckBeforeIt() throws {
        try open(task(Self.task, "보고서", "planned"))
        window.close()
        let second = model.window()
        window.check(try row(Self.task))
        work.idle()
        try answerAll()
        second.uncheck(try row(Self.task))
        work.idle()
        try conflictAll()
        try pull(task(Self.task, "보고서", "in_progress"))

        #expect(says(window) == nil)
    }

    // MARK: what a write goes over when it runs (#238 review F2 and F3, re-review R4 and R5)

    /// The Hub answers a write to an Item in its trash with a refusal and a record of it: it never had the value.
    @Test func aDueTimeSavedAfterTheHubRecordedAnotherWindowsForAnItemInTheTrashGoesOverTheValueDrawn() throws {
        try open(report(reminders: []))
        let second = model.window()
        window.startDue(of: try drawn())
        window.pickDue(try minute("2026-03-08", "10:00"))
        second.startDue(of: try drawn())
        second.pickDue(try minute("2026-03-06", "10:00"))
        second.saveDue()
        work.idle()
        try answer { MutationResult(mutationID: $0, result: .rejected, reason: .deleted, conflictRecordIDs: [Self.record]) }
        try pull(Change(entity: .item, id: Self.task, rev: rev + 1, deleted: true))
        try pull(report(reminders: []))

        window.saveDue()
        work.idle()

        #expect(try sent() == [due("2026-03-05T01:00:00.000Z", "2026-03-08T01:00:00.000Z")])
    }

    /// The Hub kept another device's reminders and took the due time: each key goes by its own answer.
    @Test func aDueTimeTheHubTookThoughNotItsRemindersIsWhatTheNextSaveGoesOver() throws {
        try open(report())
        let second = model.window()
        window.startDue(of: try drawn())
        window.moveReminders(false)
        window.pickDue(try minute("2026-03-08", "10:00"))
        second.startDue(of: try drawn())
        second.pickDue(try minute("2026-03-06", "10:00"))
        second.saveDue()
        work.idle()
        try answer {
            MutationResult(
                mutationID: $0, result: .conflict, appliedFields: [ItemEdits.due], conflictedFields: [ItemEdits.reminders],
                conflictRecordIDs: [Self.record]
            )
        }

        window.saveDue()
        work.idle()

        #expect(try sent() == [due("2026-03-06T01:00:00.000Z", "2026-03-08T01:00:00.000Z")])
    }

    /// Two windows saved the same, so the second write changed nothing: it does not stand between the value drawn and the
    /// refusal of the one that wrote it.
    @Test func aDueTimeDrawnFromARefusedWriteAnotherWindowRepeatedGoesOverTheValueBeforeIt() throws {
        try open(report(reminders: []))
        let first = try drawn()
        for each in [model.window(), model.window()] {
            each.startDue(of: first)
            each.pickDue(try minute("2026-03-06", "10:00"))
            each.saveDue()
            work.idle()
        }
        #expect(try sent().count == 1)
        window.startDue(of: try drawn())
        window.pickDue(try minute("2026-03-08", "10:00"))
        try refuseAll()

        window.saveDue()
        work.idle()

        #expect(try sent() == [due("2026-03-05T01:00:00.000Z", "2026-03-08T01:00:00.000Z")])
    }

    /// Neither does an undo that found the progress as it was before the check.
    @Test func anUndoThatChangedNothingDoesNotHideTheUncheckTheHubRefused() throws {
        try open(task(Self.task, "보고서", "planned"))
        window.close()
        let second = model.window()
        window.check(try row(Self.task))
        work.idle()
        try answerAll()
        try pull(task(Self.task, "보고서", "completed"))
        second.uncheck(try row(Self.task))
        work.idle()
        window.undoCheck()
        work.idle()
        gate.hold()
        window.setProgress(.blocked, of: try drawn())
        try refuseAll()
        gate.release()
        work.idle()

        #expect(try sent() == [set("completed", "blocked")])
    }

    /// Two choices wait on a screen that drew one the Hub refuses meanwhile: the first goes over what that went over, and the
    /// second over the first.
    @Test func twoChoicesThatWaitOnARefusedOneGoOverEachOther() throws {
        try open(task(Self.task, "보고서", "planned"))
        window.setProgress(.blocked, of: try drawn())
        work.idle()
        let refused = try drawn()
        gate.hold()
        window.setProgress(.completed, of: refused)
        window.setProgress(.inProgress, of: refused)
        try refuseAll()
        gate.release()
        work.idle()

        #expect(try sent() == [set("planned", "completed"), set("completed", "in_progress")])
    }

    /// This device wrote over planned, another device put planned back, and this device wrote over that: a screen drawn before
    /// all of it saw only the first planned, so its choice goes over the first write alone and is a conflict.
    @Test func aChoiceOfAnOldDrawingDoesNotPassTheValueAnotherDevicePutBack() throws {
        try open(task(Self.task, "보고서", "planned"))
        let old = try drawn()
        window.setProgress(.blocked, of: old)
        work.idle()
        try answerAll()
        try pull(task(Self.task, "보고서", "planned"))
        window.setProgress(.completed, of: try drawn())
        work.idle()

        window.setProgress(.inProgress, of: old)
        work.idle()

        #expect(try sent() == [set("planned", "completed"), set("blocked", "in_progress")])
    }

    /// Another device put back the value this device wrote over, and the screen drew that: it is what the user saw.
    @Test func aValueAnotherDevicePutBackIsTheSeenThoughThisDeviceWroteOverItOnce() throws {
        try open(task(Self.task, "보고서", "planned"))
        window.setProgress(.blocked, of: try drawn())
        work.idle()
        try answerAll()
        try pull(task(Self.task, "보고서", "blocked"))
        try pull(task(Self.task, "보고서", "planned"))

        window.setProgress(.inProgress, of: try drawn())
        work.idle()

        #expect(try sent() == [set("planned", "in_progress")])
    }

    /// A write made since the drawing says nothing of what the drawing showed: the one it showed was refused.
    @Test func aValueDrawnThatTheHubRefusedIsTakenBackThoughALaterWriteWentOverIt() throws {
        try open(task(Self.task, "보고서", "planned"))
        window.setProgress(.blocked, of: try drawn())
        work.idle()
        let once = try drawn()
        window.setProgress(.inProgress, of: once)
        work.idle()
        try refuseAll()

        window.setProgress(.completed, of: once)
        work.idle()

        #expect(try sent() == [set("planned", "completed")])
    }

    /// The value before it was not stored: the Hub never had it, and would answer it with a conflict of nobody's.
    @Test func aProgressChosenOverACheckThatIsNotStoredGoesOverTheValueTheHubHas() throws {
        try open(task(Self.task, "보고서", "planned"))
        let once = try drawn()
        try failWrites(to: "completed")
        gate.hold()
        window.check(try row(Self.task))
        window.setProgress(.blocked, of: once)
        window.setProgress(.inProgress, of: once)
        gate.release()
        work.idle()

        #expect(try sent() == [set("planned", "blocked"), set("blocked", "in_progress")])
    }

    @Test func aDueTimeBegunFromASaveThatIsNotStoredGoesOverTheValueTheHubHas() throws {
        try open(report(reminders: []))
        window.startDue(of: try drawn())
        window.pickDue(try minute("2026-03-06", "10:00"))
        try fillTheDisk()
        gate.hold()
        window.saveDue()
        window.cancelDue()
        window.startDue(of: try drawn())
        #expect(try window.state.due?.picked == minute("2026-03-06", "10:00"))
        gate.release()
        work.idle()
        #expect(saysOfItem(window) == .unsaved("보고서"))

        try emptyTheDisk()
        window.pickDue(try minute("2026-03-08", "10:00"))
        window.saveDue()
        work.idle()

        #expect(try sent() == [due("2026-03-05T01:00:00.000Z", "2026-03-08T01:00:00.000Z")])
    }

    /// The Hub refused what another window saved while the draft was open: it still has the value drawn. The write finds
    /// that out itself, the list read again or not.
    @Test(arguments: [true, false]) func aDueTimeSavedAfterTheHubRefusedAnotherWindowsGoesOverTheValueDrawn(isReadAgain: Bool) throws {
        try open(report(reminders: []))
        let second = model.window()
        window.startDue(of: try drawn())
        window.pickDue(try minute("2026-03-08", "10:00"))
        second.startDue(of: try drawn())
        second.pickDue(try minute("2026-03-06", "10:00"))
        second.saveDue()
        work.idle()
        try refuseAll()
        if isReadAgain {
            model.reload()
            work.idle()
        }

        window.saveDue()
        work.idle()

        #expect(try sent() == [due("2026-03-05T01:00:00.000Z", "2026-03-08T01:00:00.000Z")])
    }

    /// What the draft was drawn from was itself this device's write, which the Hub refused since.
    @Test func aDueTimeDrawnFromAWriteTheHubRefusedSinceGoesOverTheValueBeforeIt() throws {
        try open(report(reminders: []))
        for day in ["2026-03-06", "2026-03-07"] {
            window.startDue(of: try drawn())
            window.pickDue(try minute(day, "10:00"))
            window.saveDue()
            work.idle()
        }
        window.startDue(of: try drawn())
        #expect(try window.state.due?.picked == minute("2026-03-07", "10:00"))
        window.pickDue(try minute("2026-03-08", "10:00"))
        try refuseAll()

        window.saveDue()
        work.idle()

        #expect(try sent() == [due("2026-03-05T01:00:00.000Z", "2026-03-08T01:00:00.000Z")])
    }

    /// The refusal comes with the pass that the next write waits for.
    @Test func aProgressThatWaitsAsTheHubRefusesTheOneBeforeItGoesOverTheValueTheHubHas() throws {
        try open(task(Self.task, "보고서", "planned"))
        window.setProgress(.blocked, of: try drawn())
        work.idle()
        gate.hold()
        window.setProgress(.inProgress, of: try drawn())
        try refuseAll()
        gate.release()
        work.idle()

        #expect(try sent() == [set("planned", "in_progress")])
    }

    /// D18: a value another device wrote over this device's is not the user's to write over unseen, however late the seen
    /// is fixed.
    @Test func aValueOfAnotherDeviceThatCameOverAnotherWindowsSaveIsStillAConflict() throws {
        try open(report(reminders: []))
        let second = model.window()
        window.startDue(of: try drawn())
        window.pickDue(try minute("2026-03-08", "10:00"))
        second.startDue(of: try drawn())
        second.pickDue(try minute("2026-03-06", "10:00"))
        second.saveDue()
        work.idle()
        try answerAll()
        try pull(report(due: "2026-03-09T01:00:00.000Z", reminders: []))
        gate.hold()
        window.saveDue()
        gate.release()
        work.idle()

        #expect(try sent() == [due("2026-03-06T01:00:00.000Z", "2026-03-08T01:00:00.000Z")])
    }

    /// Refused, a write is over; the value another device writes after it is that device's, though it is the same one.
    @Test func aValueOfAnotherDeviceDrawnAfterARefusalIsTheSeenThoughThisDeviceWroteItOnce() throws {
        try open(task(Self.task, "보고서", "planned"))
        window.setProgress(.blocked, of: try drawn())
        work.idle()
        try refuseAll()
        try pull(task(Self.task, "보고서", "blocked"))

        window.setProgress(.inProgress, of: try drawn())
        work.idle()

        #expect(try sent() == [set("blocked", "in_progress")])
    }

    /// The value drawn is that of the last write it shows, so one before it that the Hub refused says nothing of it.
    @Test func aProgressDrawnFromTheLastOfSeveralWritesIsTheSeenThoughAnEarlierOneIsRefusedSince() throws {
        try open(task(Self.task, "보고서", "planned"))
        for progress in [ItemProgress.blocked, .planned, .blocked] {
            window.setProgress(progress, of: try drawn())
            work.idle()
        }
        try refuseTheFirstAndApplyTheRest()

        window.setProgress(.inProgress, of: try drawn())
        work.idle()

        #expect(try sent() == [set("blocked", "in_progress")])
    }

    /// Another screen of this device wrote over it since, as a conflict's: that is what was drawn.
    @Test func aProgressDrawnFromAnotherScreensWriteIsTheSeenThoughTheOneUnderItIsRefusedSince() throws {
        try open(task(Self.task, "보고서", "planned"))
        window.setProgress(.blocked, of: try drawn())
        work.idle()
        try store.items.patch(EntityRef(entity: .item, id: Self.task), [ItemEdits.progress: .string("inbox")])
        model.reload()
        work.idle()
        try refuseTheFirstAndApplyTheRest()

        window.setProgress(.inProgress, of: try drawn())
        work.idle()

        #expect(try sent() == [set("inbox", "in_progress")])
    }

    /// The Item was in the trash as the other window saved: nothing was written, so nothing is written over.
    @Test func aDueTimeSavedAfterAnotherWindowsSaveFoundTheItemGoneGoesOverTheValueDrawn() throws {
        try open(report(reminders: []))
        let second = model.window()
        window.startDue(of: try drawn())
        window.pickDue(try minute("2026-03-08", "10:00"))
        second.startDue(of: try drawn())
        second.pickDue(try minute("2026-03-06", "10:00"))
        try pull(Change(entity: .item, id: Self.task, rev: rev + 1, deleted: true))
        second.saveDue()
        work.idle()
        try pull(report(reminders: []))

        window.saveDue()
        work.idle()

        #expect(try sent() == [due("2026-03-05T01:00:00.000Z", "2026-03-08T01:00:00.000Z")])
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

    /// Each write that sets a key to value fails, and no other.
    func failWrites(to value: String) throws {
        try store.db.connection.execute(script: """
            CREATE TRIGGER value BEFORE INSERT ON mutation_outbox WHEN NEW.body LIKE '%"to":"\(value)"%'
            BEGIN SELECT RAISE(ABORT, 'database or disk is full'); END;
            """)
    }

    static let record = "7d1f3b5a-8c2e-4d6f-9a0b-1c2d3e4f5a6b"

    /// The Hub answers each Mutation that waits so, and no list is read again for it.
    func answer(_ result: (String) -> MutationResult) throws {
        try store.sync.onResults(try store.batch().map(result))
    }

    func refuseAll() throws { try answer { MutationResult(mutationID: $0, result: .rejected, reason: .schema) } }

    /// The Hub has another device's value for all of them.
    func conflictAll() throws {
        try answer { MutationResult(mutationID: $0, result: .conflict, appliedFields: [], conflictRecordIDs: [Self.record]) }
    }

    /// The Hub refuses the one at index of what waits and has not answered the rest yet.
    func refuse(at index: Int) throws {
        try store.sync.onResults([MutationResult(mutationID: try store.batch()[index], result: .rejected, reason: .schema)])
    }

    func refuseTheFirstAndApplyTheRest() throws {
        try store.sync.onResults(try store.batch().enumerated().map { index, id in
            index == 0 ? MutationResult(mutationID: id, result: .rejected, reason: .schema) : MutationResult(mutationID: id, result: .applied)
        })
    }

    func emptyTheDisk() throws {
        try store.db.connection.execute(script: "DROP TRIGGER full;")
    }
}
