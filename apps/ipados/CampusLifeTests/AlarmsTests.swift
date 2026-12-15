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

    func screen(allowing: Bool = true, permission: AlarmPermission = .allowed) -> AlarmsScreen {
        AlarmsScreen(
            settings: settings, replan: { self.replans += 1 },
            authorize: {
                self.asked += 1
                return allowing
            },
            permission: { permission }
        )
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
        #expect(screen.permission == .refused)
        #expect(replans == 3)
    }

    /// Until "알림 허용" is answered the device drops every alarm without a word, so the screen says so as it comes up.
    @Test func theScreenReadsThePermissionAsItAppearsWithoutAsking() async throws {
        let screen = screen(permission: .notAsked)
        #expect(screen.permission == nil)

        await screen.appeared()

        #expect(screen.permission == .notAsked)
        #expect(asked == 0)
    }

    /// Provisional and ephemeral permission keep the notifications this app adds (the real-center test counts on it).
    @Test func eachStatusSaysWhetherAlarmsRing() {
        #expect(AlarmPermission(.notDetermined) == .notAsked)
        #expect(AlarmPermission(.denied) == .refused)
        #expect(AlarmPermission(.authorized) == .allowed)
        #expect(AlarmPermission(.provisional) == .allowed)
        #expect(AlarmPermission(.ephemeral) == .allowed)
    }
}

/// An alarm due while the app is in front is shown and sounds, as it does with the app away.
struct AlarmPresenterTests {
    @Test func theAppShowsAnAlarmDueWhileItIsInFrontWithItsSound() async throws {
        let presenter = try #require(await MainActor.run { UNUserNotificationCenter.current().delegate as? AlarmPresenter })
        let notification = try #require(try Self.blankNotification())

        let options = await presenter.userNotificationCenter(.current(), willPresent: notification)

        #expect(options == [.banner, .list, .sound])
    }

    /// UNNotification has no public initializer; willPresent reads nothing of it, so one decoded from an empty archive
    /// serves.
    static func blankNotification() throws -> UNNotification? {
        let archiver = NSKeyedArchiver(requiringSecureCoding: false)
        archiver.finishEncoding()
        let unarchiver = try NSKeyedUnarchiver(forReadingFrom: archiver.encodedData)
        unarchiver.requiresSecureCoding = false
        return UNNotification(coder: unarchiver)
    }
}

/// The real UNUserNotificationCenter behind the port: add, pending, remove.
final class UserNotificationCenterPortTests: XCTestCase {
    func testTheRealCenterKeepsWhatThePortAddsAndForgetsWhatItRemoves() async throws {
        let center = UNUserNotificationCenter.current()
        let status = await center.notificationSettings().authorizationStatus
        let probe = "probe:\(UUID().uuidString)"
        let request = UNNotificationRequest(
            identifier: probe, content: UNMutableNotificationContent(),
            trigger: UNTimeIntervalNotificationTrigger(timeInterval: 86_400, repeats: false)
        )
        do {
            try await center.add(request)
        } catch {
            guard AlarmPermission(status) == .allowed else { throw XCTSkip("이 시뮬레이터의 알림 센터가 권한 없이 예약을 받지 않습니다: \(error)") }
            throw error
        }
        let held = await center.pendingNotificationRequests().map(\.identifier)
        center.removePendingNotificationRequests(withIdentifiers: [probe])
        guard held.contains(probe) else {
            return try Self.probeDropped(under: status)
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

    /// A center that keeps no probe is a defect once permission is given; only without it is the check
    /// out of reach on this simulator.
    static func probeDropped(under status: UNAuthorizationStatus, file: StaticString = #filePath, line: UInt = #line) throws {
        guard AlarmPermission(status) == .allowed else {
            throw XCTSkip("이 시뮬레이터의 알림 센터는 권한 없이 대기 알림을 남기지 않아 add·pending·remove를 볼 수 없습니다")
        }
        XCTFail("알림 권한이 있는데 알림 센터가 대기 알림을 남기지 않았습니다", file: file, line: line)
    }

    @MainActor
    func testACenterWithPermissionThatKeepsNoProbeFails() {
        for status in [UNAuthorizationStatus.authorized, .provisional, .ephemeral] {
            XCTExpectFailure("권한(\(status.rawValue))이 있는데 남지 않은 대기 알림은 결함입니다") {
                _ = try? Self.probeDropped(under: status)
            }
        }
    }

    func testACenterWithoutPermissionThatKeepsNoProbeSkips() {
        for status in [UNAuthorizationStatus.notDetermined, .denied] {
            XCTAssertThrowsError(try Self.probeDropped(under: status)) { XCTAssertTrue($0 is XCTSkip) }
        }
    }
}
