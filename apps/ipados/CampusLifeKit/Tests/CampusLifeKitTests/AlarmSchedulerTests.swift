import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// The center's pending notifications kept to the plan (#16 decision 11): a replan takes away what the plan left and
/// adds the plan, the same replan twice changes nothing, and a moment keeps its instant when the zone changes.
final class AlarmSchedulerTests {
    /// A center that keeps what it was given, replacing a notification of the same id as UNUserNotificationCenter does.
    actor Center: NotificationCenterPort {
        private(set) var pending: [String: LocalNotification] = [:]
        private(set) var removed: [Set<String>] = []

        func pendingIDs() -> Set<String> {
            Set(pending.keys)
        }

        func add(_ notification: LocalNotification) {
            pending[notification.id] = notification
        }

        func remove(_ ids: Set<String>) {
            removed.append(ids)
            for id in ids { pending[id] = nil }
        }

        func seed(_ id: String) {
            pending[id] = LocalNotification(id: id, title: "옛 알림", body: nil, fire: DateComponents())
        }

        func forgetRemoved() {
            removed = []
        }
    }

    final class Box: @unchecked Sendable {
        var items: [UserData.ItemView] = []
        var zone = TimeZone(identifier: "Asia/Seoul")!
    }

    final class Store: SettingsStore, @unchecked Sendable {
        private let lock = NSLock()
        private var values: [String: Any] = [:]

        func integer(forKey key: String) -> Int? { read(key) as? Int }
        func bool(forKey key: String) -> Bool? { read(key) as? Bool }
        func set(_ value: Int, forKey key: String) { write(value, key) }
        func set(_ value: Bool, forKey key: String) { write(value, key) }

        private func read(_ key: String) -> Any? {
            lock.lock()
            defer { lock.unlock() }
            return values[key]
        }

        private func write(_ value: Any, _ key: String) {
            lock.lock()
            values[key] = value
            lock.unlock()
        }
    }

    /// Monday 2026-03-02 08:00 in Seoul.
    static let now = instant("2026-03-01T23:00:00.000Z")

    let center = Center()
    let box = Box()
    let store = Store()
    let settings: AlarmSettings
    let scheduler: AlarmScheduler

    init() {
        let box = box
        settings = AlarmSettings(store: store)
        scheduler = AlarmScheduler(center: center, items: { box.items }, settings: settings, now: { Self.now }, zone: { box.zone })
    }

    @Test func aReplanAddsThePlanAndTakesAwayWhatIsPendingButNotInIt() async throws {
        await center.seed("reminder:gone:1")
        box.items = [task("보고서", ["2026-03-03T00:00:00.000Z", "2026-03-04T00:00:00.000Z"])]

        let plan = try await scheduler.replan()

        #expect(plan.count == 2)
        #expect(await center.pendingIDs() == Set(plan.map(\.key)))
        #expect(await center.removed.reduce(Set<String>()) { $0.union($1) } == ["reminder:gone:1"])
    }

    @Test func theSameReplanTwiceTakesNothingAwayAndLeavesTheSamePending() async throws {
        box.items = [task("보고서", ["2026-03-03T00:00:00.000Z"]), course()]
        settings.setClassAlarms(try ClassAlarms(enabled: true))
        try await scheduler.replan()
        let first = await center.pending
        await center.forgetRemoved()

        try await scheduler.replan()

        #expect(await center.removed.allSatisfy { $0.isEmpty })
        #expect(await center.pending == first)
    }

    @Test func aReminderTakenOffItsItemAndACacheEmptiedTakeTheirAlarmsAway() async throws {
        box.items = [task("보고서", ["2026-03-03T00:00:00.000Z", "2026-03-04T00:00:00.000Z"])]
        try await scheduler.replan()
        let id = box.items[0].id

        box.items = [task("보고서", ["2026-03-04T00:00:00.000Z"], id: id)]
        try await scheduler.replan()
        #expect(await center.pendingIDs() == ["reminder:\(id):\(instant("2026-03-04T00:00:00.000Z").millisecondsSinceEpoch)"])

        box.items = []
        try await scheduler.replan()
        #expect(await center.pendingIDs().isEmpty)
    }

    @Test func aChangedZoneKeepsTheMomentAndNamesItInTheNewZone() async throws {
        let at = instant("2026-03-03T00:00:00.000Z")
        box.items = [task("보고서", [at.text])]
        try await scheduler.replan()
        let key = "reminder:\(box.items[0].id):\(at.millisecondsSinceEpoch)"
        let seoul = try #require(await center.pending[key]?.fire)
        #expect(seoul.timeZone == TimeZone(identifier: "Asia/Seoul"))
        #expect(seoul.hour == 9)

        box.zone = try #require(TimeZone(identifier: "America/Los_Angeles"))
        try await scheduler.replan()

        let losAngeles = try #require(await center.pending[key]?.fire)
        #expect(losAngeles.timeZone == box.zone)
        #expect(losAngeles.day == 2)
        #expect(losAngeles.hour == 16)
        #expect(losAngeles.date == Date(timeIntervalSince1970: Double(at.millisecondsSinceEpoch) / 1000))
    }

    @Test func aClassSaysItsStartInTheDisplayZoneAndItsRoomAndAReminderItsTitle() async throws {
        settings.setClassAlarms(try ClassAlarms(enabled: true))
        box.items = [course(), task("보고서", ["2026-03-03T00:00:00.000Z"])]

        try await scheduler.replan()

        let shown = await center.pending.values.sorted { $0.id < $1.id }
        let lecture = try #require(shown.first { $0.id.hasPrefix("class:") })
        #expect(lecture.title == "자료구조 수업")
        #expect(lecture.body == "09:00 · 공학관 301")
        let reminder = try #require(shown.first { $0.id.hasPrefix("reminder:") })
        #expect(reminder.title == "보고서")
        #expect(reminder.body == nil)
    }

    @Test func turningThePreClassAlarmOnPlansItsClassesAtTheNextReplan() async throws {
        box.items = [course()]
        try await scheduler.replan()
        #expect(await center.pendingIDs().isEmpty)

        settings.setClassAlarms(try ClassAlarms(enabled: true, leadMinutes: 30))
        let plan = try await scheduler.replan()

        #expect(plan.first?.at == instant("2026-03-01T23:30:00.000Z"))
        #expect(await center.pendingIDs() == Set(plan.map(\.key)))
    }

    @Test func theSettingIsKeptAndAnUnsetOrOutOfRangeOneReadsAsTheDefault() throws {
        #expect(try settings.classAlarms() == ClassAlarms(enabled: false, leadMinutes: 10))

        settings.setClassAlarms(try ClassAlarms(enabled: true, leadMinutes: 120))
        #expect(try settings.classAlarms() == ClassAlarms(enabled: true, leadMinutes: 120))

        store.set(121, forKey: AlarmSettings.leadMinutesKey)
        #expect(try settings.classAlarms() == ClassAlarms(enabled: true, leadMinutes: 10))
        store.set(-1, forKey: AlarmSettings.leadMinutesKey)
        #expect(try settings.classAlarms() == ClassAlarms(enabled: true, leadMinutes: 10))
    }

    @Test func onlyAWriteThatQueuedSomethingPlansAgain() async throws {
        let fixture = try StoreFixture(clock: "2026-03-02T01:00:00.000Z")
        try fixture.sync.knowHub(hubID: StoreFixture.hubID, epoch: StoreFixture.epoch)
        let reader = UserData(db: fixture.db)
        // One connection: the replan's read and the writes take turns, as DeviceLink.betweenPasses makes them in the app.
        let store = Turns()
        let alarms = AlarmScheduler(
            center: center, items: { try store.take { try reader.items() } }, settings: settings, now: { Self.now },
            zone: { TimeZone(identifier: "Asia/Seoul")! }
        )
        let data = UserData(db: fixture.db, wrote: { alarms.replanSoon() })
        let conflicts = Conflicts(db: fixture.db, wrote: { alarms.replanSoon() })

        let id = try store.take {
            try data.create(ItemData(
                kind: .task, title: "보고서",
                fields: ["progress": .string("inbox"), "reminders": .array([.string("2026-03-03T00:00:00.000Z")])]
            ))
        }
        try store.take { try data.patch(EntityRef(entity: .item, id: id), ["title": .string("보고서")]) }
        _ = try store.take { try conflicts.resolve(UUID().uuidString.lowercased(), choices: [:], seen: [:]) }
        await alarms.idle()

        #expect(alarms.requests == 1)
        #expect(await center.pendingIDs() == ["reminder:\(id):\(instant("2026-03-03T00:00:00.000Z").millisecondsSinceEpoch)"])
    }

    func task(_ title: String, _ reminders: [String], id: String = UUID().uuidString.lowercased()) -> UserData.ItemView {
        let fields: [String: JSONValue] = ["progress": .string("inbox"), "reminders": .array(reminders.map(JSONValue.string))]
        let row: [String: JSONValue] = ["id": .string(id), "kind": .string("task"), "title": .string(title), "fields": .object(fields)]
        return UserData.ItemView(id: id, kind: .task, row: row, pending: false)
    }

    func course() -> UserData.ItemView {
        let id = AlarmPlannerTests.courseID
        let fields: [String: JSONValue] = ["room": .string("공학관 301"), "schedule_slots": .array([AlarmPlannerTests.slot])]
        let row: [String: JSONValue] = ["id": .string(id), "kind": .string("course"), "title": .string("자료구조"), "fields": .object(fields)]
        return UserData.ItemView(id: id, kind: .course, row: row, pending: false)
    }
}

/// Runs each body alone, as DeviceLink.betweenPasses does.
final class Turns: @unchecked Sendable {
    private let lock = NSLock()

    func take<T>(_ body: () throws -> T) rethrows -> T {
        lock.lock()
        defer { lock.unlock() }
        return try body()
    }
}
