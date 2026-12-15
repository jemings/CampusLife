import CampusLifeKit
import Foundation
import Testing
import Wire

@testable import CampusLife

/// The app plans the alarms again at each point of #16 decisions 7 and 11, seen through Parts and AppServices with a
/// fake notification center. Serialized: a time-zone change reaches every AppServices made so far.
@MainActor
@Suite(.serialized)
final class AlarmWiringTests {
    let directory: URL
    let center = CountingCenter()
    let parts: Parts

    init() throws {
        directory = FileManager.default.temporaryDirectory.appending(path: "alarm-wiring-\(UUID().uuidString)", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let defaults = try #require(UserDefaults(suiteName: "alarm-wiring-\(UUID().uuidString)"))
        parts = try Parts(
            at: directory, deviceName: "시험 iPad", keychainService: "campuslife.alarm-wiring.\(UUID().uuidString)",
            notifications: center, settings: DefaultsStore(defaults: defaults)
        )
    }

    deinit {
        try? FileManager.default.removeItem(at: directory)
    }

    /// Decision 7: the write seams' hook starts the passes and plans the alarms again.
    @Test func aWriteThatQueuedSomethingPlansTheAlarmsAgain() async throws {
        let at = try Instant(millisecondsSinceEpoch: Instant.current().millisecondsSinceEpoch + 86_400_000)

        let id = try parts.items.create(ItemData(
            kind: .task, title: "보고서", fields: ["progress": .string("inbox"), "reminders": .array([.string(at.text)])]
        ))
        await parts.alarms.idle()

        #expect(await center.held.contains("reminder:\(id):\(at.millisecondsSinceEpoch)"))
    }

    @Test func aPassPlansTheAlarmsAgain() async throws {
        let services = AppServices(parts: parts)

        parts.schedule.requestSync()

        #expect(await center.reached(replans: 1))
        withExtendedLifetime(services) {}
    }

    @Test func comingToTheFrontPlansTheAlarmsAgain() async throws {
        let services = AppServices(parts: parts)

        await services.becameActive()
        await parts.alarms.idle()

        #expect(await center.replans == 1)
    }

    @Test func aTimeZoneChangePlansTheAlarmsAgain() async throws {
        let services = AppServices(parts: parts)

        NotificationCenter.default.post(name: .NSSystemTimeZoneDidChange, object: nil)
        await parts.alarms.idle()

        #expect(await center.replans == 1)
        withExtendedLifetime(services) {}
    }

    @Test func aChangeOnTheAlarmScreenPlansTheAlarmsAgain() async throws {
        let services = AppServices(parts: parts)

        services.alarms.setEnabled(true)
        await parts.alarms.idle()

        #expect(await center.replans == 1)
    }
}

/// A notification center that counts the replans, each of which reads what is pending once.
actor CountingCenter: NotificationCenterPort {
    private(set) var held: Set<String> = []
    private(set) var replans = 0

    func pendingIDs() -> Set<String> {
        replans += 1
        return held
    }

    func add(_ notification: LocalNotification) {
        held.insert(notification.id)
    }

    func remove(_ ids: Set<String>) {
        held.subtract(ids)
    }

    /// Whether count replans have run within ten seconds; a pass runs on a queue of its own.
    func reached(replans count: Int) async -> Bool {
        for _ in 0..<200 {
            if replans >= count { return true }
            try? await Task.sleep(for: .milliseconds(50))
        }
        return replans >= count
    }
}
