import CampusLifeKit
import Foundation
import SwiftUI
import Testing
import UIKit
import Wire

@testable import CampusLife

/// "할 일" in the app (#176 PR1): its windows over one list, the day read from the clock again, and the way from a tapped
/// notification to one window. The rules are the kit's, tested there.
@MainActor
@Suite(.serialized)
final class AgendaAppTests {
    /// A clock set by hand.
    final class SetClock: @unchecked Sendable {
        private let lock = NSLock()
        private var at: Instant

        init(_ text: String) throws { at = try Instant(parsing: text) }

        var now: Instant {
            lock.lock()
            defer { lock.unlock() }
            return at
        }

        func set(_ text: String) throws {
            let next = try Instant(parsing: text)
            lock.lock()
            at = next
            lock.unlock()
        }
    }

    /// A timer that has not come to its time, as on an iPad asleep.
    struct AsleepTimer: PassTimer {
        func soon(_ work: @escaping @Sendable () -> Void) {}
        func after(milliseconds: Int64, _ work: @escaping @Sendable () -> Void) {}
    }

    /// The background time asked for, in order.
    final class CheckTime: BackgroundTime, @unchecked Sendable {
        @MainActor private(set) var steps: [String] = []
        @MainActor private(set) var expired: (@MainActor @Sendable () -> Void)?

        @MainActor func begin(expired: @escaping @MainActor @Sendable () -> Void) -> UIBackgroundTaskIdentifier {
            steps.append("begin")
            self.expired = expired
            return UIBackgroundTaskIdentifier(rawValue: 7)
        }

        @MainActor func end(_ id: UIBackgroundTaskIdentifier) { steps.append("end \(id.rawValue)") }
    }

    /// What VoiceOver was told, in order.
    @MainActor
    final class Told {
        private(set) var texts: [String] = []

        func tell(_ text: String) { texts.append(text) }
    }

    static let task = UITestHub.task

    let checkTime = CheckTime()
    let told = Told()
    let inbox: URL
    let directory: URL
    let parts: Parts
    let clock: SetClock
    let presenter: AlarmPresenter
    let services: AppServices
    let hub: UITestHub

    /// The seeded Hub's Items pulled, on 2026-03-05 in Seoul, the day the task is due.
    convenience init() throws { try self.init(trouble: nil) }

    init(trouble: String?) throws {
        let launch = try UITestHub.launch("seeded", trouble: trouble)
        directory = launch.directory
        inbox = launch.inbox
        parts = try StorageScreenTests.parts(launch)
        hub = try #require(launch.transports.pairing as? UITestHub)
        launch.started(parts)
        _ = try parts.link.sync(allowLarge: true)
        let clock = try SetClock("2026-03-05T00:00:00.000Z")
        self.clock = clock
        presenter = AlarmPresenter(routes: ItemRoutes())
        services = AppServices(
            parts: parts, opened: launch.inbox, wake: Wake(), routes: presenter.routes, now: { clock.now }, timer: AsleepTimer(),
            checkTime: checkTime, announcer: Announcer(post: { [told] in told.tell($0) }), permission: { .refused }
        )
    }

    deinit {
        try? FileManager.default.removeItem(at: directory)
    }

    func bucket() -> AgendaList.Bucket? {
        services.agenda.state.list?.buckets.first { $0.value.contains { $0.itemID == Self.task } }?.key
    }

    /// Asks check until it holds, 10 seconds at most unless times says fewer turns of 50 ms.
    func eventually(times: Int = 200, _ check: () -> Bool) async throws -> Bool {
        for _ in 0..<times {
            if check() { return true }
            try await Task.sleep(for: .milliseconds(50))
        }
        return check()
    }

    @Test func twoWindowsShareTheListAndEachKeepsItsOwnItemAndCheck() async throws {
        services.agenda.reload()
        #expect(try await eventually { bucket() == .today })
        let row = try #require(services.agenda.state.list?.rows.first { $0.itemID == Self.task })
        let first = services.agenda.window()
        let second = services.agenda.window()

        first.open(Self.task)
        first.check(row)

        #expect(first.state.openItem == Self.task)
        #expect(first.state.lastCheck?.row == row)
        #expect(try await eventually { services.agenda.state.list?.rows.first { $0.itemID == Self.task }?.checked == true })
        #expect(second.state.openItem == nil)
        #expect(second.state.lastCheck == nil)

        first.undoCheck()
        #expect(try await eventually {
            services.agenda.state.list?.rows.first { $0.itemID == Self.task }?.progress == .inProgress
        })
        #expect(first.state.openItem == Self.task)
    }

    @Test(arguments: [
        Notification.Name.NSSystemClockDidChange, .NSSystemTimeZoneDidChange, UIApplication.significantTimeChangeNotification,
    ])
    func theDayIsReadAgainWhenTheClockIsSetAndWhenTheAppComesToTheFront(_ told: Notification.Name) async throws {
        services.agenda.reload()
        #expect(try await eventually { bucket() == .today })

        try clock.set("2026-03-05T15:00:00.000Z")
        NotificationCenter.default.post(name: told, object: nil)
        #expect(try await eventually { bucket() == .past })

        try clock.set("2026-03-03T01:00:00.000Z")
        await services.becameActive()
        #expect(try await eventually { bucket() == .thisWeek })
    }

    /// A tap that launched the app waits until a window is in front; the second window finds nothing left to open.
    @Test func aTappedRemindersItemIsTakenByOneWindowInFrontAndAClasssLeadsNowhere() {
        let first = WindowText(routes: services.routes, announcer: services.announcer)
        let second = WindowText(routes: services.routes, announcer: services.announcer)
        presenter.tapped("class:\(Self.task):1772496000000")
        #expect(first.take(inFront: true) == nil)

        presenter.tapped("reminder:\(Self.task):1772496000000")

        #expect(first.take(inFront: false) == nil)
        #expect(second.take(inFront: true) == Self.task)
        #expect(first.take(inFront: true) == nil)
    }

    /// The text typed in one window holds back that window alone.
    @Test func theItemWaitsForTheTextOfTheWindowItIsTypedInAndAnotherWindowTakesIt() {
        let writing = WindowText(routes: services.routes, announcer: services.announcer)
        let other = WindowText(routes: services.routes, announcer: services.announcer)
        let note = UUID()
        writing.changed(note)

        presenter.tapped("reminder:\(Self.task):1772496000000")
        #expect(writing.take(inFront: true) == nil)
        #expect(other.take(inFront: true) == Self.task)

        presenter.tapped("reminder:\(Self.task):1772496000000")
        #expect(writing.take(inFront: true) == nil)
        writing.closed(note)
        #expect(writing.take(inFront: true) == Self.task)
    }

    /// The file is taken in either way; the window with text says so and stays.
    @Test func aFileOpenedInAWindowWithTextIsTakenInAndTheWindowSaysSoAndStays() async throws {
        let window = WindowText(routes: services.routes, announcer: services.announcer)
        let editor = UUID()
        let file = inbox.appending(path: "합성.txt", directoryHint: .notDirectory)
        try FileManager.default.createDirectory(at: inbox, withIntermediateDirectories: true)
        window.changed(editor)

        try Data("synthetic".utf8).write(to: file)
        #expect(!window.open(file, with: services))
        #expect(try await eventually { window.received == .kept })
        #expect(!FileManager.default.fileExists(atPath: file.path))
        #expect(told.texts == ["다른 앱에서 연 파일을 담았습니다. \"수집\"에 있습니다."])

        try Data("synthetic 1".utf8).write(to: file)
        #expect(!window.open(file, with: services))
        #expect(try await eventually { told.texts.count == 2 })
        window.closed(editor)
        #expect(window.received == nil)

        try Data("synthetic 2".utf8).write(to: file)
        #expect(window.open(file, with: services))
        #expect(try await eventually { !FileManager.default.fileExists(atPath: file.path) })
        #expect(window.received == nil)
    }

    /// The system made the window again: the Item it had open opens, and an Item opened by then stays.
    @Test func aWindowMadeAgainOpensTheItemItHadOpenUnlessOneIsOpenByThen() {
        let window = services.agenda.window()
        window.restore(nil)
        #expect(window.state.openItem == nil)
        window.restore(Self.task)
        #expect(window.state.openItem == Self.task)
        window.restore(UITestHub.note)
        #expect(window.state.openItem == Self.task)
    }

    /// A check made while a pass holds the store asks for time in the background until it is stored.
    @Test func aCheckThatWaitsForAPassHoldsBackgroundTimeUntilItIsStored() async throws {
        services.agenda.reload()
        #expect(try await eventually { bucket() == .today })
        let row = try #require(services.agenda.state.list?.rows.first { $0.itemID == Self.task })
        let window = services.agenda.window()
        window.enter()
        let release = await holdTheStore()
        #expect(checkTime.steps.isEmpty)

        window.check(row)
        #expect(says(window) == "'트리 복습' 저장하는 중")
        #expect(try await eventually { checkTime.steps == ["begin"] })
        checkTime.expired?()
        #expect(checkTime.steps == ["begin", "end 7"])
        services.agenda.lookAgain()
        #expect(try await eventually { checkTime.steps == ["begin", "end 7", "begin"] })

        release.signal()
        #expect(try await eventually { checkTime.steps == ["begin", "end 7", "begin", "end 7"] })
        #expect(try await eventually { says(window) == "'트리 복습' 끝냄으로 표시했습니다." })
    }

    /// The store as a pass holds it, until what this gives is signalled.
    func holdTheStore() async -> DispatchSemaphore {
        let link = parts.link
        let taken = DispatchSemaphore(value: 0)
        let release = DispatchSemaphore(value: 0)
        DispatchQueue.global().async {
            try? link.betweenPasses {
                taken.signal()
                release.wait()
            }
        }
        #expect(await Task.detached { Self.wait(for: taken) }.value)
        return release
    }

    /// The Item task as the screen draws it.
    func drawn() throws -> AgendaModel.ItemDrawn {
        let shown: AgendaModel.ItemDrawn? = if case .here(let item) = services.agenda.state.shown(Self.task) { item } else { nil }
        return try #require(shown)
    }

    static func minute(_ date: String, _ time: String) throws -> DisplayedMinute {
        DisplayedMinute(date: try CalendarDate(parsing: date), time: try WallTime(parsing: time))
    }

    /// #176 decision 1: what is picked is of its window; what is stored is of the device, and shows in every window.
    @Test func aDueTimeIsPickedInOneWindowAndMovesInEveryOneOnceItIsStored() async throws {
        services.agenda.reload()
        #expect(try await eventually { bucket() == .today })
        let first = services.agenda.window()
        let second = services.agenda.window()
        first.open(Self.task)
        second.open(Self.task)

        first.startDue(of: try drawn())
        first.pickDue(try Self.minute("2026-03-07", "10:00"))
        #expect(try first.state.due?.picked == Self.minute("2026-03-07", "10:00"))
        #expect(second.state.due == nil)
        second.startReminder(of: try drawn())
        #expect(second.state.reminder != nil)
        #expect(first.state.reminder == nil)

        first.saveDue()
        #expect(try await eventually { first.state.due == nil })
        #expect(try await eventually { bucket() == .thisWeek })
        #expect(second.state.reminder != nil)
        #expect(second.state.openItem == Self.task)
    }

    /// #205: the edit stays as it was picked, and VoiceOver is told once though the window shows the Item, not the list.
    @Test func aDueTimeNotStoredKeepsWhatWasPickedAndIsToldOnce() async throws {
        services.agenda.reload()
        #expect(try await eventually { bucket() == .today })
        let window = services.agenda.window()
        window.enter()
        window.open(Self.task)
        let (shown, _) = try show(draw(window, in: .active))
        defer { shown.isHidden = true }
        window.startDue(of: try drawn())
        window.pickDue(try Self.minute("2026-03-07", "10:00"))
        try parts.link.betweenPasses { try UITestHub.fillTheDisk(in: directory) }

        window.saveDue()

        #expect(try await eventually { window.state.due?.saving == .failed })
        #expect(try window.state.due?.picked == Self.minute("2026-03-07", "10:00"))
        #expect(try await eventually { !told.texts.isEmpty })
        #expect(told.texts == ["'트리 복습' 고친 것을 저장하지 못했습니다. 다시 고치세요."])
        #expect(bucket() == .today)
    }

    /// The sheet is over the Item's screen, which changes under it as the Item goes to the trash on another device.
    @Test func aPullThatTakesTheItemAwayLeavesTheEditOpenOverIt() async throws {
        services.agenda.reload()
        #expect(try await eventually { bucket() == .today })
        let window = services.agenda.window()
        window.enter()
        window.open(Self.task)
        let (shown, host) = try show(draw(window, in: .active))
        defer { shown.isHidden = true }
        window.startDue(of: try drawn())
        window.pickDue(try Self.minute("2026-03-07", "10:00"))
        #expect(try await eventually { host.presentedViewController != nil })
        let sheet = host.presentedViewController

        try pull(Change(entity: .item, id: Self.task, rev: 1_000, deleted: true))
        services.agenda.reload()
        #expect(try await eventually { services.agenda.state.shown(Self.task) == .missing })

        #expect(try await !eventually(times: 20) { window.state.due == nil })
        // The same one, not closed and presented again.
        #expect(host.presentedViewController === sheet)
        #expect(sheet?.isBeingDismissed == false)
    }

    // MARK: a new Item

    /// Whether the list has an Item of that title.
    func lists(_ title: String) -> Bool {
        services.agenda.state.list?.rows.contains { $0.title == title } == true
    }

    /// What is typed is of its window; what is stored shows in every one. The time asked for ends with the save.
    @Test func aNewItemIsTypedInOneWindowAndHoldsBackgroundTimeUntilEveryWindowShowsIt() async throws {
        services.agenda.reload()
        #expect(try await eventually { bucket() == .today })
        let first = services.agenda.window()
        let second = services.agenda.window()
        first.startNew()
        first.fill {
            $0.title = "보고서"
            $0.isDated = true
        }
        #expect(second.state.new == nil)
        let release = await holdTheStore()

        first.saveNew()
        #expect(first.state.new?.saving == .storing)
        #expect(try await eventually { checkTime.steps == ["begin"] })

        release.signal()
        #expect(try await eventually { first.state.new == nil && lists("보고서") })
        #expect(try await eventually { checkTime.steps == ["begin", "end 7"] })
    }

    /// #205: the form stays open as it was typed, the way that comes waits for it, and VoiceOver is told each time.
    @Test func aNewItemNotStoredStaysInItsFormAndHoldsTheWindowAndIsToldEachTime() async throws {
        let window = services.agenda.window()
        window.enter()
        let text = WindowText(routes: services.routes, announcer: services.announcer)
        let (shown, host) = try show(draw(window, in: .active, keeping: text))
        defer { shown.isHidden = true }
        window.startNew()
        #expect(try await eventually { host.presentedViewController != nil })
        #expect(text.unsaved.isEmpty)
        window.fill { $0.title = "보고서" }
        #expect(try await eventually { !text.unsaved.isEmpty })
        try parts.link.betweenPasses { try UITestHub.fillTheDisk(in: directory) }

        for times in 1...2 {
            window.saveNew()
            #expect(try await eventually { window.state.new?.saving == .failed && told.texts.count == times })
        }

        #expect(told.texts.last == "저장하지 못했습니다. 입력은 그대로 있으니 다시 누르세요.")
        #expect(window.state.new?.draft.title == "보고서")
        #expect(host.presentedViewController != nil)
        window.closeNew()
        #expect(try await eventually { text.unsaved.isEmpty && host.presentedViewController == nil })
        #expect(services.agenda.state.lost.isEmpty)
    }

    /// Its form closed before the save failed, so each window's list says it, and VoiceOver once.
    @Test func aNewItemNotStoredWhoseFormHasClosedIsToldOnceAndOpensAgainInEitherWindow() async throws {
        let first = services.agenda.window()
        let second = services.agenda.window()
        let shown = [try show(draw(first, in: .active)), try show(draw(second, in: .active))]
        defer { shown.forEach { $0.0.isHidden = true } }
        try parts.link.betweenPasses { try UITestHub.fillTheDisk(in: directory) }
        let release = await holdTheStore()
        first.startNew()
        first.fill { $0.title = "보고서" }
        first.saveNew()
        first.closeNew()
        release.signal()

        #expect(try await eventually { !services.agenda.state.lost.isEmpty })
        let lost = try #require(services.agenda.state.lost.first)
        #expect(try await eventually { !told.texts.isEmpty })
        #expect(try await !eventually(times: 20) { told.texts.count > 1 })
        #expect(told.texts == ["새 항목 '보고서' 저장하지 못했습니다. 앱이 끝나면 사라지니 다시 열어 만드세요."])

        second.reopen(lost)
        #expect(second.state.new?.draft.title == "보고서")
        #expect(first.state.new == nil)
        #expect(try await eventually { services.agenda.state.lost.isEmpty && shown[1].1.presentedViewController != nil })
    }

    /// Its window came back with it and it was typed on: the form stays open with what was typed, says why each save makes
    /// nothing, and the list keeps the one Item (#176, D39).
    @Test func aFormChangedSinceItMadeItsItemStaysOpenAndSaysSoEachTime() async throws {
        let first = services.agenda.window()
        first.startNew()
        first.fill { $0.title = "보고서" }
        let kept = first.state.kept
        first.saveNew()
        #expect(try await eventually { first.state.new == nil && lists("보고서") })

        let window = services.agenda.window()
        window.enter()
        let (shown, host) = try show(draw(window, in: .active))
        defer { shown.isHidden = true }
        let release = await holdTheStore()
        window.restore(new: kept)
        window.fill { $0.title = "발표" }
        #expect(try await eventually { host.presentedViewController != nil })
        release.signal()

        let why = "이미 저장한 항목이라 지금 적은 것은 저장하지 않았습니다. Hub의 Item 화면에서 고치세요."
        #expect(try await eventually { told.texts == [why] })
        window.saveNew()
        #expect(try await eventually { told.texts == [why, why] })
        #expect(try NewItemSheet.trouble(#require(window.state.new)) == why)
        #expect(window.state.new?.draft.title == "발표")
        #expect(host.presentedViewController != nil)
        #expect(lists("보고서"))
        #expect(!lists("발표"))

        // Closed as it is saved, the list says the same of it.
        let again = await holdTheStore()
        window.saveNew()
        window.closeNew()
        again.signal()
        #expect(try await eventually { told.texts == [why, why, "새 항목 '발표': \(why) 앱이 끝나면 사라집니다."] })
    }

    @Test func aFormKeptAsTextOpensAgainInAWindowMadeAgain() async throws {
        let window = services.agenda.window()
        window.startNew()
        window.fill { $0.title = "보고서" }
        let kept = window.state.new?.text
        let again = services.agenda.window()
        again.restore(new: nil)
        #expect(again.state.new == nil)
        #expect(again.state.unreadable == nil)

        again.restore(new: kept)
        #expect(again.state.new == window.state.new)
    }

    /// As one another build kept: the list says so until it is left, and VoiceOver once.
    @Test func aKeptFormThatCannotBeReadIsSaidOverTheListAndToldOnce() async throws {
        let window = services.agenda.window()
        window.restore(new: "{}")
        let (shown, host) = try show(draw(window, in: .background))
        defer { shown.isHidden = true }
        window.enter()
        host.view.layoutIfNeeded()
        #expect(try await !eventually(times: 20) { !told.texts.isEmpty })
        host.rootView = draw(window, in: .active)
        #expect(try await eventually { told.texts == ["적던 새 항목을 읽지 못했습니다."] })
        host.rootView = draw(window, in: .background)
        try await Task.sleep(for: .milliseconds(200))
        host.rootView = draw(window, in: .active)
        #expect(try await !eventually(times: 20) { told.texts.count > 1 })
        // Said here until the list is left, and no more in a window made again.
        #expect(window.state.unreadable == "{}")
        #expect(window.state.kept == nil)

        window.leave()
        #expect(window.state.unreadable == nil)
        #expect(window.state.kept == nil)
    }

    /// A tapped reminder opened its Item over the list, as after an update of the app: nobody saw the line under it.
    @Test func aKeptFormThatCannotBeReadIsNotToldUnderAnItem() async throws {
        services.agenda.reload()
        #expect(try await eventually { bucket() == .today })
        let window = services.agenda.window()
        window.restore(new: "{}")
        window.open(Self.task)
        window.enter()
        let (shown, host) = try show(draw(window, in: .active))
        defer { shown.isHidden = true }
        host.view.layoutIfNeeded()
        #expect(try await !eventually(times: 20) { window.state.kept == nil || !told.texts.isEmpty })

        window.close()
        #expect(try await eventually { window.state.kept == nil })
        #expect(told.texts == ["적던 새 항목을 읽지 못했습니다."])
    }

    @Test func theFormSaysWhyItMakesNothingAndTheListHowManyWereNotStored() throws {
        #expect(Set(ItemCreate.Refusal.allCases.map(NewItemSheet.why)).count == ItemCreate.Refusal.allCases.count)
        let window = services.agenda.window()
        window.startNew()
        #expect(try NewItemSheet.trouble(#require(window.state.new)) == nil)
        window.saveNew()
        #expect(try NewItemSheet.trouble(#require(window.state.new)) == "제목을 적으세요.")
        window.fill {
            $0.title = "동아리"
            $0.repeats = true
            $0.weekdays = Set(1...7)
        }
        let club = try #require(window.state.new)
        #expect(NewItemSheet.trouble(club) == nil)
        #expect(AgendaRows.text(club) == "새 항목 '동아리' 1개를 저장하지 못했습니다. 앱이 끝나면 사라지니 다시 열어 만드세요.")
    }

    static func press(_ title: String) -> AgendaModel.Press { AgendaModel.Press(title: title, number: 1) }

    static func line(_ answer: AgendaWindow.Line.Answer, others: Int = 0) -> AgendaWindow.Line { AgendaWindow.Line(answer, others: others) }

    /// What window says under its list.
    func says(_ window: AgendaWindowScreen) -> String? {
        window.state.line(over: services.agenda.state).map(AgendaRows.text)
    }

    /// Whether window says failed and drew it since before: a window keeps the failures it drew in its state.
    func drew(_ failed: String, in window: AgendaWindowScreen, since before: AgendaWindow.State) -> Bool {
        says(window) == failed && window.state != before
    }

    /// "할 일" of window drawn on the simulator's screen, as in a window of the app in phase.
    func draw(_ window: AgendaWindowScreen, in phase: ScenePhase, keeping text: WindowText? = nil) -> AnyView {
        AnyView(
            AgendaView(
                screen: services.agenda, window: window, conflicts: services.conflicts, announcer: services.announcer, toConflict: { _ in }
            )
            .environmentObject(text ?? WindowText(routes: services.routes, announcer: services.announcer))
            .environment(\.scenePhase, phase)
        )
    }

    func show(_ view: AnyView) throws -> (UIWindow, UIHostingController<AnyView>) {
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let shown = UIWindow(windowScene: scene)
        let host = UIHostingController(rootView: view)
        shown.rootViewController = host
        shown.isHidden = false
        return (shown, host)
    }

    /// The line of a check not stored that comes while the document is before the list, or the user went back from it to the
    /// sidebar of a compact window, is not taken for seen.
    @Test(arguments: [false, true]) func aFailureOffTheScreenIsToldOnceTheListIsBack(isLeft: Bool) async throws {
        services.agenda.reload()
        #expect(try await eventually { bucket() == .today })
        let row = try #require(services.agenda.state.list?.rows.first { $0.itemID == Self.task })
        try parts.link.betweenPasses { try UITestHub.fillTheDisk(in: directory) }
        let window = services.agenda.window()
        window.enter()
        func drawn(before user: Bool) -> AnyView {
            let panes = StudyPanes.of(width: 700, largeText: false, document: user || isLeft ? .behind : .beside)
            let pane = ScreenPane(panes: panes, isCompact: isLeft, isLeft: isLeft && !user, under: 0, measured: { _ in })
            return AnyView(draw(window, in: .active).environment(\.pane, pane))
        }
        let (shown, host) = try show(drawn(before: false))
        defer { shown.isHidden = true }
        let failed = "'트리 복습' 저장하지 못했습니다. 다시 누르세요."

        window.check(row)
        #expect(try await eventually { says(window) == failed })
        try await Task.sleep(for: .milliseconds(300))
        #expect(told.texts.isEmpty)
        window.leave()
        window.enter()
        try await Task.sleep(for: .milliseconds(300))
        #expect(says(window) == failed, "what nobody saw is gone")

        host.rootView = drawn(before: true)
        #expect(try await eventually { told.texts == [failed] })
        window.leave()
        window.enter()
        #expect(try await eventually { says(window) == nil })
    }

    /// #219 re-review 7: two windows show the line of one check not stored, and VoiceOver is told once; the same check
    /// failing again is told again. The window that drew it shows it no more once left.
    @Test func eachFailureIsToldOnceThoughTwoWindowsShowItAndItsLineGoesWithTheWindowThatDrewIt() async throws {
        services.agenda.reload()
        #expect(try await eventually { bucket() == .today })
        let row = try #require(services.agenda.state.list?.rows.first { $0.itemID == Self.task })
        try parts.link.betweenPasses { try UITestHub.fillTheDisk(in: directory) }
        let first = services.agenda.window()
        let second = services.agenda.window()
        first.enter()
        second.enter()
        let shown = [try show(draw(first, in: .active)), try show(draw(second, in: .active))]
        defer { shown.forEach { $0.0.isHidden = true } }
        let failed = "'트리 복습' 저장하지 못했습니다. 다시 누르세요."

        for times in 1...2 {
            let before = (first.state, second.state)
            first.check(row)
            #expect(try await eventually { drew(failed, in: first, since: before.0) && drew(failed, in: second, since: before.1) })
            #expect(told.texts == Array(repeating: failed, count: times))
        }

        // The list takes that the failure was seen in a later turn.
        first.leave()
        first.enter()
        #expect(try await eventually { says(first) == nil })
        #expect(says(second) == failed)
    }

    /// The list says what it drew as it draws. Taking a newer state in there changed the line again within the frame, and
    /// SwiftUI then left the last change out: a failure drawn was neither told nor seen.
    @Test func whatTheListDrewReachesTheWindowInALaterTurn() async throws {
        let window = services.agenda.window()
        window.enter()
        let before = window.state

        window.showed(Self.line(.failed(Self.press("트리 복습"))))
        #expect(window.state == before)

        #expect(try await eventually { window.state != before })
    }

    /// A line that only leaves out fewer than before says nothing new.
    @Test func aFailureIsToldOnceThoughAnotherBesideItEndsMeanwhile() async throws {
        let talk = "3b5d7f9a-1c2e-4d4f-8a6b-7c8d9e0f1a2b"
        try pull(Self.change(of: talk, "발표 준비", "planned", rev: 1_000))
        services.agenda.reload()
        #expect(try await eventually { services.agenda.state.list?.rows.contains { $0.itemID == talk } == true })
        let rows = try #require(services.agenda.state.list?.rows)
        let window = services.agenda.window()
        window.enter()
        let (shown, _) = try show(draw(window, in: .active))
        defer { shown.isHidden = true }
        try parts.link.betweenPasses { try UITestHub.fillTheDisk(in: directory) }
        for (count, id) in [Self.task, talk].enumerated() {
            window.check(try #require(rows.first { $0.itemID == id }))
            #expect(try await eventually { told.texts.count == count + 1 })
        }
        #expect(told.texts.last == "'발표 준비' 외 1개 저장하지 못했습니다. 다시 누르세요.")

        try pull(Self.change(of: Self.task, "트리 복습", "completed", rev: 1_001))
        services.agenda.reload()
        #expect(try await eventually { says(window) == "'발표 준비' 저장하지 못했습니다. 다시 누르세요." })

        #expect(try await !eventually(times: 20) { told.texts.count > 2 })
    }

    /// The screen of the Item says the failure, not the list under it: seen there, it is said no more once left.
    @Test func aFailureDrawnOnTheItemsScreenIsSeenAsTheWindowGoesElsewhere() async throws {
        services.agenda.reload()
        #expect(try await eventually { bucket() == .today })
        let window = services.agenda.window()
        window.enter()
        window.open(Self.task)
        let (shown, _) = try show(draw(window, in: .active))
        defer { shown.isHidden = true }
        try parts.link.betweenPasses { try UITestHub.fillTheDisk(in: directory) }

        window.setProgress(.blocked, of: try drawn())
        #expect(try await eventually { told.texts.count == 1 })
        #expect(window.state.itemLine(over: services.agenda.state) != nil)
        window.leave()
        window.enter()

        #expect(try await eventually { window.state.itemLine(over: services.agenda.state) == nil })
    }

    /// Nobody hears what is said while the app is behind: it is told as the window comes to the front.
    @Test func aFailureThatCameWhileTheAppWasBehindIsToldAsItComesToTheFront() async throws {
        services.agenda.reload()
        #expect(try await eventually { bucket() == .today })
        let row = try #require(services.agenda.state.list?.rows.first { $0.itemID == Self.task })
        try parts.link.betweenPasses { try UITestHub.fillTheDisk(in: directory) }
        let window = services.agenda.window()
        window.enter()
        let (shown, host) = try show(draw(window, in: .background))
        defer { shown.isHidden = true }
        // Drawn from the start, so what it draws next is the failure.
        host.view.layoutIfNeeded()

        window.check(row)
        #expect(try await eventually { says(window) == "'트리 복습' 저장하지 못했습니다. 다시 누르세요." })
        #expect(try await !eventually(times: 20) { !told.texts.isEmpty })

        host.rootView = draw(window, in: .active)
        #expect(try await eventually { !told.texts.isEmpty })
        #expect(told.texts == ["'트리 복습' 저장하지 못했습니다. 다시 누르세요."])
    }

    /// #219 re-review of Fix 2: drawn behind, the line was on no screen, so going elsewhere from there leaves it to be said.
    @Test func aFailureDrawnWhileTheAppWasBehindIsNotSeenAsTheWindowGoesElsewhere() async throws {
        services.agenda.reload()
        #expect(try await eventually { bucket() == .today })
        let row = try #require(services.agenda.state.list?.rows.first { $0.itemID == Self.task })
        try parts.link.betweenPasses { try UITestHub.fillTheDisk(in: directory) }
        let window = services.agenda.window()
        window.enter()
        let (shown, host) = try show(draw(window, in: .background))
        defer { shown.isHidden = true }
        host.view.layoutIfNeeded()
        let failed = "'트리 복습' 저장하지 못했습니다. 다시 누르세요."

        let before = window.state
        window.check(row)
        #expect(try await eventually { says(window) == failed })
        #expect(try await !eventually(times: 20) { drew(failed, in: window, since: before) })
        window.leave()
        window.enter()

        // The list takes that a failure was seen in a later turn.
        #expect(try await !eventually(times: 20) { says(window) != failed })
    }

    /// The app's root drawn on the simulator's screen as a window in phase, which keeps text.
    func root(_ text: WindowText, in phase: ScenePhase) -> AnyView {
        AnyView(RootView(services: services, text: text).environment(\.scenePhase, phase))
    }

    /// A tapped reminder brings the app to the front: a window that holds text says then that the Item waits.
    @Test func aWindowWithTextThatComesToTheFrontSaysThatTheItemWaits() async throws {
        let text = WindowText(routes: services.routes, announcer: services.announcer)
        text.changed(UUID())
        let (shown, host) = try show(root(text, in: .background))
        defer { shown.isHidden = true }
        host.view.layoutIfNeeded()
        presenter.tapped("reminder:\(Self.task):1772496000000")
        #expect(try await !eventually(times: 20) { !told.texts.isEmpty })

        host.rootView = root(text, in: .active)

        #expect(try await eventually { told.texts == [WindowText.waiting] })
    }

    /// The same reminder tapped once more is asked for once more, though the Item that waits is the same.
    @Test func aWindowWithTextSaysAgainThatTheItemWaitsAsItsReminderIsTappedAgain() async throws {
        let text = WindowText(routes: services.routes, announcer: services.announcer)
        text.changed(UUID())
        let (shown, host) = try show(root(text, in: .active))
        defer { shown.isHidden = true }
        host.view.layoutIfNeeded()

        for times in 1...2 {
            presenter.tapped("reminder:\(Self.task):1772496000000")
            #expect(try await eventually { told.texts == Array(repeating: WindowText.waiting, count: times) })
        }
    }

    /// #219 re-review 6: VoiceOver is told that an Item waits, once for each reminder tapped, by a window in front alone.
    @Test func anItemThatWaitsIsToldOnceForEachTapThoughTwoWindowsKeepItWaiting() async throws {
        let first = WindowText(routes: services.routes, announcer: services.announcer)
        let second = WindowText(routes: services.routes, announcer: services.announcer)
        first.changed(UUID())
        second.changed(UUID())

        presenter.tapped("reminder:\(Self.task):1772496000000")
        #expect(first.take(inFront: false) == nil)
        await turn()
        #expect(told.texts.isEmpty)
        #expect(first.take(inFront: true) == nil)
        #expect(second.take(inFront: true) == nil)
        await turn()
        #expect(first.take(inFront: true) == nil)
        await turn()
        #expect(told.texts == ["알림의 항목이 기다립니다. 저장하거나 버리면 엽니다."])

        presenter.tapped("reminder:\(Self.task):1772496000000")
        #expect(first.take(inFront: true) == nil)
        await turn()
        #expect(told.texts.count == 2)
    }

    /// An Item another window opens at once does not wait, so nobody is told so.
    @Test func anItemAnotherWindowTakesIsNotToldToWait() async throws {
        let writing = WindowText(routes: services.routes, announcer: services.announcer)
        let other = WindowText(routes: services.routes, announcer: services.announcer)
        writing.changed(UUID())

        presenter.tapped("reminder:\(Self.task):1772496000000")
        #expect(writing.take(inFront: true) == nil)
        #expect(other.take(inFront: true) == Self.task)
        await turn()

        #expect(told.texts.isEmpty)
    }

    /// What the main actor was asked to do by now is done.
    func turn() async {
        await Task { @MainActor in }.value
    }

    nonisolated static func wait(for semaphore: DispatchSemaphore) -> Bool {
        semaphore.wait(timeout: .now() + 10) == .success
    }

    @Test func theLineNamesTheItemAndVoiceOverHearsItOnceTheCheckIsStoredOrFailed() {
        let press = Self.press("보고서")
        #expect(AgendaRows.text(Self.line(.storing(press))) == "'보고서' 저장하는 중")
        #expect(AgendaRows.announcement(Self.line(.storing(press))) == nil)
        #expect(AgendaRows.text(Self.line(.stored(press))) == "'보고서' 끝냄으로 표시했습니다.")
        #expect(AgendaRows.announcement(Self.line(.stored(press)))?.contains("되돌리기") == true)
        #expect(AgendaRows.text(Self.line(.failed(press))) == "'보고서' 저장하지 못했습니다. 다시 누르세요.")
        #expect(AgendaRows.announcement(Self.line(.failed(press))) == AgendaRows.text(Self.line(.failed(press))))
    }

    /// The failures the line does not name are counted on it, for VoiceOver too.
    @Test func theLineSaysHowManyFailuresItDoesNotName() {
        let press = Self.press("보고서")
        #expect(AgendaRows.text(Self.line(.failed(press), others: 2)) == "'보고서' 외 2개 저장하지 못했습니다. 다시 누르세요.")
        #expect(AgendaRows.text(Self.line(.stored(press), others: 1)) == "'보고서' 끝냄으로 표시했습니다. 저장하지 못한 것이 1개 있습니다.")
        #expect(AgendaRows.text(Self.line(.storing(press), others: 1)) == "'보고서' 저장하는 중. 저장하지 못한 것이 1개 있습니다.")
        #expect(AgendaRows.announcement(Self.line(.stored(press), others: 1))?.contains("저장하지 못한 것이 1개") == true)
        #expect(AgendaRows.text(Self.line(.unsaved(press), others: 1)) == "'보고서' 외 1개 고친 것을 저장하지 못했습니다. 다시 고치세요.")
    }

    @Test func theRowSaysWhatItIsWhenAndThatItIsCancelled() async throws {
        services.agenda.reload()
        #expect(try await eventually { bucket() != nil })
        let row = try #require(services.agenda.state.list?.rows.first { $0.itemID == Self.task })

        #expect(AgendaRows.line(row) == "마감 · 2026-03-05 10:00")

        try pull(Self.change(of: Self.task, "트리 복습", "cancelled", rev: 1_000))
        services.agenda.reload()
        #expect(try await eventually { services.agenda.state.list?.rows.contains { $0.itemID == Self.task && $0.cancelled } == true })
        let cancelled = try #require(services.agenda.state.list?.rows.first { $0.itemID == Self.task })
        #expect(AgendaRows.line(cancelled) == "마감 · 2026-03-05 10:00 · 취소됨")
    }

    /// The task id as the Hub has it at rev, due on the day the seeded one is.
    private static func change(of id: String, _ title: String, _ progress: String, rev: Int64) -> Change {
        Change(entity: .item, id: id, rev: rev, deleted: false, data: [
            "id": .string(id), "kind": .string("task"), "schema_version": .integer(1), "title": .string(title),
            "due_at": .string("2026-03-05T01:00:00.000Z"), "fields": .object(["progress": .string(progress)]), "rev": .integer(rev),
        ])
    }

    /// Pulls change into the store the services opened, on a connection of its own, while the app leaves the store alone.
    func pull(_ change: Change) throws {
        try parts.link.betweenPasses { try pulled(change) }
    }

    private func pulled(_ change: Change) throws {
        let db = try StoreDatabase(path: directory.appending(path: "store.db").path)
        let sync = SyncStore(
            db: db, files: BlobFiles(directory: directory.appending(path: "blobs", directoryHint: .isDirectory)),
            copies: HubCopies(directory: directory.appending(path: "hub-copies", directoryHint: .isDirectory), now: { 0 }),
            deviceID: { nil },
            now: { Instant.current() }
        )
        try sync.beginPull()
        let page = ChangesPage(hubID: UITestHub.hubID, epoch: UITestHub.epoch, changes: [change], nextSince: change.rev, hasMore: false)
        try sync.applyPage(try ReceivedPage(try WireJSON.encode(page)))
    }
}
