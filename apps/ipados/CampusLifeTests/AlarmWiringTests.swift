import CampusLifeKit
import Foundation
import Testing
import UserNotifications
import Wire

@testable import CampusLife

/// The app plans the alarms again at each point of #16 decisions 7 and 11, seen through Parts and AppServices with a
/// fake notification center. Serialized: a time-zone change reaches every AppServices made so far.
@MainActor
@Suite(.serialized)
final class AlarmWiringTests {
    let directory: URL
    static let hub = "c56a4180-65aa-42ec-a945-5fd21dec0538"
    static let epoch = "e4eaaaf2-d142-41ff-9e1f-2b3c4d5e6f70"

    let center = CountingCenter()
    let parts: Parts
    /// What the permission reader given to AppServices answers.
    var answer = AlarmPermission.refused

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

    /// Decision 7: a write through UserData that queued something plans the alarms again. These Parts have no link, so
    /// the hook's start of the passes does nothing here.
    @Test func aWriteThatQueuedSomethingPlansTheAlarmsAgain() async throws {
        let at = try Instant(millisecondsSinceEpoch: Instant.current().millisecondsSinceEpoch + 86_400_000)

        let id = try parts.items.create(ItemData(
            kind: .task, title: "보고서", fields: ["progress": .string("inbox"), "reminders": .array([.string(at.text)])]
        ))
        await parts.alarms.idle()

        #expect(await center.held.contains("reminder:\(id):\(at.millisecondsSinceEpoch)"))
    }

    /// Decision 7 through the other write seam: a resolve that queued something plans the alarms again.
    @Test func aResolveThatQueuedSomethingPlansTheAlarmsAgain() async throws {
        try pullConflict()
        let record = try #require(try parts.conflicts.shown().first)
        let choices = Dictionary(uniqueKeysWithValues: record.units.map { ($0.unit, Conflicts.Choice.hub) })

        #expect(try parts.conflicts.resolve(record.id, choices: choices, seen: record.seen) == .queued)
        await parts.alarms.idle()

        #expect(await center.replans == 1)
    }

    /// Decision 7 through the review seam (#16 8c): a decision from the Inbox that queued something plans the alarms
    /// again, and one that queued nothing does not.
    @Test func aDecisionFromTheInboxThatQueuedSomethingPlansTheAlarmsAgain() async throws {
        let suggestion = UUID().uuidString.lowercased()
        try pull([Change(entity: .suggestion, id: suggestion, rev: 1, deleted: false, data: [
            "id": .string(suggestion), "source_artifact_id": .string(UUID().uuidString.lowercased()), "action": .string("create_item"),
            "proposed": .object(["kind": .string("note"), "title": .string("메모"), "fields": .object([:])]), "evidence": .array([]),
            "fingerprint": .string(String(repeating: "ab", count: 32)), "state": .string("open"),
        ])])

        #expect(try !parts.review.dismiss(UUID().uuidString.lowercased()))
        await parts.alarms.idle()
        #expect(await center.replans == 0)

        #expect(try parts.review.accept(suggestion))
        await parts.alarms.idle()
        #expect(await center.replans == 1)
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

    /// The app's reader is the device's: on the CI simulator nothing was asked, so the screen says alarms cannot ring.
    @Test func theAlarmScreenReadsTheDevicesPermission() async throws {
        let services = AppServices(parts: parts)

        await services.alarms.readPermission()

        let status = await Self.deviceStatus()
        #expect(services.alarms.permission == AlarmPermission(status))
    }

    /// The user may turn alarms on or off in Settings and come back: the screen says what holds now.
    @Test func comingToTheFrontReadsThePermissionAgain() async throws {
        let services = AppServices(parts: parts, permission: { self.answer })
        await services.alarms.readPermission()
        #expect(services.alarms.permission == .refused)

        answer = .allowed
        await services.becameActive()

        #expect(services.alarms.permission == .allowed)
    }

    @Test func aChangeOnTheAlarmScreenPlansTheAlarmsAgain() async throws {
        let services = AppServices(parts: parts)

        services.alarms.setEnabled(true)
        await parts.alarms.idle()

        #expect(await center.replans == 1)
    }

    nonisolated static func deviceStatus() async -> UNAuthorizationStatus {
        await UNUserNotificationCenter.current().notificationSettings().authorizationStatus
    }

    /// Pulls an Event and an open conflict record on it into the store these Parts opened, on a connection of its own.
    func pullConflict() throws {
        let item = UUID().uuidString.lowercased()
        let record = UUID().uuidString.lowercased()
        let event: [String: JSONValue] = [
            "id": .string(item), "kind": .string("event"), "schema_version": .integer(1), "title": .string("박람회"),
            "fields": .object([:]), "rev": .integer(1),
            "starts_at": .string("2026-03-02T01:00:00.000Z"), "ends_at": .string("2026-03-02T02:00:00.000Z"),
        ]
        let conflict: [String: JSONValue] = [
            "id": .string(record), "entity_ref": .string("item:\(item)"),
            "set": .object(["starts_at": .object(["from": .string("2026-03-02T01:00:00.000Z"), "to": .null])]),
        ]
        try pull([
            Change(entity: .item, id: item, rev: 1, deleted: false, data: event),
            Change(entity: .conflictRecord, id: record, rev: 2, deleted: false, data: conflict),
        ])
    }

    /// Pulls changes into the store these Parts opened, on a connection of its own, while the app leaves the store alone.
    func pull(_ changes: [Change]) throws {
        try parts.link.betweenPasses { try pulled(changes) }
    }

    private func pulled(_ changes: [Change]) throws {
        let db = try StoreDatabase(path: directory.appending(path: "store.db").path)
        let sync = SyncStore(
            db: db, files: BlobFiles(directory: directory.appending(path: "blobs", directoryHint: .isDirectory)),
            copies: HubCopies(directory: directory.appending(path: "hub-copies", directoryHint: .isDirectory), now: { 0 }),
            deviceID: { nil },
            now: { Instant.current() }
        )
        try sync.knowHub(hubID: Self.hub, epoch: Self.epoch)
        try sync.beginPull()
        let page = ChangesPage(hubID: Self.hub, epoch: Self.epoch, changes: changes, nextSince: changes.last?.rev ?? 0, hasMore: false)
        try sync.applyPage(try ReceivedPage(try WireJSON.encode(page)))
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
