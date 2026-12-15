import CampusLifeKit
import Combine
import Foundation
import UserNotifications

/// The device's notification center behind the kit's port; a notification fires at its calendar fields.
struct UserNotificationCenterPort: NotificationCenterPort, @unchecked Sendable {
    let center: UNUserNotificationCenter

    func pendingIDs() async -> Set<String> {
        []
    }

    func add(_ notification: LocalNotification) async throws {}

    func remove(_ ids: Set<String>) async {}
}

/// This device's settings in UserDefaults.
struct DefaultsStore: SettingsStore, @unchecked Sendable {
    let defaults: UserDefaults

    func integer(forKey key: String) -> Int? {
        defaults.object(forKey: key) as? Int
    }

    func bool(forKey key: String) -> Bool? {
        defaults.object(forKey: key) as? Bool
    }

    func set(_ value: Int, forKey key: String) {
        defaults.set(value, forKey: key)
    }

    func set(_ value: Bool, forKey key: String) {
        defaults.set(value, forKey: key)
    }
}

/// "알림": the pre-class alarm and its lead, and the one place that asks for permission (#16 decision 11).
@MainActor
final class AlarmsScreen: ObservableObject {
    @Published private(set) var classAlarms: ClassAlarms
    @Published private(set) var allowed: Bool?
    private let settings: AlarmSettings
    private let replan: @MainActor () -> Void
    private let authorize: @MainActor () async -> Bool

    init(settings: AlarmSettings, replan: @escaping @MainActor () -> Void, authorize: @escaping @MainActor () async -> Bool) {
        self.settings = settings
        self.replan = replan
        self.authorize = authorize
        classAlarms = settings.classAlarms()
    }

    func setEnabled(_ enabled: Bool) {}

    func setLead(_ minutes: Int) {}

    func allow() async {}
}
