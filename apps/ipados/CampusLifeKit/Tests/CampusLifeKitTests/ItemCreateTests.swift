import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// The rules of a new Item (#117 decision 7, #176 PR3): a task or an event, a new task planned, one with its reminders or a
/// weekly repeat as the Hub's repeat form makes it; case for case with Android's ItemCreateTest. What it reads from typed text
/// (NOT_A_TIME, NO_START, NOT_A_KIND, NO_UNTIL, REMINDERS_ON_REPEAT) a date input and the types leave no case of.
struct ItemCreateTests {
    typealias Draft = ItemCreate.Draft

    @Test func aTaskAndAnEventAreMadeHereAndNoOtherKind() {
        #expect(ItemCreate.Kind.allCases.map(\.item) == [.task, .event])
    }

    @Test func aNewTaskIsPlannedItsTitleTrimmedAsOnTheHubAndWithNoDateItHasNoDueTime() throws {
        #expect(try single(draft { $0.title = "  보고서\n" }) == ItemData(kind: .task, title: "보고서", fields: planned))
        #expect(refusal(draft { $0.title = "   " }) == .noTitle)
        #expect(refusal(draft { $0.title = "" }) == .noTitle)
    }

    @Test func aTasksDateAndTimeAreItsDueTimeOnSeoulsClockADateAloneAnAllDayDueDate() throws {
        let timed = try draft {
            $0.isDated = true
            $0.start = try minute("2026-03-05", "10:00")
        }
        #expect(try single(timed) == ItemData(kind: .task, title: "보고서", dueAt: try at("2026-03-05T01:00:00.000Z"), fields: planned))

        var allDay = timed
        allDay.isTimed = false
        #expect(try single(allDay) == ItemData(kind: .task, title: "보고서", dueAt: try on("2026-03-05"), allDay: true, fields: planned))
    }

    @Test func anEventStartsAtItsDateToItsEndAndTakesNoEndBeforeItsStart() throws {
        let timed = try event("2026-03-05", "14:00", until: "2026-03-05", "15:30")
        #expect(try single(timed) == ItemData(
            kind: .event, title: "보고서", startsAt: try at("2026-03-05T05:00:00.000Z"), endsAt: try at("2026-03-05T06:30:00.000Z"), fields: [:]
        ))

        var endless = timed
        endless.hasEnd = false
        #expect(try single(endless).endsAt == nil)
        endless.isTimed = false
        #expect(try single(endless) == ItemData(kind: .event, title: "보고서", startsAt: try on("2026-03-05"), allDay: true, fields: [:]))

        #expect(refusal(try event("2026-03-05", "14:00", until: "2026-03-05", "13:00")) == .endsBeforeStart)
    }

    /// An event has a date whether or not the task it was before had one.
    @Test func anEventHasADateThoughATaskNeedsNone() throws {
        #expect(try single(draft { $0.kind = .event }).startsAt == at("2026-03-04T02:00:00.000Z"))
    }

    @Test func oneItemTakesItsRemindersAndTheHubsRulesForThemAreKeptBeforeTheOutbox() throws {
        let early = try minute("2026-03-05", "08:00")
        let held: JSONValue = .array([.string("2026-03-04T23:00:00.000Z")])
        #expect(try single(draft { $0.reminders = [early] }).fields == ["progress": .string("planned"), "reminders": held])
        #expect(try single(draft { $0.kind = .event; $0.reminders = [early] }).fields == ["reminders": held])

        #expect(refusal(draft { $0.reminders = [early, early] }) == .reminderTwice)
        #expect(refusal(draft { $0.reminders = [DisplayedMinute(date: later(than: "9999-12-31"), time: WallTime(minutesSinceMidnight: 540))] }) == .outOfYears)
    }

    @Test func datesOutsideTheYears0001To9999AreRefusedBeforeTheOutbox() throws {
        let beyond = DisplayedMinute(date: later(than: "9999-12-31"), time: WallTime(minutesSinceMidnight: 600))
        for isTimed in [true, false] {
            #expect(refusal(draft { $0.isDated = true; $0.isTimed = isTimed; $0.start = beyond }) == .outOfYears)
            #expect(refusal(draft { $0.kind = .event; $0.hasEnd = true; $0.isTimed = isTimed; $0.end = beyond }) == .outOfYears)
        }
        // 0001-01-01 08:00 in Seoul (its mean time then, +8:27:52) is in the year 0, before the first an instant is written in.
        #expect(refusal(try draft { $0.isDated = true; $0.start = try minute("0001-01-01", "08:00") }) == .outOfYears)
        #expect(try single(draft { $0.isDated = true; $0.start = try minute("0001-01-01", "10:00") }).dueAt != nil)
        #expect(try single(draft { $0.isDated = true; $0.start = try minute("9999-12-31", "23:00") }).dueAt != nil)
    }

    @Test func aRepeatMakesOneItemForEachDayOfASeoulRuleFromItsStartToItsEndAndNoSeries() throws {
        let study = try weekly([3, 1], "09:00", "10:30", from: "2026-03-02", until: "2026-03-11") { $0.kind = .event }

        #expect(try items(study) == ["2026-03-02", "2026-03-04", "2026-03-09", "2026-03-11"].map { day in
            ItemData(kind: .event, title: "보고서", startsAt: try at("\(day)T00:00:00.000Z"), endsAt: try at("\(day)T01:30:00.000Z"), fields: [:])
        })
        let rule = try rule([1, 3], from: "2026-03-02", until: "2026-03-11")
        #expect(try items(study).map(\.startsAt) == rule.occurrences().map { .at($0.start) })
    }

    /// A task's occurrences take place as the Hub's repeat form writes them: a start and an end, no due time.
    @Test func aRepeatedTaskIsPlannedWithEachDaysStartAndEndAndNoDueTime() throws {
        #expect(try items(weekly([3], "09:00", "10:30", from: "2026-03-02", until: "2026-03-08")) == [ItemData(
            kind: .task, title: "보고서", startsAt: at("2026-03-04T00:00:00.000Z"), endsAt: at("2026-03-04T01:30:00.000Z"), fields: planned
        )])
    }

    @Test func aRepeatTakesNoRemindersAsOnTheHubAndOnesLeftFromTheSingleFormDoNotGoOut() throws {
        let made = try items(club { $0.reminders = [try minute("2026-03-06", "17:00"), try minute("2026-03-06", "17:00")] })
        #expect(made.map(\.fields) == Array(repeating: [:], count: 4))
    }

    @Test func whatTheKindOrTheRepeatHidesNeitherGoesOutNorDecidesTheSave() throws {
        let task = try single(draft {
            $0.isDated = true
            $0.start = try minute("2026-03-05", "10:00")
            $0.hasEnd = true
            $0.end = try minute("2026-03-04", "09:00")
        })
        #expect(task.dueAt == (try at("2026-03-05T01:00:00.000Z")))
        #expect(task.endsAt == nil)

        // A repeat that makes nothing, under a single one.
        let once = try single(draft { $0.kind = .event; $0.weekdays = []; $0.closes = .midnight; $0.until = $0.from.next(-9) })
        #expect(once.endsAt == nil)

        // A single one that ends before its start, under a repeat.
        #expect(try items(club { $0.hasEnd = true; $0.end = try minute("2026-03-01", "00:00") }).count == 4)
        #expect(try items(club { $0.isTimed = false }).allSatisfy { $0.allDay == nil })
    }

    /// The Hub's single form takes ends_at as a moment of its own, at or after the start.
    @Test func anEventsEndMayFallOnALaterDayAtItsStartTooButNotBeforeIt() throws {
        let night = try single(event("2026-03-05", "23:00", until: "2026-03-06", "01:00"))
        #expect(night.startsAt == (try at("2026-03-05T14:00:00.000Z")))
        #expect(night.endsAt == (try at("2026-03-05T16:00:00.000Z")))
        #expect(refusal(try event("2026-03-05", "23:00", until: "2026-03-05", "01:00")) == .endsBeforeStart)

        let moment = try single(event("2026-03-05", "14:00", until: "2026-03-05", "14:00"))
        #expect(moment.endsAt == moment.startsAt)

        // Of whole days the times do not show, so they decide nothing.
        let days = try single(event("2026-03-05", "14:00", until: "2026-03-07", "09:00", isTimed: false))
        #expect(days.endsAt == (try on("2026-03-07")))
        #expect(days.allDay == true)
        #expect(try single(event("2026-03-05", "14:00", until: "2026-03-05", "09:00", isTimed: false)).endsAt == on("2026-03-05"))
        #expect(refusal(try event("2026-03-05", "09:00", until: "2026-03-04", "14:00", isTimed: false)) == .endsBeforeStart)
    }

    /// The repeat's own rule (common/local_time_rule): the last day may be the first, the end must be after the start.
    @Test func aRepeatOfOneDayMakesOneItemAndOneEndingAtItsStartIsRefused() throws {
        #expect(try items(club { $0.until = try CalendarDate(parsing: "2026-03-06"); $0.from = $0.until }).map(\.startsAt) == [at("2026-03-06T09:00:00.000Z")])
        #expect(refusal(try club { $0.closes = $0.opens }) == .endsBeforeStart)
        #expect(refusal(try club { $0.closes = WallTime(minutesSinceMidnight: 1) }) == .endsBeforeStart)
    }

    @Test func aRepeatNeedsAWeekdayADayBetweenItsDatesInOrderAndDatesInTheYearsWritten() throws {
        #expect(refusal(try club { $0.weekdays = [] }) == .noWeekday)
        #expect(refusal(try club { $0.until = try CalendarDate(parsing: "2026-03-01") }) == .untilBeforeFrom)
        #expect(refusal(try club { $0.until = try CalendarDate(parsing: "2026-03-05") }) == .noDay)
        #expect(refusal(try club { $0.until = later(than: "9999-12-31") }) == .outOfYears)
    }

    @Test func aRepeatMakesAtMost200ItemsOneBatchOfMutations() throws {
        func daily(until: String) throws -> Draft { try weekly(Set(1...7), "07:00", "08:00", from: "2026-01-01", until: until) }
        #expect(try items(daily(until: "2026-07-19")).count == 200)
        #expect(refusal(try daily(until: "2026-07-20")) == .tooMany)
        // The whole calendar on one weekday: counted, not walked.
        #expect(refusal(try weekly([2], "07:00", "08:00", from: "0001-01-01", until: "9999-12-31")) == .tooMany)
    }

    @Test(arguments: [([1, 3], "2026-03-02", "2026-03-11"), ([2, 6, 7], "2026-02-25", "2026-05-03"), ([4], "2026-03-06", "2026-03-11")])
    func aRepeatsDaysAreCountedAsItsWalkFindsThemBeforeItIsWalked(weekdays: [Int], from: String, until: String) throws {
        let rule = try rule(weekdays, from: from, until: until)
        #expect(ItemCreate.days(of: rule) == (try rule.occurrences().count))
    }

    /// What the form says it will make, before there is a title.
    @Test func aRepeatTellsHowManyItemsItMakesOnceItMakesAny() throws {
        #expect(NewItem(try club { $0.title = "" }).count == 4)
        #expect(NewItem(try club { $0.weekdays = [] }).count == nil)
        #expect(NewItem(try club { $0.until = try CalendarDate(parsing: "2026-03-05") }).count == nil)
    }

    // MARK: the inputs

    /// Wednesday 2026-03-04 10:20 in Seoul.
    @Test func aBlankFormIsATaskWithNoDateAndItsInputsStandAtTheNextHourAndToday() throws {
        let blank = try draft { $0.title = "" }
        #expect(blank.kind == .task && !blank.repeats && !blank.isDated && blank.isTimed && !blank.hasEnd && blank.reminders.isEmpty)
        #expect(blank.start == (try minute("2026-03-04", "11:00")))
        #expect(blank.end == (try minute("2026-03-04", "12:00")))
        #expect(blank.weekdays.isEmpty)
        #expect(blank.from == (try CalendarDate(parsing: "2026-03-04")))
        #expect(blank.until == blank.from)
    }

    @Test func theEndMovesWithTheStartOverMidnightToo() throws {
        let moved = try draft { $0.start = try minute("2026-12-31", "23:30") }
        #expect(moved.end == (try minute("2027-01-01", "00:30")))
        #expect(try draft { $0.start = try minute("2025-12-31", "23:30") }.end == minute("2026-01-01", "00:30"))
    }

    /// What was in order stays so: a day's end follows its start within the day, and the last day is not left before the first.
    @Test func aRepeatsEndAndLastDayFollowItsStartAndFirstDay() throws {
        var club = try club { $0.opens = WallTime(minutesSinceMidnight: 9 * 60) }
        #expect(club.closes.text == "11:00")
        club.opens = WallTime(minutesSinceMidnight: 23 * 60)
        #expect(club.closes.text == "23:59")
        club.closes = WallTime(minutesSinceMidnight: 60)
        club.opens = WallTime(minutesSinceMidnight: 8 * 60)
        #expect(club.closes.text == "01:00")

        // On its way to midnight and back the end is as it was: the hour the user gave it, or the last one it moved to.
        club = try self.club { _ in }
        let before = club
        for hour in [23, 9] { club.opens = WallTime(minutesSinceMidnight: hour * 60 + 30) }
        club.opens = before.opens
        #expect(club == before)
        club.opens = WallTime(minutesSinceMidnight: 23 * 60)
        club.closes = WallTime(minutesSinceMidnight: 23 * 60 + 30)
        club.opens = WallTime(minutesSinceMidnight: 9 * 60)
        #expect(club.closes.text == "09:30")

        club.from = try CalendarDate(parsing: "2026-03-30")
        #expect(club.until.text == "2026-03-31")
        club.from = try CalendarDate(parsing: "2026-04-03")
        #expect(club.until.text == "2026-04-03")
    }

    @Test func aReminderIsAddedAtTheStartThatShowsOrElseAtTheNextHourAndNeverTwiceAtOneTime() throws {
        let now = try Instant(parsing: "2026-03-04T01:20:00.000Z")
        func added(_ change: (inout Draft) throws -> Void) throws -> [DisplayedMinute] {
            var draft = try draft(change)
            draft.addReminder(at: now)
            return draft.reminders
        }
        let dated = try minute("2026-03-05", "10:00"), next = try minute("2026-03-04", "11:00")
        #expect(try added { $0.start = dated } == [next])
        #expect(try added { $0.start = dated; $0.isDated = true } == [dated])
        #expect(try added { $0.start = dated; $0.kind = .event } == [dated])
        #expect(try added { $0.start = dated; $0.kind = .event; $0.isTimed = false } == [next])
        #expect(try added { $0.start = try minute("2026-03-04", "10:20"); $0.isDated = true } == [next])
        #expect(try added { $0.reminders = [next, try minute("2026-03-04", "12:00")] }.last == minute("2026-03-04", "13:00"))
    }

    // MARK: -

    private let planned: [String: JSONValue] = ["progress": .string("planned")]

    /// A task filled in from a blank form at 10:20 on 2026-03-04 in Seoul.
    private func draft(_ change: (inout Draft) throws -> Void) rethrows -> Draft {
        guard let now = try? Instant(parsing: "2026-03-04T01:20:00.000Z"), var draft = Draft(at: now) else { preconditionFailure("no blank form") }
        draft.title = "보고서"
        try change(&draft)
        return draft
    }

    private func event(_ from: String, _ start: String, until: String, _ end: String, isTimed: Bool = true) throws -> Draft {
        try draft {
            $0.kind = .event
            $0.isTimed = isTimed
            $0.start = try minute(from, start)
            $0.hasEnd = true
            $0.end = try minute(until, end)
        }
    }

    private func weekly(
        _ weekdays: Set<Int>, _ opens: String, _ closes: String, from: String, until: String, _ change: (inout Draft) throws -> Void = { _ in }
    ) throws -> Draft {
        try draft {
            $0.repeats = true
            $0.weekdays = weekdays
            $0.opens = try WallTime(parsing: opens)
            $0.closes = try WallTime(parsing: closes)
            $0.from = try CalendarDate(parsing: from)
            $0.until = try CalendarDate(parsing: until)
            try change(&$0)
        }
    }

    /// An event on the four Fridays of a March, from 18:00 to 20:00.
    private func club(_ change: (inout Draft) throws -> Void) throws -> Draft {
        try weekly([5], "18:00", "20:00", from: "2026-03-02", until: "2026-03-31") {
            $0.kind = .event
            try change(&$0)
        }
    }

    private func rule(_ weekdays: [Int], from: String, until: String) throws -> LocalTimeRule {
        LocalTimeRule(
            weekdays: weekdays, start: try WallTime(parsing: "09:00"), end: try WallTime(parsing: "10:30"), tz: "Asia/Seoul",
            fromDate: try CalendarDate(parsing: from), untilDate: try CalendarDate(parsing: until)
        )
    }

    private func items(_ draft: Draft) throws -> [ItemData] { try ItemCreate.items(draft).get() }

    private func single(_ draft: Draft) throws -> ItemData {
        let made = try items(draft)
        #expect(made.count == 1)
        return try #require(made.first)
    }

    private func refusal(_ draft: Draft) -> ItemCreate.Refusal? {
        if case .failure(let why) = ItemCreate.items(draft) { why } else { nil }
    }

    private func at(_ instant: String) throws -> DateValue { .at(try Instant(parsing: instant)) }

    private func on(_ date: String) throws -> DateValue { .on(LocalDay(date: try CalendarDate(parsing: date), tz: "Asia/Seoul")) }

    private func minute(_ date: String, _ time: String) throws -> DisplayedMinute {
        DisplayedMinute(date: try CalendarDate(parsing: date), time: try WallTime(parsing: time))
    }

    /// The day after date, which may be one no contract writes.
    private func later(than date: String) -> CalendarDate { ((try? CalendarDate(parsing: date)) ?? .init(daysSinceEpoch: 0)).next(1) }
}

extension CalendarDate {
    fileprivate func next(_ days: Int) -> CalendarDate { CalendarDate(daysSinceEpoch: daysSinceEpoch + days) }
}
