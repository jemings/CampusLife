import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// The way from a reminder's notification to its Item (#176 decisions 2 and 3).
struct ItemRouteTests {
    static let item = "0b6c8f2e-3d4a-4e5b-9c6d-7e8f9a0b1c2d"
    static let other = "1b6c8f2e-3d4a-4e5b-9c6d-7e8f9a0b1c2d"

    @Test func theNotificationOfAPlannedReminderLeadsToItsItemAndAClasssDoesNot() throws {
        let now = try Instant(parsing: "2026-03-02T00:00:00.000Z")
        let items = [
            UserData.ItemView(id: Self.item, kind: .task, row: [
                "title": .string("보고서"), "fields": .object(["reminders": .array([.string("2026-03-03T00:00:00.000Z")])]),
            ], pending: false),
            UserData.ItemView(id: Self.other, kind: .course, row: [
                "title": .string("자료구조"), "fields": .object(["schedule_slots": .array([AlarmPlannerTests.slot])]),
            ], pending: false),
        ]
        let plan = AlarmPlanner.plan(items: items, classAlarms: try ClassAlarms(enabled: true), now: now)

        let reminders = plan.filter { $0.kind == .reminder }
        let classes = plan.filter { $0.kind == .classStart }

        #expect(reminders.map { AlarmRoute.item(notificationID: $0.key) } == [Self.item])
        #expect(!classes.isEmpty)
        #expect(classes.allSatisfy { AlarmRoute.item(notificationID: $0.key) == nil })
        #expect(reminders.first?.key == "reminder:\(Self.item):1772496000000")
    }

    @Test(arguments: [
        "", "reminder", "reminder:\(item)", "reminder:\(item):", "reminder:\(item):soon", "reminder:\(item):+5", "reminder:\(item):5:6",
        "reminder:not-an-id:1772496000000", "reminder:0B6C8F2E-3D4A-4E5B-9C6D-7E8F9A0B1C2D:1772496000000",
        "class:\(item):1772496000000", "Reminder:\(item):1772496000000", " reminder:\(item):1772496000000",
        "reminder:\(item):99999999999999999",
    ])
    func anIDOfNoShapeThisAppWritesLeadsNowhere(_ id: String) {
        #expect(AlarmRoute.item(notificationID: id) == nil)
    }

    @Test func theWayWaitsForAWindowInFrontAndOnlyTheFirstTakesIt() {
        var route = ItemRoute()
        #expect(route.take(inFront: true, over: UnsavedText()) == nil)
        route.ask(Self.item)

        #expect(route.take(inFront: false, over: UnsavedText()) == nil)
        #expect(route.waiting == Self.item)
        #expect(route.take(inFront: true, over: UnsavedText()) == Self.item)
        #expect(route.take(inFront: true, over: UnsavedText()) == nil)
        #expect(route.waiting == nil)
    }

    @Test func theLastAskedReplacesOneNotTakenYet() {
        var route = ItemRoute()
        route.ask(Self.item)
        route.ask(Self.other)

        #expect(route.take(inFront: true, over: UnsavedText()) == Self.other)
        #expect(route.take(inFront: true, over: UnsavedText()) == nil)
    }

    /// The window with text typed in it keeps the way waiting while any of its editors has some.
    @Test func aWindowWithUnsavedTextTakesNoWayUntilTheLastOfItIsGone() {
        let note = UUID()
        let conflict = UUID()
        var text = UnsavedText()
        text.changed(note)
        text.changed(note)
        text.changed(conflict)
        var route = ItemRoute()
        route.ask(Self.item)

        #expect(route.take(inFront: true, over: text) == nil)
        text.closed(note)
        #expect(route.take(inFront: true, over: text) == nil)
        #expect(route.waiting == Self.item)
        text.closed(conflict)
        text.closed(conflict)
        #expect(route.take(inFront: true, over: text) == Self.item)
    }

    @Test func aWindowWithNoneTakesTheWayAnotherWindowsTextKeepsWaiting() {
        var writing = UnsavedText()
        writing.changed(UUID())
        var route = ItemRoute()
        route.ask(Self.item)

        #expect(route.take(inFront: true, over: writing) == nil)
        #expect(route.take(inFront: true, over: UnsavedText()) == Self.item)
        #expect(route.waiting == nil)
    }

    /// #219 re-review 6: a second reminder of the Item that waits is another way, told again.
    @Test func aWayAskedForAgainIsAnotherThoughItLeadsToTheSameItem() {
        var route = ItemRoute()
        route.ask(Self.item)
        let first = route

        route.ask(Self.item)

        #expect(route != first)
        #expect(route.waiting == first.waiting)
    }

    @Test func aWayDroppedOpensNothingAndTheNextOneDoes() {
        var route = ItemRoute()
        route.ask(Self.item)
        route.drop()
        #expect(route.take(inFront: true, over: UnsavedText()) == nil)

        route.ask(Self.other)
        #expect(route.take(inFront: true, over: UnsavedText()) == Self.other)
    }
}
