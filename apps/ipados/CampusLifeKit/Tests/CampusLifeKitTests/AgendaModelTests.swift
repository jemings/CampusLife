import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// "할 일" as its windows observe it (#117 decisions 3 to 5, #176 decisions 1 and 4): the check, its seen, 되돌리기, the turn
/// of the day and what two windows share; case for case with Android's AgendaModelTest where it has the case.
final class AgendaModelTests {
    typealias F = StoreFixture

    static let task = "11111111-0000-4000-8000-000000000001"
    static let done = "11111111-0000-4000-8000-000000000002"
    static let other = "11111111-0000-4000-8000-000000000003"
    static let exam = "11111111-0000-4000-8000-000000000004"
    static let assignment = "11111111-0000-4000-8000-000000000005"
    static let course = "0b6c8f2e-3d4a-4e5b-9c6d-7e8f9a0b1c2d"
    static let progress = "fields.progress"

    /// The store as a pass holds it. Of those that wait for it, the last to come gets it first: a lock promises no order.
    final class HeldGate: StoreGate, @unchecked Sendable {
        private let condition = NSCondition()
        private var held = false
        private var waiting: [Int] = []
        private var came = 0

        func hold() {
            condition.lock()
            held = true
            condition.unlock()
        }

        func release() {
            condition.lock()
            held = false
            condition.broadcast()
            condition.unlock()
        }

        /// Whether count wait at once before the time is over.
        func waits(for count: Int, seconds: TimeInterval) -> Bool {
            condition.lock()
            defer { condition.unlock() }
            let end = Date().addingTimeInterval(seconds)
            while waiting.count < count {
                guard condition.wait(until: end) else { return waiting.count >= count }
            }
            return true
        }

        func betweenPasses<T>(_ body: () throws -> T) throws -> T {
            condition.lock()
            came += 1
            let me = came
            waiting.append(me)
            condition.broadcast()
            while held || waiting.max() != me { condition.wait() }
            held = true
            waiting.removeAll { $0 == me }
            condition.unlock()
            defer { release() }
            return try body()
        }
    }

    let store: StoreFixture
    let gate = HeldGate()
    let timer = ManualTimer()
    let work: OrderedStoreWork
    let model: AgendaModel
    let window: AgendaWindow
    var rev: Int64 = 0

    /// Wednesday 2026-03-04 10:00 in Seoul.
    init() throws {
        let store = try StoreFixture(clock: "2026-03-04T01:00:00.000Z")
        try store.sync.knowHub(hubID: F.hubID, epoch: F.epoch)
        self.store = store
        let clock = store.clock
        work = OrderedStoreWork(gate: gate)
        model = AgendaModel(data: store.items, work: work, now: { clock.now }, timer: timer)
        window = model.window()
        window.enter()
    }

    // MARK: the check and its seen

    @Test func aCheckSendsCompletedOverTheProgressTheRowShowedAndShowsCheckedAndPendingUntilAnswered() throws {
        try pull(task(Self.task, "보고서", "in_progress"))

        window.check(try row(Self.task))
        work.idle()

        #expect(try sent() == [set("in_progress", "completed")])
        let shown = try row(Self.task)
        #expect(shown.checked)
        #expect(shown.pending)
        #expect(model.state.storing.isEmpty)
    }

    /// D18: the check's seen is what the row showed the user, so a value that arrived since shows as a conflict.
    @Test func aCheckSendsAsSeenTheProgressTheRowShowedNotOneThatArrivedAfterItWasDrawn() throws {
        try pull(task(Self.task, "보고서", "planned"))
        let drawn = try row(Self.task)
        try pull(task(Self.task, "보고서", "blocked"))
        #expect(try row(Self.task).progress == .blocked)

        window.check(drawn)
        work.idle()

        #expect(try sent() == [set("planned", "completed")])
    }

    @Test func undoRightAfterACheckPutsBackTheProgressShownOverTheCompletedItWrote() throws {
        try pull(task(Self.task, "보고서", "in_progress"))
        window.check(try row(Self.task))
        work.idle()

        window.undoCheck()
        #expect(window.state.lastCheck == nil)
        work.idle()

        #expect(try sent() == [set("in_progress", "completed"), set("completed", "in_progress")])
        #expect(try row(Self.task).progress == .inProgress)
    }

    @Test func undoOfAnAssignmentThatHadNoProgressTakesTheProgressAwayAgain() throws {
        try pull(item(Self.assignment, "과제", "assignment", fields: ["course_id": .string(Self.course)]))
        window.check(try row(Self.assignment))
        work.idle()

        window.undoCheck()
        work.idle()

        #expect(try sent() == [set(nil, "completed"), set("completed", nil)])
        #expect(try row(Self.assignment).shownProgress == .null)
    }

    @Test func uncheckingLaterSendsPlannedOverCompletedAndLeavesNothingToTakeBack() throws {
        try pull(task(Self.task, "보고서", "completed"))

        window.uncheck(try row(Self.task))
        window.undoCheck()
        work.idle()

        #expect(try sent() == [set("completed", "planned")])
        #expect(try row(Self.task).progress == .planned)
        #expect(window.state.lastCheck == nil)
    }

    @Test func aCancelledRowAKindWithoutProgressAndARowAlreadyCheckedTakeNoCheck() throws {
        try pull(
            task(Self.task, "취소한 일", "cancelled"), item(Self.exam, "중간고사", "exam", fields: ["course_id": .string(Self.course)]),
            task(Self.done, "끝낸 일", "completed")
        )

        window.check(try row(Self.task))
        window.check(try row(Self.exam))
        window.check(try row(Self.done))
        window.uncheck(try row(Self.task))
        work.idle()

        #expect(try sent().isEmpty)
        #expect(window.state.lastCheck == nil)
    }

    // MARK: writes that wait for a pass (#176 decision 4)

    /// Until the pass lets the store go the row is drawn as before; the writes are stored in the order they were tapped,
    /// each over the one before it.
    @Test func aCheckAndItsUndoTappedWhileAPassHoldsTheStoreAreStoredInThatOrder() throws {
        try pull(task(Self.task, "보고서", "in_progress"))
        let drawn = try row(Self.task)
        gate.hold()

        window.check(drawn)
        window.undoCheck()
        #expect(model.state.storing == [Self.task])
        #expect(try row(Self.task) == drawn)
        #expect(!gate.waits(for: 2, seconds: 0.5))
        gate.release()
        work.idle()

        #expect(try sent() == [set("in_progress", "completed"), set("completed", "in_progress")])
        #expect(model.state.storing.isEmpty)
    }

    /// The box of a row not drawn again yet, tapped twice, asks for one thing.
    @Test func aRowTappedAgainBeforeItIsDrawnAgainWritesOverThisDevicesOwnWrite() throws {
        try pull(task(Self.task, "보고서", "completed"))
        let drawn = try row(Self.task)
        gate.hold()

        window.uncheck(drawn)
        window.uncheck(drawn)
        gate.release()
        work.idle()

        #expect(try sent() == [set("completed", "planned")])
    }

    /// The same row in two windows: the second window's check goes over the first's, not over what both still show.
    @Test func aCheckInASecondWindowOfARowNotDrawnAgainYetAddsNothing() throws {
        try pull(task(Self.task, "보고서", "planned"))
        let second = model.window()
        let drawn = try row(Self.task)
        gate.hold()

        window.check(drawn)
        second.check(drawn)
        gate.release()
        work.idle()

        #expect(try sent() == [set("planned", "completed")])
    }

    /// Once drawn again the row's own value is the seen, another device's included.
    @Test func aRowDrawnAfterThisDevicesWriteIsWrittenOverAsItShows() throws {
        try pull(task(Self.task, "보고서", "in_progress"))
        window.check(try row(Self.task))
        work.idle()
        try answerAll()
        try pull(task(Self.task, "보고서", "blocked"))

        window.check(try row(Self.task))
        work.idle()

        #expect(try sent() == [set("blocked", "completed")])
    }

    /// A value another device wrote is drawn while this device's check still waits: the next check goes over what shows.
    @Test func anotherDevicesValueDrawnWhileACheckWaitsIsTheSeenOfTheNextCheck() throws {
        try pull(task(Self.task, "보고서", "planned"))
        let drawn = try row(Self.task)
        gate.hold()
        model.reload()
        window.check(drawn)
        let theirs = AgendaList.Row(
            itemID: drawn.itemID, title: drawn.title, kind: drawn.kind, role: drawn.role, start: drawn.start, end: drawn.end,
            shownProgress: .string("blocked"), pending: false, drawing: drawn.drawing + 1
        )
        window.check(theirs)
        gate.release()
        work.idle()

        #expect(try sent() == [set("planned", "completed"), set("blocked", "completed")])
    }

    /// 되돌리기 after another window took the check back goes over that write.
    @Test func undoAfterAnotherWindowsUncheckGoesOverThatWrite() throws {
        try pull(task(Self.task, "보고서", "in_progress"))
        let second = model.window()
        window.check(try row(Self.task))
        work.idle()
        second.uncheck(try row(Self.task))
        work.idle()

        window.undoCheck()
        work.idle()

        #expect(try sent() == [set("in_progress", "completed"), set("completed", "planned"), set("planned", "in_progress")])
    }

    @Test func threeTapsOfARowNotDrawnAgainAskForOneThing() throws {
        try pull(task(Self.task, "보고서", "completed"))
        let drawn = try row(Self.task)
        gate.hold()

        window.uncheck(drawn)
        window.uncheck(drawn)
        window.uncheck(drawn)
        gate.release()
        work.idle()

        #expect(try sent() == [set("completed", "planned")])
    }

    /// The row still shows what the write before the last went over, which is this device's to write over too.
    @Test func aRowThatShowsWhatAnEarlierWaitingWriteWentOverIsWrittenOverTheLastOne() throws {
        try pull(task(Self.task, "보고서", "in_progress"))
        let second = model.window()
        second.check(try row(Self.task))
        work.idle()
        let drawn = try row(Self.task)
        gate.hold()

        window.uncheck(drawn)
        second.undoCheck()
        window.uncheck(drawn)
        gate.release()
        work.idle()

        #expect(try sent() == [
            set("in_progress", "completed"), set("completed", "planned"), set("planned", "in_progress"), set("in_progress", "planned"),
        ])
    }

    /// #219 review 3: the ten seconds are the user's to see, so they begin once the check is stored; before that it can be
    /// taken back for as long as it waits.
    @Test func aCheckThatWaitsCanBeTakenBackHoweverLongAndItsWhileBeginsOnceItIsStored() throws {
        try pull(task(Self.task, "보고서", "in_progress"))
        gate.hold()
        window.check(try row(Self.task))
        try pass(milliseconds: 60_000)
        #expect(window.state.lastCheck?.row.itemID == Self.task)

        gate.release()
        work.idle()
        try pass(milliseconds: 9_999)
        #expect(window.state.lastCheck?.row.itemID == Self.task)
        try pass(milliseconds: 1)
        #expect(window.state.lastCheck == nil)
    }

    @Test func aCheckThatWaitedLongerThanItsWhileIsTakenBackInOrder() throws {
        try pull(task(Self.task, "보고서", "in_progress"))
        gate.hold()
        window.check(try row(Self.task))
        try pass(milliseconds: 60_000)

        window.undoCheck()
        gate.release()
        work.idle()

        #expect(try sent() == [set("in_progress", "completed"), set("completed", "in_progress")])
        #expect(window.state.lastCheck == nil)
    }

    // MARK: a write that is not stored (#205)

    /// #219 review 6: the second press asks for what already waits, so it ends as that does.
    @Test func aCheckPressedTwiceWhileItWaitsFailsOnceAndLeavesNothingToTakeBack() throws {
        try pull(task(Self.task, "보고서", "planned"))
        let drawn = try row(Self.task)
        let second = model.window()
        try fillTheDisk()
        gate.hold()

        window.check(drawn)
        window.check(drawn)
        second.check(drawn)
        gate.release()
        work.idle()

        #expect(fails(in: window))
        #expect(window.state.lastCheck == nil)
        #expect(second.state.lastCheck == nil)
        #expect(try sent().isEmpty)
        #expect(try !row(Self.task).checked)
    }

    /// #219 review 7: as on Android, the line goes as the user leaves; another window that shows it keeps it.
    @Test func theLineOfACheckNotStoredGoesWithTheWindowThatIsLeft() throws {
        try pull(task(Self.task, "보고서", "planned"))
        let second = model.window()
        second.enter()
        try fillTheDisk()
        window.check(try row(Self.task))
        work.idle()
        #expect(fails(in: window))
        look(at: window, second)

        window.leave()

        #expect(!fails(in: window))
        window.enter()
        #expect(!fails(in: window))
        #expect(fails(in: second))
        second.leave()
        second.enter()
        #expect(!fails(in: second))
    }

    /// #219 re-review 5: seen in one window, it is not told again in one that opens "할 일" later, made by then or not.
    @Test func aFailureSeenAndLeftDoesNotComeBackInAWindowThatOpensTheListLater() throws {
        try pull(task(Self.task, "보고서", "planned"))
        let elsewhere = model.window()
        try fillTheDisk()
        window.check(try row(Self.task))
        work.idle()
        look(at: window)
        window.leave()

        let later = model.window()
        later.enter()
        elsewhere.enter()

        #expect(!fails(in: later))
        #expect(!fails(in: elsewhere))
    }

    /// #219 review 3 and 6: one line at a time, and it says stored only of what is.
    @Test func theLineSaysTheCheckWaitsThenThatItIsStoredAndAFailureAlone() throws {
        try pull(task(Self.task, "보고서", "planned"), task(Self.other, "읽기", "planned"))
        let second = model.window()
        second.enter()
        #expect(says(window) == nil)
        gate.hold()
        window.check(try row(Self.task))
        #expect(says(window) == .storing("보고서"))
        #expect(says(second) == nil)
        gate.release()
        work.idle()
        #expect(says(window) == .stored("보고서"))

        try fillTheDisk()
        second.check(try row(Self.other))
        work.idle()

        #expect(says(window) == .failed("읽기"))
        #expect(says(second) == .failed("읽기"))
    }

    /// A write that fails after its window was left is told when the user comes back.
    @Test func aCheckThatFailsOnceItsWindowIsLeftIsSaidThere() throws {
        try pull(task(Self.task, "보고서", "planned"))
        try fillTheDisk()
        gate.hold()
        window.check(try row(Self.task))
        window.leave()
        #expect(says(window) == nil)

        gate.release()
        work.idle()
        window.enter()

        #expect(says(window) == .failed("보고서"))
    }

    /// #219 re-review 1: from another section to a third, "할 일" is not what is left, so nothing on it was seen.
    @Test func aFailureThatCameWhileAwayIsStillSaidAfterMovingBetweenOtherSections() throws {
        try pull(task(Self.task, "보고서", "planned"))
        try fillTheDisk()
        gate.hold()
        window.check(try row(Self.task))
        window.leave()
        gate.release()
        work.idle()

        window.leave()
        window.enter()

        #expect(says(window) == .failed("보고서"))
    }

    /// What a list still draws as its window goes elsewhere is on no screen.
    @Test func aLineDrawnAfterItsWindowWasLeftWasNotSeen() throws {
        try pull(task(Self.task, "보고서", "planned"))
        try fillTheDisk()
        window.check(try row(Self.task))
        work.idle()
        let late = window.state.line(over: model.state)

        window.leave()
        window.showed(late)
        window.leave()
        window.enter()

        #expect(says(window) == .failed("보고서"))
    }

    /// The Item open over the list hides the line, so leaving from there leaves nothing seen; one that was on the list
    /// before the Item opened was.
    @Test func aFailureThatCameBehindTheItemOpenOverTheListIsSaidOnceTheListShows() throws {
        try pull(task(Self.task, "보고서", "planned"))
        try fillTheDisk()
        gate.hold()
        window.check(try row(Self.task))
        window.open(Self.task)
        gate.release()
        work.idle()
        #expect(says(window) == nil)
        look(at: window)
        window.leave()
        window.enter()
        window.close()
        #expect(says(window) == .failed("보고서"))

        look(at: window)
        window.open(Self.task)
        window.leave()
        window.enter()
        window.close()
        #expect(says(window) == nil)
    }

    /// #219 re-review 12.
    @Test func aFailureAfterOneThatWasLeftIsSaid() throws {
        try pull(task(Self.task, "보고서", "planned"), task(Self.other, "읽기", "planned"))
        try fillTheDisk()
        window.check(try row(Self.task))
        work.idle()
        look(at: window)
        window.leave()
        window.enter()

        window.check(try row(Self.other))
        work.idle()

        #expect(says(window) == .failed("읽기"))
    }

    /// #219 re-review 3: the later of a check and a failure has the line; a failure not seen comes back after.
    @Test func aStoredCheckCanBeTakenBackThoughTheOneBeforeItFailedWhichIsSaidAfterwards() throws {
        try pull(task(Self.task, "보고서", "planned"), task(Self.other, "읽기", "planned"))
        try failWrites(of: Self.task)
        gate.hold()
        window.check(try row(Self.task))
        window.check(try row(Self.other))
        gate.release()
        work.idle()

        #expect(try sent() == [set("planned", "completed")])
        #expect(says(window) == .stored("읽기"))
        try pass(milliseconds: 10_000)
        #expect(says(window) == .failed("보고서"))
    }

    /// A check of another row does not end the line of one that failed before it, and neither does taking it back.
    @Test func aFailureShownBeforeTheNextCheckComesBackAsThatOneIsTakenBack() throws {
        try pull(task(Self.task, "보고서", "planned"), task(Self.other, "읽기", "planned"))
        try failWrites(of: Self.task)
        window.check(try row(Self.task))
        work.idle()
        look(at: window)

        window.check(try row(Self.other))
        work.idle()
        #expect(says(window) == .stored("읽기"))
        window.undoCheck()

        #expect(says(window) == .failed("보고서"))
    }

    /// Two checks that waited both fail: the last is on the line, and the one before it once the last is seen or stored.
    @Test func theFailureBehindAnotherIsSaidOnceThatOneIsSeenAndLeft() throws {
        try pull(task(Self.task, "보고서", "planned"), task(Self.other, "읽기", "planned"))
        try fillTheDisk()
        gate.hold()
        window.check(try row(Self.task))
        window.check(try row(Self.other))
        gate.release()
        work.idle()
        #expect(says(window) == .failed("읽기"))
        look(at: window)

        window.leave()
        window.enter()

        #expect(says(window) == .failed("보고서"))
    }

    /// With a screen reader on, a check that can be taken back keeps the line for as long as the user stays, and would keep
    /// from them that the one before it was not stored.
    @Test func theLineSaysHowManyFailuresItLeavesOut() throws {
        try pull(
            task(Self.task, "보고서", "planned"), task(Self.other, "읽기", "planned"),
            item(Self.assignment, "발표", "assignment", fields: [:])
        )
        window.screenReader(isOn: true)
        try failWrites(of: Self.task)
        gate.hold()
        window.check(try row(Self.task))
        window.check(try row(Self.other))
        gate.release()
        work.idle()
        try pass(milliseconds: 3_600_000)
        #expect(says(window) == .stored("읽기"))
        #expect(others(window) == 1)

        try fillTheDisk()
        window.check(try row(Self.assignment))
        work.idle()
        #expect(says(window) == .failed("발표"))
        #expect(others(window) == 1)
        look(at: window)
        window.leave()
        window.enter()

        #expect(says(window) == .failed("보고서"))
        #expect(others(window) == 0)
    }

    /// #219 re-review 7: the second is another line though it names the same Item, so it is told too.
    @Test func twoFailuresOfOneItemInARowAreTwoLines() throws {
        try pull(task(Self.task, "보고서", "planned"))
        try fillTheDisk()
        window.check(try row(Self.task))
        work.idle()
        let first = window.state.line(over: model.state)

        window.check(try row(Self.task))
        work.idle()

        #expect(says(window) == .failed("보고서"))
        #expect(window.state.line(over: model.state) != first)
    }

    /// #219 re-review 4: neither write is stored, and the row is as the user wants it.
    @Test func aCheckTakenBackWhileItWaitedIsNotAskedForAgainAsItFails() throws {
        try pull(task(Self.task, "보고서", "planned"))
        try fillTheDisk()
        gate.hold()
        window.check(try row(Self.task))
        window.undoCheck()
        gate.release()
        work.idle()

        #expect(says(window) == nil)
        #expect(try !row(Self.task).checked)
    }

    /// The check is stored and what takes it back is not: the row stays checked against the user's wish.
    @Test func anUndoThatIsNotStoredIsSaid() throws {
        try pull(task(Self.task, "보고서", "planned"))
        window.check(try row(Self.task))
        work.idle()
        try fillTheDisk()

        window.undoCheck()
        work.idle()

        #expect(try row(Self.task).checked)
        #expect(says(window) == .failed("보고서"))
    }

    /// The row of a cancelled Item takes no check, so the line does not ask for one.
    @Test func aFailureEndsAsItsItemIsCancelledByAnotherDevice() throws {
        try pull(task(Self.task, "보고서", "planned"))
        try fillTheDisk()
        window.check(try row(Self.task))
        work.idle()
        #expect(says(window) == .failed("보고서"))

        try pull(task(Self.task, "보고서", "cancelled"))

        #expect(try !row(Self.task).checkable)
        #expect(says(window) == nil)
    }

    /// Another device did what this one could not store, or threw the Item away: there is nothing left to press again.
    @Test(arguments: [true, false])
    func aFailureEndsAsItsItemIsDoneOrGoneByAnotherDevice(_ done: Bool) throws {
        try pull(task(Self.task, "보고서", "planned"))
        try fillTheDisk()
        window.check(try row(Self.task))
        work.idle()
        #expect(says(window) == .failed("보고서"))

        try pull(done ? task(Self.task, "보고서", "completed") : Change(entity: .item, id: Self.task, rev: rev + 1, deleted: true))

        #expect(says(window) == nil)
    }

    /// Stored is what the write said, though the Items cannot be read back.
    @Test func aCheckStoredWhileTheItemsCannotBeReadWaitsNoMore() throws {
        try pull(task(Self.task, "보고서", "planned"), task(Self.other, "읽기", "planned"))
        try store.db.connection.execute(script: "UPDATE entity_cache SET data = '{' WHERE id = '\(Self.other)'")

        window.check(try row(Self.task))
        work.idle()

        #expect(model.state.unread != nil)
        #expect(model.state.storing.isEmpty)
        #expect(says(window) == .stored("보고서"))
        #expect(try sent() == [set("planned", "completed")])
    }

    /// A read that fails keeps the list and says why; the next one that ends takes the line away.
    @Test func aReadThatFailsKeepsTheListAndSaysSoUntilOneSucceeds() throws {
        try pull(task(Self.task, "보고서", "planned"))
        try store.db.connection.execute(script: "ALTER TABLE entity_cache RENAME TO hidden_cache;")
        model.reload()
        work.idle()
        #expect(model.state.unread != nil)
        #expect(try row(Self.task).title == "보고서")

        try store.db.connection.execute(script: "ALTER TABLE hidden_cache RENAME TO entity_cache;")
        model.reload()
        work.idle()
        #expect(model.state.unread == nil)
    }

    @Test func aCheckTheStoreFailsLeavesTheRowAsItWasTakesUndoAwayAndSaysSoAndTheNextCheckEndsTheLine() throws {
        try pull(task(Self.task, "보고서", "planned"))
        let drawn = try row(Self.task)
        try fillTheDisk()

        window.check(drawn)
        work.idle()

        #expect(says(window) == .failed("보고서"))
        #expect(window.state.lastCheck == nil)
        #expect(try sent().isEmpty)
        #expect(try !row(Self.task).checked)
        #expect(model.state.storing.isEmpty)

        try store.db.connection.execute(script: "DROP TRIGGER full;")
        gate.hold()
        window.check(drawn)
        #expect(model.state.failures.isEmpty)
        gate.release()
        work.idle()
        #expect(model.state.failures.isEmpty)
        #expect(try sent() == [set("planned", "completed")])
    }

    @Test func theNextPressOfAnItemEndsItsFailureInEveryWindowAtOnce() throws {
        try pull(task(Self.task, "보고서", "planned"))
        let second = model.window()
        second.enter()
        try fillTheDisk()
        window.check(try row(Self.task))
        work.idle()
        #expect(fails(in: second))

        gate.hold()
        window.check(try row(Self.task))
        #expect(!fails(in: second))
        gate.release()
        work.idle()
        #expect(model.state.failures.count == 1)
    }

    /// Gone from this device since it was drawn: the row goes, which says enough.
    @Test func aCheckOfAnItemThatWentToTheTrashMeanwhileWritesNothingAndIsNoFailure() throws {
        try pull(task(Self.task, "보고서", "planned"))
        let drawn = try row(Self.task)
        try pull(Change(entity: .item, id: Self.task, rev: rev + 1, deleted: true))

        window.check(drawn)
        work.idle()

        #expect(!fails(in: window))
        #expect(window.state.lastCheck == nil)
        #expect(try sent().isEmpty)
        #expect(model.state.list?.rows.isEmpty == true)
    }

    // MARK: what each window has of its own (#176 decision 1)

    @Test func theItemOpenAndTheCheckToTakeBackAreEachWindowsOwnAndTheListIsShared() throws {
        try pull(task(Self.task, "보고서", "planned"), task(Self.other, "읽기", "in_progress"))
        let second = model.window()

        window.open(Self.task)
        #expect(second.state.openItem == nil)
        second.open(Self.other)
        #expect(window.state.openItem == Self.task)
        window.close()
        #expect(window.state.openItem == nil)
        #expect(second.state.openItem == Self.other)

        window.check(try row(Self.task))
        #expect(second.state.lastCheck == nil)
        second.check(try row(Self.other))
        second.undoCheck()
        #expect(window.state.lastCheck?.row.itemID == Self.task)
        window.leave()
        work.idle()

        #expect(try row(Self.task).checked)
        #expect(try row(Self.other).progress == .inProgress)
        #expect(try sent() == [set("planned", "completed"), set("in_progress", "completed"), set("completed", "in_progress")])
    }

    @Test func anItemShowsAsTheDeviceHasItAndAsMissingWhenItDoesNot() throws {
        #expect(model.state.shown(Self.task) == .reading)
        try pull(task(Self.task, "보고서", "planned"))

        guard case .here(let shown) = model.state.shown(Self.task) else {
            Issue.record("the Item does not show")
            return
        }
        #expect(shown.view.title == "보고서")
        #expect(model.state.shown(Self.other) == .missing)
    }

    // MARK: the clock

    @Test func todayIsTheInjectedClocksDayInSeoul() throws {
        let late = try AgendaModel(
            data: store.items, work: work, now: { [at = try Instant(parsing: "2026-03-04T15:00:00.000Z")] in at }, timer: timer
        )
        try pull(
            task(Self.task, "자정 전", "planned", due: "2026-03-04T14:59:59.999Z"), task(Self.other, "자정", "planned", due: "2026-03-04T15:00:00.000Z")
        )
        late.reload()
        work.idle()

        #expect(buckets(model) == [.today: [Self.task], .thisWeek: [Self.other]])
        #expect(buckets(late) == [.past: [Self.task], .today: [Self.other]])
    }

    /// One model across Seoul midnight buckets the list anew with no data change.
    @Test func theSameModelBucketsTheListAnewAtSeoulMidnightWithNothingElseChanged() throws {
        try pull(
            task(Self.task, "오늘 23:59", "planned", due: "2026-03-04T14:59:00.000Z"),
            task(Self.other, "내일", "planned", due: "2026-03-05T01:00:00.000Z")
        )
        try pass(milliseconds: 14 * 3_600_000 - 1)
        #expect(buckets(model) == [.today: [Self.task], .thisWeek: [Self.other]])

        try pass(milliseconds: 1)
        #expect(buckets(model) == [.past: [Self.task], .today: [Self.other]])

        try pass(milliseconds: 86_400_000)
        #expect(buckets(model) == [.past: [Self.task, Self.other]])
    }

    /// An iPad asleep runs the midnight timer late, and a clock set by hand runs none: the list looked at again reads the
    /// day from the clock.
    @Test func lookingAgainReadsTheDayFromTheClockThoughNoTimerRan() throws {
        try pull(task(Self.task, "오늘 23:59", "planned", due: "2026-03-04T14:59:00.000Z"))
        #expect(buckets(model) == [.today: [Self.task]])

        try store.clock.advance(milliseconds: 14 * 3_600_000)
        model.lookAgain()

        #expect(buckets(model) == [.past: [Self.task]])
        #expect(model.state.today == (try CalendarDate(parsing: "2026-03-05")))
    }

    @Test func undoLastsAWhileAfterTheCheckAndGoesWithTheScreenOrTheNextCheck() throws {
        try pull(task(Self.task, "보고서", "planned"), task(Self.other, "읽기", "planned"))

        window.check(try row(Self.task))
        work.idle()
        try pass(milliseconds: 9_999)
        #expect(window.state.lastCheck?.row.itemID == Self.task)
        try pass(milliseconds: 1)
        #expect(window.state.lastCheck == nil)

        window.check(try row(Self.other))
        #expect(window.state.lastCheck?.row.itemID == Self.other)
        window.leave()
        #expect(window.state.lastCheck == nil)
    }

    /// The timer of the first check does not end the second's while.
    @Test func theNextChecksUndoLastsItsOwnWhile() throws {
        try pull(task(Self.task, "보고서", "planned"), task(Self.other, "읽기", "planned"))

        window.check(try row(Self.task))
        work.idle()
        try pass(milliseconds: 6_000)
        window.check(try row(Self.other))
        work.idle()
        try pass(milliseconds: 6_000)

        #expect(window.state.lastCheck?.row.itemID == Self.other)
    }

    @Test func uncheckingWithinTheWhileOfTheUndoTakesTheUndoAway() throws {
        try pull(task(Self.task, "보고서", "planned"))
        window.check(try row(Self.task))
        work.idle()

        window.uncheck(try row(Self.task))
        work.idle()

        #expect(says(window) == nil)
    }

    @Test func aScreenReaderTurnedOnWithinTheWhileKeepsTheUndo() throws {
        try pull(task(Self.task, "보고서", "planned"))
        window.check(try row(Self.task))
        work.idle()

        window.screenReader(isOn: true)
        try pass(milliseconds: 60_000)

        #expect(says(window) == .stored("보고서"))
    }

    /// #219 review 9: with a screen reader on, the way to the button takes as long as it takes.
    @Test func withAScreenReaderOnNoTimeEndsTheUndoAndItsWhileBeginsAsTheReaderGoesOff() throws {
        try pull(task(Self.task, "보고서", "in_progress"))
        window.screenReader(isOn: true)
        window.check(try row(Self.task))
        work.idle()
        try pass(milliseconds: 60_000)
        #expect(window.state.lastCheck?.row.itemID == Self.task)

        window.screenReader(isOn: false)
        try pass(milliseconds: 9_999)
        #expect(window.state.lastCheck?.row.itemID == Self.task)
        window.screenReader(isOn: true)
        try pass(milliseconds: 60_000)

        window.undoCheck()
        work.idle()
        #expect(try sent() == [set("in_progress", "completed"), set("completed", "in_progress")])
    }

    /// #219 re-review 12.
    @Test func aScreenReaderTurnedOnWhileACheckWaitsDoesNotSayItIsStored() throws {
        try pull(task(Self.task, "보고서", "planned"))
        gate.hold()
        window.check(try row(Self.task))

        window.screenReader(isOn: true)

        #expect(says(window) == .storing("보고서"))
        gate.release()
        work.idle()
        #expect(says(window) == .stored("보고서"))
    }

    @Test func anUndoPressedAfterItsWhileOnTheClockSendsNothingThoughTheTimerHasNotRun() throws {
        try pull(task(Self.task, "보고서", "planned"))
        window.check(try row(Self.task))
        work.idle()

        try store.clock.advance(milliseconds: 10_000)
        window.undoCheck()
        work.idle()

        #expect(try sent() == [set("planned", "completed")])
        #expect(window.state.lastCheck == nil)
    }

    // MARK: -

    /// A line by the title it names, without the number of its press.
    enum Says: Equatable {
        case storing(String)
        case stored(String)
        case failed(String)
        case unsaved(String)
    }

    /// What window says under its list.
    func says(_ window: AgendaWindow) -> Says? {
        says(window.state.line(over: model.state))
    }

    func says(_ line: AgendaWindow.Line?) -> Says? {
        switch line?.answer {
        case nil: nil
        case .storing(let press)?: .storing(press.title)
        case .stored(let press)?: .stored(press.title)
        case .failed(let press)?: .failed(press.title)
        case .unsaved(let press)?: .unsaved(press.title)
        }
    }

    /// How many failures the line of window leaves out.
    func others(_ window: AgendaWindow) -> Int? {
        window.state.line(over: model.state)?.others
    }

    /// Whether window says a check was not stored.
    func fails(in window: AgendaWindow) -> Bool {
        if case .failed = says(window) { true } else { false }
    }

    /// Each window's list is drawn as it stands, and says so as the app's does.
    func look(at windows: AgendaWindow...) {
        for window in windows { window.showed(window.state.line(over: model.state)) }
    }

    /// Each write to the Outbox fails, as on a full disk.
    func fillTheDisk() throws {
        try store.db.connection.execute(script: """
            CREATE TRIGGER full BEFORE INSERT ON mutation_outbox BEGIN SELECT RAISE(ABORT, 'database or disk is full'); END;
            """)
    }

    /// Each write of the Item id fails, and no other.
    func failWrites(of id: String) throws {
        try store.db.connection.execute(script: """
            CREATE TRIGGER one BEFORE INSERT ON mutation_outbox WHEN NEW.body LIKE '%\(id)%'
            BEGIN SELECT RAISE(ABORT, 'database or disk is full'); END;
            """)
    }

    /// The clock and the timer both go on.
    func pass(milliseconds: Int64) throws {
        try store.clock.advance(milliseconds: milliseconds)
        timer.advance(by: milliseconds)
    }

    /// What the Hub sent, stored and read by the model.
    func pull(_ changes: Change...) throws {
        rev = changes.map(\.rev).max() ?? rev
        try store.sync.beginPull()
        try store.sync.applyPage(store.lastPage(cursor: rev, changes))
        model.reload()
        work.idle()
    }

    func answerAll() throws {
        try store.sync.onResults(try store.batch().map { MutationResult(mutationID: $0, result: .applied) })
    }

    func row(_ id: String) throws -> AgendaList.Row {
        try #require(model.state.list?.rows.first { $0.itemID == id })
    }

    func buckets(_ model: AgendaModel) -> [AgendaList.Bucket: [String]] {
        (model.state.list?.buckets ?? [:]).mapValues { $0.map(\.itemID) }
    }

    /// The set of each patch that waits for the Hub, in the order it goes out.
    func sent() throws -> [[String: SetEntry]] {
        try store.db.outboxRows(in: [.pending]).sorted { $0.seq < $1.seq }.compactMap { row in
            guard case .patch(let patch) = try WireJSON.decode(Mutation.self, from: Data(row.body.utf8)) else { return nil }
            return patch.set
        }
    }

    func set(_ seen: String?, _ to: String?) -> [String: SetEntry] {
        [Self.progress: SetEntry(seen: .value(seen.map(JSONValue.string) ?? .null), to: to.map(JSONValue.string) ?? .null)]
    }

    func task(_ id: String, _ title: String, _ progress: String, due: String = "2026-03-05T01:00:00.000Z") -> Change {
        item(id, title, "task", due: due, fields: ["progress": .string(progress)])
    }

    func item(
        _ id: String, _ title: String, _ kind: String, due: String = "2026-03-05T01:00:00.000Z", fields: [String: JSONValue]
    ) -> Change {
        rev += 1
        return Change(entity: .item, id: id, rev: rev, deleted: false, data: [
            "id": .string(id), "kind": .string(kind), "schema_version": .integer(1), "title": .string(title), "due_at": .string(due),
            "fields": .object(fields), "rev": .integer(rev),
        ])
    }
}
