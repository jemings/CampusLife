import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// Which alarms the Items shown ask for (#16 decision 11), as Android's AlarmPlannerTest has them, with the iPad's
/// horizon of 30 days and its cap of 64 (16-Q10).
struct AlarmPlannerTests {
    /// Monday 2026-03-02 08:00 in Seoul.
    let now = instant("2026-03-01T23:00:00.000Z")
    /// Mondays and Wednesdays 09:00-10:15 in Seoul through the spring term.
    static let slot: JSONValue = .object([
        "weekdays": .array([.integer(1), .integer(3)]), "start": .string("09:00"), "end": .string("10:15"), "tz": .string("Asia/Seoul"),
        "from_date": .string("2026-03-02"), "until_date": .string("2026-06-19"),
    ])
    static let courseID = "0b6c8f2e-3d4a-4e5b-9c6d-7e8f9a0b1c2d"

    @Test func aClassRingsItsLeadBeforeEachMeetingWithinTheHorizon() throws {
        let course = view(.course, "자료구조", ["room": .string("공학관 301"), "schedule_slots": .array([Self.slot])])

        let alarms = AlarmPlanner.plan(items: [course], classAlarms: try ClassAlarms(enabled: true), now: now)

        #expect(alarms.map(\.at.text) == [
            "2026-03-01T23:50:00.000Z", "2026-03-03T23:50:00.000Z", "2026-03-08T23:50:00.000Z", "2026-03-10T23:50:00.000Z",
            "2026-03-15T23:50:00.000Z", "2026-03-17T23:50:00.000Z", "2026-03-22T23:50:00.000Z", "2026-03-24T23:50:00.000Z",
            "2026-03-29T23:50:00.000Z",
        ])
        let first = try #require(alarms.first)
        #expect(first.kind == .classStart)
        #expect(first.itemID == course.id)
        #expect(first.title == "자료구조")
        #expect(first.startsAt == instant("2026-03-02T00:00:00.000Z"))
        #expect(first.detail == "공학관 301")
        #expect(first.key == "class:\(course.id):\(instant("2026-03-02T00:00:00.000Z").millisecondsSinceEpoch)")
        #expect(Set(alarms.map(\.key)).count == alarms.count)
    }

    @Test func theLeadIsTheDevicesSettingAndWithThePreClassAlarmOffNoClassRings() throws {
        let course = view(.course, "자료구조", ["schedule_slots": .array([Self.slot])])

        let thirty = AlarmPlanner.plan(items: [course], classAlarms: try ClassAlarms(enabled: true, leadMinutes: 30), now: now)
        let off = AlarmPlanner.plan(items: [course], classAlarms: try ClassAlarms(enabled: false), now: now)

        #expect(thirty.first?.at == instant("2026-03-01T23:30:00.000Z"))
        #expect(off.isEmpty)
    }

    @Test func thePreClassAlarmIsOffUntilTheUserTurnsItOn() throws {
        let course = view(.course, "자료구조", ["schedule_slots": .array([Self.slot])])

        #expect(try ClassAlarms().enabled == false)
        #expect(AlarmPlanner.plan(items: [course], classAlarms: try ClassAlarms(), now: now).isEmpty)
    }

    @Test func anAlarmWhoseMomentHasPassedIsLeftOutThoughItsClassHasNotBegun() throws {
        let course = view(.course, "자료구조", ["schedule_slots": .array([Self.slot])])

        let alarms = AlarmPlanner.plan(items: [course], classAlarms: try ClassAlarms(enabled: true), now: instant("2026-03-01T23:55:00.000Z"))

        #expect(alarms.first?.at == instant("2026-03-03T23:50:00.000Z"))
    }

    @Test func aClassAlarmAtNowIsLeftOut() throws {
        let course = view(.course, "자료구조", ["schedule_slots": .array([Self.slot])])

        let alarms = AlarmPlanner.plan(items: [course], classAlarms: try ClassAlarms(enabled: true), now: instant("2026-03-01T23:50:00.000Z"))

        #expect(alarms.first?.at == instant("2026-03-03T23:50:00.000Z"))
    }

    /// The horizon cuts by the alarm's moment: the class of 2026-04-01 begins past it and its alarm, 120 minutes
    /// before, falls by it.
    @Test func aClassWhoseAlarmFallsByTheHorizonRingsThoughItsStartIsBeyondIt() throws {
        let course = view(.course, "자료구조", ["schedule_slots": .array([Self.slot])])

        let alarms = AlarmPlanner.plan(items: [course], classAlarms: try ClassAlarms(enabled: true, leadMinutes: 120), now: now)

        #expect(alarms.last?.at == instant("2026-03-31T22:00:00.000Z"))
        #expect(alarms.last?.startsAt == instant("2026-04-01T00:00:00.000Z"))
    }

    /// 60 minutes before the class of 2026-04-01 09:00 in Seoul is the horizon's last moment, which is in it.
    @Test func aClassAlarmExactlyAtTheHorizonRings() throws {
        let course = view(.course, "자료구조", ["schedule_slots": .array([Self.slot])])

        let alarms = AlarmPlanner.plan(items: [course], classAlarms: try ClassAlarms(enabled: true, leadMinutes: 60), now: now)

        #expect(alarms.last?.at == instant("2026-03-31T23:00:00.000Z"))
    }

    @Test func theRemindersOfEveryKindRingTheSixThatCarryThemAndAKindThisBuildDoesNotKnow() throws {
        let at = "2026-03-03T00:00:00.000Z"
        let reminders: [String: JSONValue] = ["reminders": .array([.string(at)])]
        let items = [
            view(.task, "task", reminders.merging(["progress": .string("inbox")]) { $1 }),
            view(.assignment, "assignment", reminders.merging(["course_id": .string(Self.courseID)]) { $1 }),
            view(.exam, "exam", reminders.merging(["course_id": .string(Self.courseID)]) { $1 }),
            view(.event, "event", reminders),
            view(.opportunity, "opportunity", reminders),
            view(.announcement, "announcement", reminders),
            view(ItemKind(rawValue: "club_meeting"), "club", reminders),
        ]

        let alarms = AlarmPlanner.plan(items: items, classAlarms: try ClassAlarms(enabled: true), now: now)

        #expect(alarms.map(\.itemID) == items.map(\.id))
        #expect(alarms.map(\.title) == items.map { $0.title ?? "" })
        #expect(Set(alarms.map(\.kind)) == [.reminder])
        #expect(Set(alarms.map(\.at)) == [instant(at)])
    }

    /// #117 decision 1: a done Item (completed or cancelled, Agenda.done) rings no reminder and keeps them; any other
    /// progress, one this build does not know, and none ring.
    @Test func aDoneItemRingsNoReminderAndKeepsThem() throws {
        let at = "2026-03-03T00:00:00.000Z"
        func reminded(_ progress: String?) -> [String: JSONValue] {
            var fields: [String: JSONValue] = ["reminders": .array([.string(at)]), "course_id": .string(Self.courseID)]
            if let progress { fields["progress"] = .string(progress) }
            return fields
        }
        let items = [
            view(.task, "completed", reminded("completed")),
            view(.assignment, "cancelled", reminded("cancelled")),
            view(.opportunity, "opportunity completed", reminded("completed")),
            view(.task, "planned", reminded("planned")),
            view(.task, "blocked", reminded("blocked")),
            view(.task, "archived", reminded("archived")),
            view(.assignment, "none", reminded(nil)),
        ]

        let alarms = AlarmPlanner.plan(items: items, classAlarms: try ClassAlarms(), now: now)

        #expect(alarms.map(\.title) == ["planned", "blocked", "archived", "none"])
        #expect(items[0].fields["reminders"] == .array([.string(at)]))
    }

    @Test func remindersPastOrBeyondTheHorizonWaitAndOneThatIsNoInstantIsPassedOver() throws {
        let task = view(.task, "보고서", [
            "progress": .string("planned"),
            "reminders": .array([
                "2026-03-01T22:59:59.999Z", "2026-03-01T23:00:00.000Z", "2026-03-01T23:00:00.001Z", "tomorrow",
                "2026-03-31T23:00:00.000Z", "2026-03-31T23:00:00.001Z",
            ].map(JSONValue.string)),
        ])

        let alarms = AlarmPlanner.plan(items: [task], classAlarms: try ClassAlarms(), now: now)

        #expect(alarms.map(\.at.text) == ["2026-03-01T23:00:00.001Z", "2026-03-31T23:00:00.000Z"])
    }

    @Test func aPlanKeepsTheSoonestAlarmsUpToItsCapOf64() throws {
        let many = (0..<84).map { try! Instant(millisecondsSinceEpoch: now.millisecondsSinceEpoch + 60_000 * Int64($0 + 1)) }
        let task = view(.task, "많음", ["progress": .string("inbox"), "reminders": .array(many.reversed().map { .string($0.text) })])

        let alarms = AlarmPlanner.plan(items: [task], classAlarms: try ClassAlarms(), now: now)

        #expect(alarms.count == 64)
        #expect(alarms.map(\.at) == Array(many.prefix(64)))
    }

    /// reminders may hold a moment twice (no uniqueItems in the schema); the copy takes no place under the cap.
    @Test func duplicatesDoNotTakeTheCapsPlaces() throws {
        let many = try (0..<64).map { try Instant(millisecondsSinceEpoch: now.millisecondsSinceEpoch + 60_000 * Int64($0 + 1)) }
        let twice = many.flatMap { [JSONValue.string($0.text), .string($0.text)] }
        let task = view(.task, "많음", ["progress": .string("inbox"), "reminders": .array(twice)])

        let alarms = AlarmPlanner.plan(items: [task], classAlarms: try ClassAlarms(), now: now)

        #expect(alarms.map(\.at) == many)
    }

    @Test func oneMeetingRingsOnceAndASlotOrACourseThatCannotBeReadLeavesTheRestPlanned() throws {
        var mars = Self.slot
        if case .object(var members) = mars {
            members["tz"] = .string("Mars/Base")
            mars = .object(members)
        }
        let twice = view(.course, "자료구조", ["schedule_slots": .array([Self.slot, Self.slot, mars])])
        let unreadable = view(.course, "운영체제", ["schedule_slots": .string("월 9시")])

        let alarms = AlarmPlanner.plan(items: [unreadable, twice], classAlarms: try ClassAlarms(enabled: true), now: now)

        #expect(Set(alarms.map(\.itemID)) == [twice.id])
        #expect(alarms.count == 9)
    }

    @Test func theLeadIsFrom0To120Minutes() throws {
        #expect(try ClassAlarms(enabled: true, leadMinutes: 0).leadMinutes == 0)
        #expect(try ClassAlarms(enabled: true, leadMinutes: 120).leadMinutes == 120)
        #expect(throws: StoreError.self) { try ClassAlarms(enabled: true, leadMinutes: -1) }
        #expect(throws: StoreError.self) { try ClassAlarms(enabled: true, leadMinutes: 121) }
    }

    func view(_ kind: ItemKind, _ title: String, _ fields: [String: JSONValue]) -> UserData.ItemView {
        let id = UUID().uuidString.lowercased()
        let row: [String: JSONValue] = [
            "id": .string(id), "kind": .string(kind.rawValue), "title": .string(title), "fields": .object(fields),
        ]
        return UserData.ItemView(id: id, kind: kind, row: row, pending: false)
    }
}

func instant(_ text: String) -> Instant {
    try! Instant(parsing: text)
}
