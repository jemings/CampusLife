import CampusLifeKit
import Combine
import Foundation
import SwiftUI
import UserNotifications

/// The device's notification center behind the kit's port; a notification fires at its calendar fields.
struct UserNotificationCenterPort: NotificationCenterPort, @unchecked Sendable {
    let center: UNUserNotificationCenter

    func pendingIDs() async -> Set<String> {
        Set(await center.pendingNotificationRequests().map(\.identifier))
    }

    func add(_ notification: LocalNotification) async throws {
        let content = UNMutableNotificationContent()
        content.title = notification.title
        if let body = notification.body { content.body = body }
        content.sound = .default
        let trigger = UNCalendarNotificationTrigger(dateMatching: notification.fire, repeats: false)
        try await center.add(UNNotificationRequest(identifier: notification.id, content: content, trigger: trigger))
    }

    func remove(_ ids: Set<String>) async {
        center.removePendingNotificationRequests(withIdentifiers: Array(ids))
    }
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

/// The app's answer to the device's notification center: an alarm due while the app is in front is shown and sounds,
/// and a tap on a reminder's leads to its Item (#176 decision 2), a tap on a class's opens the app, nothing more (#117).
/// The center holds its delegate weakly, so shared keeps it.
final class AlarmPresenter: NSObject, UNUserNotificationCenterDelegate, Sendable {
    @MainActor static let shared = AlarmPresenter(routes: ItemRoutes())

    /// Where the way waits: a tap may launch the app, before there is a window.
    let routes: ItemRoutes

    init(routes: ItemRoutes) {
        self.routes = routes
    }

    func userNotificationCenter(
        _ center: UNUserNotificationCenter, willPresent notification: UNNotification
    ) async -> UNNotificationPresentationOptions {
        [.banner, .list, .sound]
    }

    func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse) async {
        await tapped(response.notification.request.identifier)
    }

    /// The notification id was tapped.
    @MainActor func tapped(_ id: String) {
        if let itemID = AlarmRoute.item(notificationID: id) { routes.ask(itemID) }
    }
}

/// Whether this device lets the alarms ring.
enum AlarmPermission: Sendable, Equatable {
    case allowed
    case notAsked
    case refused

    init(_ status: UNAuthorizationStatus) {
        switch status {
        case .notDetermined: self = .notAsked
        case .denied: self = .refused
        case .authorized, .provisional, .ephemeral: self = .allowed
        @unknown default: self = .allowed
        }
    }

    /// Reads the device's answer without asking.
    static func current() async -> AlarmPermission {
        AlarmPermission(await UNUserNotificationCenter.current().notificationSettings().authorizationStatus)
    }
}

/// "알림": the pre-class alarm and its lead, and the one place that asks for permission (#16 decision 11).
@MainActor
final class AlarmsScreen: ObservableObject {
    @Published private(set) var classAlarms: ClassAlarms
    @Published private(set) var permission: AlarmPermission?
    private let settings: AlarmSettings
    private let replan: @MainActor () -> Void
    private let authorize: @MainActor () async -> Bool
    private let permissionNow: @MainActor () async -> AlarmPermission

    init(
        settings: AlarmSettings, replan: @escaping @MainActor () -> Void, authorize: @escaping @MainActor () async -> Bool,
        permission: @escaping @MainActor () async -> AlarmPermission
    ) {
        self.settings = settings
        self.replan = replan
        self.authorize = authorize
        permissionNow = permission
        classAlarms = settings.classAlarms()
    }

    /// Reads whether the alarms may ring, without asking; the app does so each time it becomes active, its launch
    /// included.
    func readPermission() async {
        permission = await permissionNow()
    }

    func setEnabled(_ enabled: Bool) {
        keep(ClassAlarms.kept(enabled: enabled, leadMinutes: classAlarms.leadMinutes))
    }

    /// Keeps minutes as the lead, held to 0–120.
    func setLead(_ minutes: Int) {
        keep(ClassAlarms.kept(enabled: classAlarms.enabled, leadMinutes: min(max(minutes, 0), ClassAlarms.maxLeadMinutes)))
    }

    /// "알림 허용": the one place that asks for permission; a plan follows, as one made before it may have been dropped.
    func allow() async {
        permission = await authorize() ? .allowed : .refused
        replan()
    }

    private func keep(_ value: ClassAlarms) {
        settings.setClassAlarms(value)
        classAlarms = value
        replan()
    }
}

/// "알림": the pre-class alarm, its lead, and "알림 허용".
struct AlarmsView: View {
    @ObservedObject var screen: AlarmsScreen

    var body: some View {
        Form {
            Section {
                Toggle("수업 전 알림", isOn: Binding(get: { screen.classAlarms.enabled }, set: { screen.setEnabled($0) }))
                    .accessibilityIdentifier("alarms.class")
                Stepper(
                    "수업 \(screen.classAlarms.leadMinutes)분 전",
                    value: Binding(get: { screen.classAlarms.leadMinutes }, set: { screen.setLead($0) }),
                    in: 0...ClassAlarms.maxLeadMinutes, step: 5
                )
                .disabled(!screen.classAlarms.enabled)
            } footer: {
                Text("iPad에서는 처음에 꺼져 있습니다. 수업 전 알림은 휴대폰에서 울리고, 녹음도 휴대폰에서 하기 때문입니다.")
            }
            Section {
                Button("알림 허용") { Task { await screen.allow() } }
                    .accessibilityIdentifier("alarms.allow")
                permissionNote
            } footer: {
                Text("마감·일정의 알림 시각과 수업 전 알림 가운데 30일 안의 가까운 64개를 이 기기에 예약합니다. 앱을 열 때 다시 맞춥니다.")
            }
        }
        .navigationTitle("알림")
    }

    @ViewBuilder private var permissionNote: some View {
        switch screen.permission {
        case .allowed?:
            Text("알림이 허용되어 있습니다.").foregroundStyle(.secondary)
        case .notAsked?:
            Text("알림을 아직 허용하지 않아 이 기기에서 알림이 울리지 않습니다. \"알림 허용\"을 누르세요.").foregroundStyle(.red)
        case .refused?:
            Text("알림이 허용되지 않아 이 기기에서 알림이 울리지 않습니다. 설정 앱에서 CampusLife의 알림을 켜세요.").foregroundStyle(.red)
        case nil:
            EmptyView()
        }
    }
}
