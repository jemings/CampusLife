import CampusLifeKit
import Foundation
import Testing
import UserNotifications
import XCTest

@testable import CampusLife

/// The alarm screen (#16 decision 11): the pre-class alarm and its lead kept on this device and planned again at once,
/// and permission asked only from "알림 허용".
@MainActor
final class AlarmsScreenTests {
    let defaults: UserDefaults
    let settings: AlarmSettings
    var replans = 0
    var asked = 0

    init() throws {
        defaults = try #require(UserDefaults(suiteName: "alarms-\(UUID().uuidString)"))
        settings = AlarmSettings(store: DefaultsStore(defaults: defaults))
    }

    func screen(allowing: Bool = true) -> AlarmsScreen {
        AlarmsScreen(settings: settings, replan: { self.replans += 1 }, authorize: {
            self.asked += 1
            return allowing
        })
    }

    @Test func theClassAlarmStartsOffAndTurningItOnIsKeptAndPlansAgain() throws {
        let screen = screen()
        #expect(screen.classAlarms.enabled == false)

        screen.setEnabled(true)

        #expect(screen.classAlarms.enabled)
        #expect(settings.classAlarms().enabled)
        #expect(replans == 1)
        #expect(asked == 0)
    }

    @Test func aLeadIsKeptWithin0To120AndPlansAgain() throws {
        let screen = screen()

        screen.setLead(30)
        #expect(settings.classAlarms().leadMinutes == 30)
        screen.setLead(130)
        #expect(screen.classAlarms.leadMinutes == 120)
        screen.setLead(-5)
        #expect(settings.classAlarms().leadMinutes == 0)

        #expect(replans == 3)
    }

    @Test func permissionIsAskedOnlyByTheAllowButtonWhichSaysTheAnswerAndPlansAgain() async throws {
        let screen = screen(allowing: false)
        screen.setEnabled(true)
        screen.setLead(20)
        #expect(asked == 0)

        await screen.allow()

        #expect(asked == 1)
        #expect(screen.allowed == false)
        #expect(replans == 3)
    }
}

/// The real UNUserNotificationCenter behind the port: add, pending, remove.
final class UserNotificationCenterPortTests: XCTestCase {
    func testTheRealCenterKeepsWhatThePortAddsAndForgetsWhatItRemoves() async throws {
        let center = UNUserNotificationCenter.current()
        let probe = "probe:\(UUID().uuidString)"
        let request = UNNotificationRequest(
            identifier: probe, content: UNMutableNotificationContent(),
            trigger: UNTimeIntervalNotificationTrigger(timeInterval: 86_400, repeats: false)
        )
        do {
            try await center.add(request)
        } catch {
            throw XCTSkip("이 시뮬레이터의 알림 센터가 권한 없이 예약을 받지 않습니다: \(error)")
        }
        let held = await center.pendingNotificationRequests().map(\.identifier)
        center.removePendingNotificationRequests(withIdentifiers: [probe])
        guard held.contains(probe) else {
            throw XCTSkip("이 시뮬레이터의 알림 센터는 권한 없이 대기 알림을 남기지 않아 add·pending·remove를 볼 수 없습니다")
        }

        let port = UserNotificationCenterPort(center: center)
        let id = "reminder:\(UUID().uuidString.lowercased()):1"
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = try XCTUnwrap(TimeZone(identifier: "Asia/Seoul"))
        var fire = calendar.dateComponents([.year, .month, .day, .hour, .minute, .second], from: Date().addingTimeInterval(2 * 86_400))
        fire.calendar = calendar
        fire.timeZone = calendar.timeZone

        try await port.add(LocalNotification(id: id, title: "보고서", body: nil, fire: fire))
        let pending = await port.pendingIDs()
        let request2 = await center.pendingNotificationRequests().first { $0.identifier == id }
        await port.remove([id])
        let after = await port.pendingIDs()

        XCTAssertTrue(pending.contains(id))
        XCTAssertEqual(request2?.content.title, "보고서")
        XCTAssertEqual((request2?.trigger as? UNCalendarNotificationTrigger)?.dateComponents.hour, fire.hour)
        XCTAssertFalse(after.contains(id))
    }
}
