import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// The Item screen's edits as values (#117 decisions 6 and 9), case for case with Android's ItemEditsTest but for its
/// typed text, which this app has none of (#176 decision 5). The moves and the late reminders are the expected values of
/// the contract's vectors (fixtures/reminders/moved, late), written out: the kit binds Wire's rule, it does not make its
/// own.
struct ItemEditsTests {
    @Test func aTaskChoosesAmongTheSixProgressValuesAnAssignmentAndAnOpportunityAlsoNoneAnotherKindNothing() {
        let six: [ItemProgress?] = [.inbox, .planned, .inProgress, .blocked, .completed, .cancelled]
        #expect(ItemEdits.progressChoices(.task) == six)
        #expect(ItemEdits.progressChoices(.assignment) == six + [nil])
        #expect(ItemEdits.progressChoices(.opportunity) == six + [nil])
        #expect(ItemEdits.progressChoices(.exam).isEmpty)
    }

    /// moved/by_the_length_of_an_instant_move.
    @Test func aDueTimeMovedByTwoHoursMovesItsRemindersByTwoHours() throws {
        let move = ItemEdits.dueMove(
            try at("2026-03-31T23:00:00.000Z"), from: try due("2026-04-01T00:00:00.000Z"), to: try due("2026-04-01T02:00:00.000Z"), move: true
        )

        #expect(try move.reminders == at("2026-04-01T01:00:00.000Z"))
        #expect(!move.notMoved)
        #expect(!move.merged)
    }

    /// moved/by_the_days_of_an_all_day_move.
    @Test func anAllDayDueDateMovedTwoDaysMovesItsRemindersTwoDays() throws {
        let move = ItemEdits.dueMove(
            try at("2026-03-31T15:00:00.000Z", "2026-04-01T00:00:00.000Z"), from: try day("2026-04-01"), to: try day("2026-04-03"), move: true
        )

        #expect(try move.reminders == at("2026-04-02T15:00:00.000Z", "2026-04-03T00:00:00.000Z"))
    }

    /// moved/in_their_own_order: the array keeps its order, which a later seen compares.
    @Test func movedRemindersKeepTheirOwnOrder() throws {
        let move = ItemEdits.dueMove(
            try at("2026-03-31T12:00:00.000Z", "2026-03-30T12:00:00.000Z"), from: try due("2026-04-01T00:00:00.000Z"),
            to: try due("2026-04-02T00:00:00.000Z"), move: true
        )

        #expect(try move.reminders == at("2026-04-01T12:00:00.000Z", "2026-03-31T12:00:00.000Z"))
    }

    /// moved/two_reminders_the_move_makes_one_keep_the_first.
    @Test func twoRemindersTheMovePutsAtOneMomentAreKeptAsOneAndTheScreenSaysSo() throws {
        let held = try at("1987-10-10T16:30:00.000Z", "1987-10-01T00:00:00.000Z", "1987-10-10T17:30:00.000Z")

        let move = ItemEdits.dueMove(held, from: try day("2026-03-03"), to: try day("2026-03-04"), move: true)

        #expect(try move.reminders == at("1987-10-11T17:30:00.000Z", "1987-10-02T00:00:00.000Z"))
        #expect(move.merged)
    }

    /// moved/a_move_past_the_last_year: nothing moves, and the screen says so.
    @Test func aMoveThatWouldTakeAReminderPastTheLastYearMovesNoneOfThem() throws {
        let move = ItemEdits.dueMove(
            try at("2025-12-30T00:00:00.000Z", "2027-01-02T00:00:00.000Z"), from: try day("2026-01-01"), to: try day("9998-12-31"), move: true
        )

        #expect(move.reminders == nil)
        #expect(move.notMoved)
    }

    @Test func remindersStayWhenTheMoveIsNotAskedForWhenThereAreNoneOrWhenThereWasNoDueTime() throws {
        let held = try at("2026-03-31T23:00:00.000Z")
        let from = try due("2026-04-01T00:00:00.000Z")
        let to = try due("2026-04-01T02:00:00.000Z")
        #expect(ItemEdits.dueMove(held, from: from, to: to, move: false).reminders == nil)
        let none = ItemEdits.dueMove([], from: from, to: to, move: true)
        #expect(none.reminders == nil)
        // No reminders is no move that failed.
        #expect(!none.notMoved)
        let fromNone = ItemEdits.dueMove(held, from: nil, to: to, move: true)
        #expect(fromNone.reminders == nil)
        #expect(!fromNone.notMoved)
    }

    /// late/after_a_due_instant, with the reminders staying.
    @Test func aDueTimeMovedBeforeItsRemindersWarnsOfTheOnesThatRingAfterIt() throws {
        let held = try at("2026-04-01T09:00:00.000Z", "2026-04-01T15:00:00.000Z", "2026-04-02T00:00:00.000Z")

        let move = ItemEdits.dueMove(held, from: try due("2026-04-03T00:00:00.000Z"), to: try due("2026-04-01T14:59:59.999Z"), move: false)

        #expect(try move.late == at("2026-04-01T15:00:00.000Z", "2026-04-02T00:00:00.000Z"))
    }

    /// late/an_all_day_due_date_from_midnight_after_it: an all-day date ends at Seoul's midnight after it.
    @Test func anAllDayDueDateWarnsOfTheRemindersFromTheMidnightAfterItInSeoul() throws {
        let held = try at("2026-03-31T15:00:00.000Z", "2026-04-01T14:59:59.999Z", "2026-04-01T15:00:00.000Z")

        let move = ItemEdits.dueMove(held, from: try day("2026-04-05"), to: try day("2026-04-01"), move: false)

        #expect(try move.late == at("2026-04-01T15:00:00.000Z"))
    }

    @Test func theLateWarningIsOfTheRemindersTheMoveLeaves() throws {
        // Moved with the due time, none rings after it.
        let move = ItemEdits.dueMove(
            try at("2026-03-31T23:00:00.000Z"), from: try due("2026-04-01T00:00:00.000Z"), to: try due("2026-03-31T00:00:00.000Z"), move: true
        )

        #expect(try move.reminders == at("2026-03-30T23:00:00.000Z"))
        #expect(move.late.isEmpty)
    }

    /// #117 PR3 review: the Hub's Item form writes no key whose text is left as drawn. A date input gives back a minute, so
    /// the seconds and milliseconds of a due time not changed would go (#176 decision 5).
    @Test func aDueTimeLeftAsDrawnChangesNothingThoughTheMinuteDrawnDropsItsSeconds() throws {
        let held: JSONValue = .array([.string("2026-03-05T00:00:00.000Z")])
        let timed = ItemEdits.Drawn(due: .string("2026-03-05T14:59:59.999Z"), reminders: held, allDay: false)
        #expect(ItemEdits.dueChange(try minute("2026-03-05", "23:59"), over: timed, move: true) == .unchanged)

        let allDay = ItemEdits.Drawn(due: try json("2026-04-01", "America/New_York"), reminders: .null, allDay: true)
        #expect(ItemEdits.dueChange(try minute("2026-04-01", "09:00"), over: allDay, move: true) == .unchanged)
    }

    /// moved/by_the_length_of_an_instant_move, picked on Seoul's clock.
    @Test func aDueTimePickedAnewMovesItsRemindersByWiresRule() throws {
        let drawn = ItemEdits.Drawn(due: .string("2026-04-01T00:00:00.000Z"), reminders: .array([.string("2026-03-31T23:00:00.000Z")]), allDay: false)

        let move = try saves(ItemEdits.dueChange(try minute("2026-04-01", "11:00"), over: drawn, move: true))

        #expect(try move.to == due("2026-04-01T02:00:00.000Z"))
        #expect(try move.reminders == at("2026-04-01T01:00:00.000Z"))
    }

    /// The one check before the Outbox covers the due time too: what the Hub's instant pattern refuses is never queued.
    @Test func aDueTimeOutsideTheYearsTheContractWritesIsRefused() throws {
        let timed = ItemEdits.Drawn(due: .string("2026-04-01T00:00:00.000Z"), reminders: .null, allDay: false)
        // Seoul's clock in the year 1 is 8:27:52 ahead, so 08:00 there is in the year 0 in UTC.
        #expect(ItemEdits.dueChange(try minute("0001-01-01", "08:00"), over: timed, move: true) == .refused(.outOfYears))
        // 10000-01-01 08:00 in Seoul is still 9999 in UTC, which the contract writes; 10:00 is not.
        let after = CalendarDate(daysSinceEpoch: try CalendarDate(parsing: "9999-12-31").daysSinceEpoch + 1)
        let early = DisplayedMinute(date: after, time: try WallTime(parsing: "08:00"))
        #expect(try saves(ItemEdits.dueChange(early, over: timed, move: true)).to == due("9999-12-31T23:00:00.000Z"))
        let late = DisplayedMinute(date: after, time: try WallTime(parsing: "10:00"))
        #expect(ItemEdits.dueChange(late, over: timed, move: true) == .refused(.outOfYears))
        let allDay = ItemEdits.Drawn(due: try json("2026-04-01", "Asia/Seoul"), reminders: .null, allDay: true)
        #expect(ItemEdits.dueChange(late, over: allDay, move: true) == .refused(.outOfYears))
    }

    @Test func remindersThisBuildCannotReadStayAsTheDueTimeMovesAndTheLateWarningReadsTheOnesItCan() throws {
        let drawn = ItemEdits.Drawn(
            due: .string("2026-04-03T00:00:00.000Z"), reminders: .array([.string("2026-04-02T00:00:00.000Z"), .string("내일")]), allDay: false
        )

        let move = try saves(ItemEdits.dueChange(try minute("2026-04-01", "09:00"), over: drawn, move: true))

        #expect(move.reminders == nil)
        #expect(!move.notMoved)
        #expect(try move.late == at("2026-04-02T00:00:00.000Z"))
    }

    @Test func aDueTimePickedKeepsTheShapeTheItemHasAnAllDayDateInItsOwnZone() throws {
        let allDay = ItemEdits.Drawn(due: try json("2026-04-01", "America/New_York"), reminders: .null, allDay: true)
        #expect(try saves(ItemEdits.dueChange(try minute("2026-04-03", "09:00"), over: allDay, move: true)).to == day("2026-04-03", "America/New_York"))
        let none = ItemEdits.Drawn(due: .null, reminders: .null, allDay: false)
        #expect(try saves(ItemEdits.dueChange(try minute("2026-04-03", "09:30"), over: none, move: true)).to == due("2026-04-03T00:30:00.000Z"))
        let noDay = ItemEdits.Drawn(due: .null, reminders: .null, allDay: true)
        #expect(try saves(ItemEdits.dueChange(try minute("2026-04-03", "00:00"), over: noDay, move: true)).to == day("2026-04-03"))
    }

    @Test func aReminderAddedGoesAfterTheOnesHeldInTheirOwnOrderAndOneAlreadyThereIsRefused() throws {
        let held = try at("2026-04-02T00:00:00.000Z", "2026-04-01T00:00:00.000Z")

        #expect(
            try ItemEdits.added(held, Instant(parsing: "2026-03-31T00:00:00.000Z"))
                == .success(at("2026-04-02T00:00:00.000Z", "2026-04-01T00:00:00.000Z", "2026-03-31T00:00:00.000Z"))
        )
        #expect(try ItemEdits.added(held, Instant(parsing: "2026-04-01T00:00:00.000Z")) == .failure(.alreadyThere))
    }

    @Test func aReminderRemovedLeavesTheOthersInTheirOwnOrder() throws {
        let held = try at("2026-04-03T00:00:00.000Z", "2026-04-01T00:00:00.000Z", "2026-04-02T00:00:00.000Z")

        #expect(
            try ItemEdits.removed(held, Instant(parsing: "2026-04-01T00:00:00.000Z"))
                == .success(at("2026-04-03T00:00:00.000Z", "2026-04-02T00:00:00.000Z"))
        )
    }

    @Test func noRemindersLeftAreWrittenAsNoneAndTheRemindersHeldReadInTheirOwnOrder() throws {
        let two: JSONValue = .array([.string("2026-04-02T00:00:00.000Z"), .string("2026-04-01T00:00:00.000Z")])
        #expect(ItemEdits.json([]) == .null)
        #expect(ItemEdits.json(try at("2026-04-02T00:00:00.000Z", "2026-04-01T00:00:00.000Z")) == two)
        #expect(try ItemEdits.held(two) == at("2026-04-02T00:00:00.000Z", "2026-04-01T00:00:00.000Z"))
        #expect(ItemEdits.held(.null) == [])
        #expect(ItemEdits.held(.string("내일")) == nil)
        #expect(ItemEdits.held(.array([.string("2026-04-02T00:00:00.000Z"), .string("내일")])) == nil)
    }

    private func at(_ instants: String...) throws -> [Instant] { try instants.map(Instant.init(parsing:)) }

    private func due(_ instant: String) throws -> DateValue { .at(try Instant(parsing: instant)) }

    private func day(_ date: String, _ zone: String = "Asia/Seoul") throws -> DateValue {
        .on(LocalDay(date: try CalendarDate(parsing: date), tz: zone))
    }

    private func json(_ date: String, _ zone: String) throws -> JSONValue { .object(["date": .string(date), "tz": .string(zone)]) }

    private func minute(_ date: String, _ time: String) throws -> DisplayedMinute {
        DisplayedMinute(date: try CalendarDate(parsing: date), time: try WallTime(parsing: time))
    }

    private func saves(_ change: ItemEdits.DueChange) throws -> ItemEdits.DueMove {
        guard case .saves(let move) = change else { throw StoreError.refused("\(change) saves nothing") }
        return move
    }
}
