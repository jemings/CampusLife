import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// What each way a write can end makes of it, asked three ways: whether its value stands for the next write to go over,
/// whether it was the user's last act on the Item, and whether 되돌리기 may use it (#176 PR3, the landing record of #238).
extension AgendaModelTests {
    enum End: CaseIterable {
        /// In the Outbox, not answered.
        case stored
        case taken
        /// As on a full disk.
        case notStored
        case refused
        /// The Hub took no batch with it, so the device keeps it as refused with no answer.
        case setAside
        case conflicted
        /// One patch of two keys: the Hub took this one and kept another device's value of the other.
        case takenInPart
        /// The other way round.
        case conflictedInPart
        /// It met a conflict, and goes to the Hub again as if never answered, since that was restored (D24).
        case sentAgain

        /// Its value is what the Hub has, or will as far as this device knows.
        var stands: Bool {
            switch self {
            case .stored, .taken, .takenInPart, .sentAgain: true
            case .notStored, .refused, .setAside, .conflicted, .conflictedInPart: false
            }
        }

        /// The user did it. What was not stored or was refused is as if it was never done; what met a conflict was done.
        var isAnAct: Bool {
            switch self {
            case .notStored, .refused, .setAside: false
            case .stored, .taken, .conflicted, .takenInPart, .conflictedInPart, .sentAgain: true
            }
        }
    }

    // MARK: the table

    /// A screen drawn before another window's write saves over that write if it stands, and over what it drew if not.
    @Test(arguments: End.allCases) func theNextWriteGoesOverOneThatStands(end: End) throws {
        try open(task(Self.task, "보고서", "planned"))
        let before = try drawn()
        try write("blocked", over: before, ending: end)

        window.setProgress(.inProgress, of: before)
        work.idle()

        #expect(try sent().last == set(end.stands ? "blocked" : "planned", "in_progress"))
    }

    /// 되돌리기 is the last act's alone: a choice made since the check ends it, unless it was never made.
    @Test(arguments: End.allCases) func aCheckIsTheLastActUntilAnotherIsMade(end: End) throws {
        try open(task(Self.task, "보고서", "planned"))
        window.close()
        window.check(try row(Self.task))
        work.idle()
        try answerAll()

        try write("blocked", over: try drawn(), ending: end)

        #expect((window.state.check(over: model.state) == nil) == end.isAnAct)
    }

    /// A check writes one key, so it cannot end in part.
    @Test(arguments: End.allCases.filter { $0 != .takenInPart && $0 != .conflictedInPart })
    func aCheckIsTakenBackWhileItStands(end: End) throws {
        try open(task(Self.task, "보고서", "planned"))
        window.close()
        if end == .notStored { try fillTheDisk() }
        window.check(try row(Self.task))
        work.idle()
        if end == .notStored { try emptyTheDisk() }
        try answer(end)

        #expect((says(window) == .stored("보고서")) == end.stands)
        window.undoCheck()
        work.idle()

        #expect(try sent().contains(set("completed", "planned")) == end.stands)
    }

    /// What was chosen before the check comes back if it stands, and else what that went over.
    @Test(arguments: End.allCases) func anUndoPutsBackWhatStandsUnderTheCheck(end: End) throws {
        try open(task(Self.task, "보고서", "planned"))
        let before = try drawn()
        try write("blocked", over: before, ending: end) {
            self.window.close()
            self.window.check(try self.row(Self.task))
            self.work.idle()
        }

        window.undoCheck()
        work.idle()

        #expect(try sent().last == set("completed", end.stands ? "blocked" : "planned"))
    }

    // MARK: one undo, in one window (decision 3 of 2026-12-23)

    /// Another window took the check back: that was the last act, and the first window has nothing left to take back.
    @Test func anUncheckInAnotherWindowEndsTheUndo() throws {
        try open(task(Self.task, "보고서", "blocked"))
        window.close()
        let second = model.window()
        window.check(try row(Self.task))
        work.idle()
        second.uncheck(try row(Self.task))
        work.idle()
        #expect(says(window) == nil)

        window.undoCheck()
        work.idle()

        #expect(try sent() == [set("blocked", "completed"), set("completed", "planned")])
    }

    /// Two windows check the same row: the later one alone offers to take it back, and puts back what the first went over.
    @Test func aCheckInAnotherWindowTakesTheUndoThere() throws {
        try open(task(Self.task, "보고서", "blocked"))
        window.close()
        let second = model.window()
        second.enter()
        let before = try row(Self.task)
        window.check(before)
        work.idle()
        second.check(before)
        work.idle()
        #expect(says(window) == nil)
        #expect(says(second) == .stored("보고서"))

        second.undoCheck()
        work.idle()

        #expect(says(window) == nil)
        #expect(says(second) == nil)
        #expect(try sent() == [set("blocked", "completed"), set("completed", "blocked")])
    }

    /// And once that one is taken back, the first does not come again: it would go over a value of another device that came
    /// between the two, with no conflict as the Hub has that very value.
    @Test func aCheckTakenBackInAnotherWindowLeavesNoUndoOfTheOneBeforeIt() throws {
        try open(task(Self.task, "보고서", "planned"))
        window.close()
        let second = model.window()
        window.check(try row(Self.task))
        work.idle()
        try answerAll()
        try pull(task(Self.task, "보고서", "blocked"))
        second.check(try row(Self.task))
        work.idle()
        second.undoCheck()
        work.idle()
        try answerAll()
        try pull(task(Self.task, "보고서", "blocked"))

        window.undoCheck()
        work.idle()

        #expect(says(window) == nil)
        #expect(try sent().isEmpty)
    }

    /// Another device's value drawn over the check ends its undo, for good: that device may complete the Item again, and the
    /// undo would go over that with no conflict.
    @Test func anUndoEndsAsAnotherDevicesValueIsDrawnOverItsCheck() throws {
        try open(task(Self.task, "보고서", "planned"))
        window.close()
        window.screenReader(isOn: true)
        window.check(try row(Self.task))
        work.idle()
        try answerAll()
        try pull(task(Self.task, "보고서", "completed"))
        #expect(says(window) == .stored("보고서"))
        try pull(task(Self.task, "보고서", "blocked"))
        #expect(says(window) == nil)

        try pull(task(Self.task, "보고서", "completed"))
        window.undoCheck()
        work.idle()

        #expect(says(window) == nil)
        #expect(try sent().isEmpty)
    }

    /// The read that tells of the Hub's answer draws another device's value at once.
    @Test func aCheckIsNotTakenBackOverAValueThatCameWithItsAnswer() throws {
        try open(task(Self.task, "보고서", "planned"))
        window.close()
        window.check(try row(Self.task))
        work.idle()
        #expect(says(window) == .stored("보고서"))
        try answerAll()
        try pull(task(Self.task, "보고서", "blocked"))

        #expect(says(window) == nil)
        window.undoCheck()
        work.idle()
        #expect(try sent().isEmpty)
    }

    /// Pressed while it was offered, it goes out though another device's value comes before the store has it: the Hub keeps a
    /// conflict, where nothing would tell of it here.
    @Test(arguments: ["blocked", "completed"]) func anUndoPressedWhileItWasOfferedGoesOut(theirs: String) throws {
        try open(task(Self.task, "보고서", "planned"))
        window.close()
        window.check(try row(Self.task))
        work.idle()
        try answerAll()
        try pull(task(Self.task, "보고서", "completed"))
        #expect(says(window) == .stored("보고서"))
        gate.hold()
        model.reload()
        window.undoCheck()
        for value in Set(["blocked", theirs]).sorted() {
            rev += 1
            try store.sync.beginPull()
            try store.sync.applyPage(store.lastPage(cursor: rev, [task(Self.task, "보고서", value)]))
        }
        gate.release()
        work.idle()

        #expect(try sent() == [set("completed", "planned")])
    }

    /// The row was checked with that value on it: the check is offered back at once, as it waits.
    @Test func aCheckOverAnotherDevicesValueIsTakenBackAsItWaits() throws {
        try open(task(Self.task, "보고서", "planned"))
        window.close()
        window.check(try row(Self.task))
        work.idle()
        try answerAll()
        try pull(task(Self.task, "보고서", "completed"))
        try pull(task(Self.task, "보고서", "blocked"))
        gate.hold()
        window.check(try row(Self.task))
        #expect(says(window) == .storing("보고서"))
        window.undoCheck()
        gate.release()
        work.idle()

        #expect(try sent() == [set("blocked", "completed"), set("completed", "blocked")])
    }

    // MARK: a value is told from another by who wrote it, not by what it says

    /// This device's 6th was refused, another device wrote the 6th, and this one went over that. A draft begun at the 5th
    /// saw none of it.
    @Test func aDraftDoesNotPassAnotherDevicesValueThatEqualsARefusedOneOfThisDevice() throws {
        try open(report(reminders: []))
        let second = model.window()
        window.startDue(of: try drawn())
        window.pickDue(try minute("2026-03-08", "10:00"))
        try save("2026-03-06", in: second)
        try refuseAll()
        try pull(report(due: "2026-03-06T01:00:00.000Z", reminders: []))
        try save("2026-03-07", in: second)
        try answerAll()
        try pull(report(due: "2026-03-07T01:00:00.000Z", reminders: []))

        window.saveDue()
        work.idle()

        #expect(try sent() == [due("2026-03-05T01:00:00.000Z", "2026-03-08T01:00:00.000Z")])
    }

    /// Nor after a conflict that was settled by writing the same value again over the other device's.
    @Test func aDraftDoesNotPassAnotherDevicesValueThatWasWrittenOverAfterAConflict() throws {
        try open(report(reminders: []))
        let second = model.window()
        window.startDue(of: try drawn())
        window.pickDue(try minute("2026-03-08", "10:00"))
        try save("2026-03-06", in: second)
        try conflictAll()
        try pull(report(due: "2026-03-09T01:00:00.000Z", reminders: []))
        for day in ["2026-03-06", "2026-03-07"] {
            try save(day, in: second)
            try answerAll()
            try pull(report(due: "\(day)T01:00:00.000Z", reminders: []))
        }

        window.saveDue()
        work.idle()

        #expect(try sent() == [due("2026-03-05T01:00:00.000Z", "2026-03-08T01:00:00.000Z")])
    }

    /// Who wrote the 6th the first time, which the draft drew, and who again after another device's 9th, which it did not.
    @Test(arguments: [(true, true), (true, false), (false, true)])
    func aDraftDoesNotPassTheSameValueWrittenAgain(isOurs: Bool, isOursAgain: Bool) throws {
        try open(report(reminders: []))
        let second = model.window()
        for (day, isOurs) in [("2026-03-06", isOurs), ("2026-03-09", false), ("2026-03-06", isOursAgain), ("2026-03-07", true)] {
            if isOurs {
                try save(day, in: second)
                try answerAll()
            }
            try pull(report(due: "\(day)T01:00:00.000Z", reminders: []))
            if window.state.due == nil {
                window.startDue(of: try drawn())
                window.pickDue(try minute("2026-03-08", "10:00"))
            }
        }

        window.saveDue()
        work.idle()

        #expect(try sent() == [due("2026-03-06T01:00:00.000Z", "2026-03-08T01:00:00.000Z")])
    }

    /// The first of two was refused and the second waits still: a draft begun before both goes over the second.
    @Test func aDraftGoesOverAWriteThatStandsOnARefusedOne() throws {
        try open(report(reminders: []))
        let second = model.window()
        window.startDue(of: try drawn())
        window.pickDue(try minute("2026-03-08", "10:00"))
        try save("2026-03-06", in: second)
        try save("2026-03-07", in: second)
        try refuse(at: 0)

        window.saveDue()
        work.idle()

        #expect(try sent().last == due("2026-03-07T01:00:00.000Z", "2026-03-08T01:00:00.000Z"))
    }

    /// The first of two was refused in one pass and the second in the next: the third goes over what the Hub has, not over
    /// the value of the first, which this device knows was refused.
    @Test func aChoiceOverTwoRefusedInTwoPassesGoesOverTheValueTheHubHas() throws {
        try open(task(Self.task, "보고서", "planned"))
        window.setProgress(.inProgress, of: try drawn())
        work.idle()
        window.setProgress(.completed, of: try drawn())
        work.idle()
        try refuse(at: 0)
        model.reload()
        work.idle()
        gate.hold()
        window.setProgress(.blocked, of: try drawn())
        try refuseAll()
        gate.release()
        work.idle()

        #expect(try sent() == [set("planned", "blocked")])
    }

    /// A write that was refused stands again once the Hub was restored and it goes out again (D24): one pressed meanwhile on
    /// a screen that showed the item without it goes over it all the same, answered again by then or not.
    @Test(arguments: [false, true]) func aChoiceThatWaitsAsARefusedOneGoesOutAgainGoesOverThat(isTaken: Bool) throws {
        try open(task(Self.task, "보고서", "planned"))
        window.setProgress(.blocked, of: try drawn())
        work.idle()
        try answer { MutationResult(mutationID: $0, result: .rejected, reason: .deleted, conflictRecordIDs: [Self.record]) }
        model.reload()
        work.idle()
        let item = try drawn()
        #expect(try row(Self.task).progress == .planned)
        gate.hold()
        window.setProgress(.inProgress, of: item)
        try store.sync.epochChanged(F.epoch2)
        if isTaken { try answerAll() }
        try store.sync.beginPull()
        try store.sync.applyPage(store.lastPage(cursor: rev + 1, [task(Self.task, "보고서", isTaken ? "blocked" : "planned")]))
        gate.release()
        work.idle()

        #expect(try sent() == (isTaken ? [] : [set("planned", "blocked")]) + [set("blocked", "in_progress")])
    }

    /// An 되돌리기 that waits goes over its check all the same, not over one refused before that and out again.
    @Test func anUndoGoesOverItsCheckThoughAnOlderWriteGoesOutAgain() throws {
        try open(task(Self.task, "보고서", "planned"))
        window.setProgress(.blocked, of: try drawn())
        work.idle()
        try answer { MutationResult(mutationID: $0, result: .rejected, reason: .deleted, conflictRecordIDs: [Self.record]) }
        model.reload()
        work.idle()
        window.close()
        window.check(try row(Self.task))
        work.idle()
        gate.hold()
        window.undoCheck()
        try store.sync.epochChanged(F.epoch2)
        try store.sync.beginPull()
        try store.sync.applyPage(store.lastPage(cursor: rev + 1, [task(Self.task, "보고서", "planned")]))
        gate.release()
        work.idle()

        #expect(try sent() == [set("planned", "blocked"), set("planned", "completed"), set("completed", "planned")])
    }

    /// So does one the Hub had taken and another device went over since: shown again it is this device's, and refused this
    /// time it leaves what it went over.
    @Test func aWriteThatGoesOutAgainOverAnotherDevicesValueIsThisDevicesAgain() throws {
        try open(task(Self.task, "보고서", "planned"))
        window.setProgress(.blocked, of: try drawn())
        work.idle()
        try answerAll()
        try pull(task(Self.task, "보고서", "blocked"))
        try pull(task(Self.task, "보고서", "completed"))
        try store.sync.epochChanged(F.epoch2)
        try pull(task(Self.task, "보고서", "planned"))
        let item = try drawn()
        #expect(try row(Self.task).progress == .blocked)
        try refuseAll()

        window.setProgress(.inProgress, of: item)
        work.idle()

        #expect(try sent() == [set("planned", "in_progress")])
    }

    // MARK: what the user chose is never lost without a word

    /// 끝냄 pressed, and 계획 chosen over it while the pass brings another device's value in its place: 계획 is what the
    /// check went over, but not what is there. It goes out over the 끝냄 the user saw, for the Hub to keep it in a conflict.
    @Test(arguments: [true, false]) func aChoiceGoesOutThoughOnlyAnotherDevicesValueMakesItOne(isConflict: Bool) throws {
        try open(task(Self.task, "보고서", "planned"))
        window.close()
        window.check(try row(Self.task))
        work.idle()
        let item = try drawn()
        gate.hold()
        window.setProgress(.planned, of: item)
        if isConflict { try conflictAll() } else { try refuseAll() }
        try store.sync.beginPull()
        try store.sync.applyPage(store.lastPage(cursor: rev + 1, [task(Self.task, "보고서", "blocked")]))
        gate.release()
        work.idle()

        #expect(try sent() == [set("completed", "planned")])
        #expect(try row(Self.task).progress == .planned)
    }

    /// 막힘, and 계획 again, chosen on one drawing of 계획 while another device's 취소 is at the Hub. 막힘 has lost to it as 계획 is
    /// stored: nothing of this device is over 계획, but the Hub has another value, read here already or not.
    @Test(arguments: [false, true]) func aChoiceOfTheValueDrawnGoesOutThoughTheOneBeforeItLost(isPulled: Bool) throws {
        try open(task(Self.task, "보고서", "planned"))
        let item = try drawn()
        window.setProgress(.blocked, of: item)
        work.idle()

        try choose(.planned, of: item, asTheOneBeforeItLoses: isPulled)

        #expect(try sent() == [set("planned", "planned")])
    }

    /// 완료, 막힘, 완료 on one drawing: the Hub took the first, and 막힘 lost.
    @Test(arguments: [false, true]) func aChoiceMadeAgainGoesOutThoughTheOneBetweenLost(isPulled: Bool) throws {
        try open(task(Self.task, "보고서", "planned"))
        let item = try drawn()
        window.setProgress(.completed, of: item)
        work.idle()
        try answerAll()
        window.setProgress(.blocked, of: item)
        work.idle()

        try choose(.completed, of: item, asTheOneBeforeItLoses: isPulled)

        #expect(try sent() == [set("planned", "completed")])
    }

    /// 계획 was taken after 막힘 lost, and another device's value read here since: 계획 chosen again is said again.
    @Test func aChoiceTakenAlreadyGoesOutAgainOverAnotherDevicesValueSince() throws {
        try open(task(Self.task, "보고서", "planned"))
        let item = try drawn()
        window.setProgress(.blocked, of: item)
        work.idle()
        try conflictAll()
        window.setProgress(.planned, of: item)
        work.idle()
        try answerAll()
        try pull(task(Self.task, "보고서", "cancelled"))
        window.setProgress(.planned, of: item)
        work.idle()

        #expect(try sent() == [set("planned", "planned")])
    }

    /// The write the screen drew has lost, and the value the Hub kept instead is not here yet.
    @Test func aChoiceOfTheOldValueGoesOutThoughTheValueOfTheHubIsNotHere() throws {
        try open(task(Self.task, "보고서", "planned"))
        window.setProgress(.completed, of: try drawn())
        work.idle()
        let item = try drawn()
        gate.hold()
        window.setProgress(.planned, of: item)
        try conflictAll()
        gate.release()
        work.idle()

        #expect(try sent() == [set("completed", "planned")])
    }

    /// 막힘 and 계획 of one drawing were both taken, and another device's 취소 is read here since: 계획 chosen again is said again.
    @Test func aChoiceOfTheValueDrawnGoesOutAgainOverAnotherDevicesValueSince() throws {
        try open(task(Self.task, "보고서", "planned"))
        let item = try drawn()
        window.setProgress(.blocked, of: item)
        work.idle()
        try answerAll()
        window.setProgress(.planned, of: item)
        work.idle()
        try answerAll()
        try pull(task(Self.task, "보고서", "cancelled"))
        window.setProgress(.planned, of: item)
        work.idle()

        #expect(try sent() == [set("planned", "planned")])
    }

    /// That check is the waiting write: once it has lost there is nothing to take back.
    @Test func aCheckThatFindsItsValueWaitingEndsAsThatOneLoses() throws {
        try open(task(Self.task, "보고서", "planned"))
        let item = try drawn()
        window.close()
        let row = try row(Self.task)
        window.setProgress(.completed, of: item)
        work.idle()
        try answerAll()
        window.setProgress(.blocked, of: item)
        work.idle()
        try conflictAll()
        window.setProgress(.completed, of: item)
        window.check(row)
        work.idle()
        try conflictAll()
        window.undoCheck()
        work.idle()

        #expect(try sent().isEmpty)
    }

    /// The value a new drawing shows, chosen after a write before that drawing lost, is no choice.
    @Test func theValueDrawnAfterALostWriteIsNoChoice() throws {
        try open(task(Self.task, "보고서", "planned"))
        window.setProgress(.blocked, of: try drawn())
        work.idle()
        try conflictAll()
        try pull(task(Self.task, "보고서", "cancelled"))
        window.setProgress(.cancelled, of: try drawn())
        work.idle()

        #expect(try sent().isEmpty)
    }

    /// Nothing of this device since the drawing: the value drawn is no choice, though another device's is here.
    @Test func theValueDrawnIsNoChoiceThoughAnotherDevicesIsHere() throws {
        try open(task(Self.task, "보고서", "planned"))
        let item = try drawn()
        try pull(task(Self.task, "보고서", "cancelled"))
        window.setProgress(.planned, of: item)
        work.idle()

        #expect(try sent().isEmpty)
    }

    /// Nor when the value drawn is this device's own.
    @Test func aValueOfThisDeviceDrawnIsNoChoiceThoughAnotherDevicesIsHere() throws {
        try open(task(Self.task, "보고서", "planned"))
        window.setProgress(.blocked, of: try drawn())
        work.idle()
        try answerAll()
        model.reload()
        work.idle()
        let item = try drawn()
        try pull(task(Self.task, "보고서", "cancelled"))
        window.setProgress(.blocked, of: item)
        work.idle()

        #expect(try sent().isEmpty)
    }

    /// Refused, 막힘 was no other device's doing: 계획 is at the Hub as far as this device knows.
    @Test func aChoiceOfTheValueDrawnAfterARefusedOneIsNotSent() throws {
        try open(task(Self.task, "보고서", "planned"))
        let item = try drawn()
        window.setProgress(.blocked, of: item)
        work.idle()
        try refuseAll()
        window.setProgress(.planned, of: item)
        work.idle()

        #expect(try sent().isEmpty)
    }

    /// One that waits already sets what is chosen: pressed again on the old drawing, nothing more goes out. Once it has lost
    /// too, the choice is made anew.
    @Test(arguments: ["planned", "completed"]) func aChoicePressedAgainWhileItWaitsGoesOutOnce(chosen: String) throws {
        try open(task(Self.task, "보고서", "planned"))
        let item = try drawn()
        if chosen == "completed" {
            window.setProgress(.completed, of: item)
            work.idle()
            try answerAll()
        }
        window.setProgress(.blocked, of: item)
        work.idle()
        try conflictAll()
        let progress = try #require(ItemProgress(rawValue: chosen))

        for _ in 1...3 { window.setProgress(progress, of: item) }
        work.idle()
        #expect(try sent() == [set("planned", chosen)])

        try conflictAll()
        window.setProgress(progress, of: item)
        work.idle()
        #expect(try sent() == [set("planned", chosen)])
    }

    /// A check that says again what waits is still the one to take back.
    @Test func aCheckThatFindsItsValueWaitingIsTakenBack() throws {
        try open(task(Self.task, "보고서", "planned"))
        let item = try drawn()
        window.close()
        let row = try row(Self.task)
        window.setProgress(.completed, of: item)
        work.idle()
        try answerAll()
        window.setProgress(.blocked, of: item)
        work.idle()
        try conflictAll()
        window.setProgress(.completed, of: item)
        window.check(row)
        work.idle()
        window.undoCheck()
        work.idle()

        #expect(try sent() == [set("planned", "completed"), set("completed", "planned")])
    }

    /// What another process of the app wrote is not a choice made on this one's drawing: its conflict record has it.
    @Test func aChoiceOfTheValueDrawnAfterTheAppBeganAnewIsNone() throws {
        try open(task(Self.task, "보고서", "planned"))
        window.setProgress(.blocked, of: try drawn())
        work.idle()
        try conflictAll()
        let clock = store.clock
        let again = AgendaModel(data: UserData(db: store.db), work: work, now: { clock.now }, timer: timer)
        again.reload()
        work.idle()
        guard case .here(let item) = again.state.shown(Self.task) else { throw StoreError.refused("the Item does not show") }
        let window = again.window()

        window.setProgress(.planned, of: item)
        work.idle()
        #expect(try sent().isEmpty)
        window.setProgress(.inProgress, of: item)
        work.idle()

        #expect(try sent() == [set("planned", "in_progress")])
    }

    /// With only its own refused write in the way there is nothing to say: the Hub has what was chosen.
    @Test func aChoiceTheHubHasAlreadyIsNotSent() throws {
        try open(task(Self.task, "보고서", "planned"))
        window.setProgress(.completed, of: try drawn())
        work.idle()
        let item = try drawn()
        gate.hold()
        window.setProgress(.planned, of: item)
        try refuseAll()
        gate.release()
        work.idle()

        #expect(try sent().isEmpty)
        #expect(try row(Self.task).progress == .planned)
    }

    /// An 되돌리기 chose nothing of its own: with its check gone there is nothing to put back, whatever shows there now.
    @Test func anUndoWhoseCheckGaveWayToAnotherDevicesValueWritesNothing() throws {
        try open(task(Self.task, "보고서", "planned"))
        let before = try row(Self.task)
        window.setProgress(.blocked, of: try drawn())
        work.idle()
        window.close()
        window.check(before)
        work.idle()
        gate.hold()
        window.undoCheck()
        let ids = try store.batch()
        try store.sync.onResults([
            MutationResult(mutationID: ids[0], result: .applied),
            MutationResult(mutationID: ids[1], result: .conflict, appliedFields: [], conflictRecordIDs: [Self.record]),
        ])
        try store.sync.beginPull()
        try store.sync.applyPage(store.lastPage(cursor: rev + 1, [task(Self.task, "보고서", "in_progress")]))
        gate.release()
        work.idle()

        #expect(try sent().isEmpty)
        #expect(try row(Self.task).progress == .inProgress)
    }

    /// Nor does it take back a check before its own, which stands again as the Hub refused the two acts since.
    @Test func anUndoWhoseCheckWasRefusedLeavesTheOneBeforeIt() throws {
        try open(task(Self.task, "보고서", "planned"))
        window.close()
        window.check(try row(Self.task))
        work.idle()
        try answerAll()
        try pull(task(Self.task, "보고서", "completed"))
        window.uncheck(try row(Self.task))
        work.idle()
        window.check(try row(Self.task))
        work.idle()
        gate.hold()
        window.undoCheck()
        try refuseAll()
        gate.release()
        work.idle()

        #expect(try sent().isEmpty)
        #expect(try row(Self.task).progress == .completed)
    }

    /// The due time moved to the 6th, and back to the 5th over that. The Hub did not take the 6th, so the 5th is nothing to
    /// write as far as this device wrote; but another device's 9th is here.
    @Test(arguments: [true, false]) func aDueTimePutBackGoesOutOverAnotherDevicesValue(isConflict: Bool) throws {
        try open(report(reminders: []))
        try save("2026-03-06", in: window)
        window.startDue(of: try drawn())
        window.pickDue(try minute("2026-03-05", "10:00"))
        if isConflict { try conflictAll() } else { try refuseAll() }
        try pull(report(due: "2026-03-09T01:00:00.000Z", reminders: []))
        window.saveDue()
        work.idle()

        #expect(try sent() == [due("2026-03-06T01:00:00.000Z", "2026-03-05T01:00:00.000Z")])
        #expect(window.state.due == nil)
    }

    /// The same of a due time the Item had none of: the input's own, saved as it came, is what this device wrote elsewhere.
    @Test func aDueTimeSavedAsTheInputOfferedItGoesOutOverAnotherDevicesValue() throws {
        try open(change([:]))
        let first = try drawn()
        window.startDue(of: first)
        let second = model.window()
        second.startDue(of: first)
        second.saveDue()
        work.idle()
        try answerAll()
        try pull(change(["due_at": .string("2026-03-09T01:00:00.000Z")]))
        window.saveDue()
        work.idle()

        #expect(try sent() == [[ItemEdits.due: SetEntry(seen: .value(.null), to: .string("2026-03-04T02:00:00.000Z"))]])
        #expect(window.state.due == nil)
    }

    /// With no other device's value the due time put back is the one here, to its seconds, and nothing goes out.
    @Test func aDueTimePutBackToTheOneHereIsNotSent() throws {
        try open(report(due: "2026-03-05T01:00:30.000Z", reminders: []))
        try save("2026-03-06", in: window)
        window.startDue(of: try drawn())
        window.pickDue(try minute("2026-03-05", "10:00"))
        try refuseAll()
        model.reload()
        work.idle()
        window.saveDue()
        work.idle()

        #expect(try sent().isEmpty)
        #expect(window.state.due == nil)
        #expect(UserData.value(at: ItemEdits.due, in: try drawn().view.row) == .string("2026-03-05T01:00:30.000Z"))
    }

    // MARK: an answer that cannot be read

    /// What a write goes over hangs on the Hub's answers: with one unread, nothing is written and the user is told.
    @Test func aWriteWaitsForTheHubsAnswersToBeRead() throws {
        try open(task(Self.task, "보고서", "planned"))
        window.setProgress(.blocked, of: try drawn())
        work.idle()
        let item = try drawn()
        let answered = try #require(try store.batch().first)
        try conflictAll()
        try garble(answered)

        window.setProgress(.inProgress, of: item)
        work.idle()

        #expect(try sent().isEmpty)
        #expect(saysOfItem(window) == .unsaved("보고서"))
    }

    /// So does a read alone: a value the Hub did not take may be on screen still.
    @Test func aReadWhoseAnswersCannotBeReadSaysSo() throws {
        try open(task(Self.task, "보고서", "planned"))
        window.setProgress(.blocked, of: try drawn())
        work.idle()
        let answered = try #require(try store.batch().first)
        try conflictAll()
        try garble(answered)

        model.reload()
        work.idle()

        #expect(model.state.unread != nil)
    }

    // MARK: between two pieces of the work

    /// A check that repeats a completion chosen before it: that one was not stored, so the check is what will write.
    @Test func aPressThatWaitsIsTheOneToTakeBackAsSoonAsTheOneUnderItFails() {
        var presses = OwnPresses()
        presses.press(2, to: .string("completed"), on: .string("planned"), drawing: 1, undoes: nil)
        presses.press(3, to: .string("completed"), on: .string("planned"), drawing: 1, undoes: nil)
        _ = presses.run(2, showing: .string("planned"))

        presses.failed(2)

        #expect(presses.undo?.press == 3)
        #expect(presses.undo?.putsBack == .string("planned"))
    }

    /// A press of two keys that writes the other alone: what the Hub makes of that says nothing of this key.
    @Test func aKeyLeftOutOfAMutationHasNoPartInItsEnd() {
        var presses = OwnPresses()
        presses.press(2, to: .string("planned"), on: .string("planned"), drawing: 1, undoes: nil)
        #expect(presses.run(2, showing: .string("planned")) == nil)
        presses.stored(2, as: "other key")
        let lost = MutationResult(mutationID: "other key", result: .conflict, appliedFields: []).decided()
        presses.learn(["other key": .decided(lost)], at: Self.progress, read: 3)

        presses.press(4, to: .string("planned"), on: .string("planned"), drawing: 1, undoes: nil)

        #expect(presses.run(4, showing: .string("planned")) == nil)
    }

    /// A read asked for before a press shows what stood before it, though the press is made as the read lands.
    @Test func aReadShowsTheWriteBeforeItNotOnePressedSince() {
        var presses = OwnPresses()
        presses.press(2, to: .string("blocked"), on: .string("planned"), drawing: 1, undoes: nil)
        _ = presses.run(2, showing: .string("planned"))
        presses.stored(2, as: "first")
        presses.press(4, to: .string("completed"), on: .string("planned"), drawing: 1, undoes: nil)

        presses.drew(.string("blocked"), read: 3)
        presses.learn(["first": .refused], at: Self.progress, read: 5)

        #expect(presses.standing(.string("blocked"), drawing: 3) == .string("completed"))
        presses.failed(4)
        #expect(presses.standing(.string("blocked"), drawing: 3) == .string("planned"))
    }

    /// The value drawn is a choice once this device wrote since, also when it had put that value there itself: changed and
    /// put back since, it goes out over another device's value that this screen has not drawn (D39).
    @Test func aValueOfThisDevicePutBackSinceIsAChoice() {
        var presses = OwnPresses()
        write(&presses, 2, "blocked", on: "planned", drawing: 1)
        presses.drew(.string("blocked"), read: 3)
        write(&presses, 4, "completed", on: "blocked", drawing: 3)
        presses.drew(.string("completed"), read: 5)
        write(&presses, 6, "blocked", on: "completed", drawing: 5)
        presses.drew(.string("cancelled"), read: 7)

        presses.press(8, to: .string("blocked"), on: .string("blocked"), drawing: 3, undoes: nil)
        let sent = presses.run(8, showing: .string("cancelled"))

        #expect(sent?.from == .string("blocked") && sent?.to == .string("blocked"))
    }

    /// So it is when what put it back was "되돌리기".
    @Test func aValueThatAnUndoPutBackIsAChoice() {
        var presses = OwnPresses()
        write(&presses, 2, "completed", on: "planned", drawing: 1)
        presses.drew(.string("completed"), read: 3)
        write(&presses, 4, "planned", on: "completed", drawing: 3, undoes: 2)
        presses.drew(.string("cancelled"), read: 5)

        presses.press(6, to: .string("planned"), on: .string("planned"), drawing: 1, undoes: nil)
        let sent = presses.run(6, showing: .string("cancelled"))

        #expect(sent?.from == .string("planned") && sent?.to == .string("planned"))
    }

    // MARK: -

    /// The press number, which runs and is taken by the Hub.
    private func write(_ presses: inout OwnPresses, _ number: Int, _ to: String, on: String, drawing: Int, undoes: Int? = nil) {
        presses.press(number, to: .string(to), on: .string(on), drawing: drawing, undoes: undoes)
        #expect(presses.run(number, showing: .string(on)) != nil)
        presses.stored(number, as: "\(number)")
        presses.learn(["\(number)": .decided(MutationResult(mutationID: "\(number)", result: .applied).decided())], at: Self.progress, read: number + 1)
    }

    /// to pressed on item, and stored once the write that waits has lost to another device's 취소, which isPulled brings too.
    private func choose(_ to: ItemProgress, of item: AgendaModel.ItemDrawn, asTheOneBeforeItLoses isPulled: Bool) throws {
        gate.hold()
        window.setProgress(to, of: item)
        try conflictAll()
        if isPulled {
            try store.sync.beginPull()
            try store.sync.applyPage(store.lastPage(cursor: rev + 1, [task(Self.task, "보고서", "cancelled")]))
        }
        gate.release()
        work.idle()
    }

    /// The progress to pressed over item in another window, meanwhile done, and its write ended so.
    private func write(_ to: String, over item: AgendaModel.ItemDrawn, ending end: End, meanwhile: () throws -> Void = {}) throws {
        let isOfTwo = end == .takenInPart || end == .conflictedInPart
        if end == .notStored { try fillTheDisk() }
        model.edit(
            [ItemEdits.progress: .string(to)].merging(isOfTwo ? [ItemEdits.reminders: .array([.string(Self.late)])] : [:]) { $1 },
            over: isOfTwo ? item.shown(ItemEdits.progress, ItemEdits.reminders) : item.shown(ItemEdits.progress)
        )
        work.idle()
        if end == .notStored { try emptyTheDisk() }
        let written = try store.batch().last { try self.sets(ItemEdits.progress, to: to, $0) }
        try meanwhile()
        try answer(end, to: written)
    }

    /// The first Mutation that waits, or the one named, ends so, and the list is read again.
    private func answer(_ end: End, to written: String? = nil) throws {
        let id = try written ?? store.batch().first ?? ""
        let both = [ItemEdits.progress, ItemEdits.reminders]
        let result: MutationResult? = switch end {
        case .stored, .notStored, .setAside: nil
        case .taken: MutationResult(mutationID: id, result: .applied)
        case .refused: MutationResult(mutationID: id, result: .rejected, reason: .schema)
        case .conflicted, .sentAgain:
            MutationResult(mutationID: id, result: .conflict, appliedFields: [], conflictRecordIDs: [Self.record])
        case .takenInPart, .conflictedInPart:
            MutationResult(
                mutationID: id, result: .conflict, appliedFields: [both[end == .takenInPart ? 0 : 1]],
                conflictedFields: [both[end == .takenInPart ? 1 : 0]], conflictRecordIDs: [Self.record]
            )
        }
        if let result { try store.sync.onResults([result]) }
        if end == .setAside { try store.sync.refuse(mutationID: id) }
        model.reload()
        work.idle()
        if end == .sentAgain {
            try store.sync.epochChanged(F.epoch2)
            try pull(task(Self.task, "보고서", "planned"))
        }
    }

    private func sets(_ key: String, to: String, _ id: String) throws -> Bool {
        guard let body = try store.db.outbox(mutationID: id)?.body, case .patch(let patch) = try WireJSON.decode(Mutation.self, from: Data(body.utf8))
        else { return false }
        return patch.set[key]?.to == .string(to)
    }

    /// The due time picked in second and stored.
    private func save(_ day: String, in second: AgendaWindow) throws {
        second.startDue(of: try drawn())
        second.pickDue(try minute(day, "10:00"))
        second.saveDue()
        work.idle()
    }

    /// The answer kept for the Mutation id reads as nothing.
    private func garble(_ id: String) throws {
        try store.db.connection.execute(script: "UPDATE mutation_outbox SET result = '{' WHERE mutation_id = '\(id)';")
    }
}
